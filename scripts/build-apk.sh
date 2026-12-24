#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "${SCRIPT_DIR}/.." && pwd)"
cd "${REPO_ROOT}"

MAX_APK_BYTES=$((95 * 1024 * 1024))
DIST_DIR="${REPO_ROOT}/dist-apk"
REQUIRE_RELEASE_SIGNING=0
SKIP_TESTS=0
OVERRIDE_VERSION=""

usage() {
    cat <<'EOF'
Usage: bash scripts/build-apk.sh [options]

Builds, signs, and verifies a downloadable Android APK for OBD Publisher
under ./dist-apk/ along with a .sha256 checksum file.

Options:
  --version <ver>             Explicit version string (e.g. 1.0.0 or v1.0.0)
  --require-release-signing   Fail fast if ANDROID_KEYSTORE_* env vars are not set
  --skip-tests                Skip ./gradlew testDebugUnitTest (not recommended)
  -h, --help                  Show this help text

Environment variables for production release signing:
  ANDROID_KEYSTORE_PATH       Path to .jks / .keystore file
  ANDROID_KEYSTORE_PASSWORD   Keystore password
  ANDROID_KEY_ALIAS           Key alias inside keystore
  ANDROID_KEY_PASSWORD        Key password
EOF
}

while [[ $# -gt 0 ]]; do
    case "$1" in
        --version)
            OVERRIDE_VERSION="${2:-}"
            shift 2
            ;;
        --require-release-signing)
            REQUIRE_RELEASE_SIGNING=1
            shift
            ;;
        --skip-tests)
            SKIP_TESTS=1
            shift
            ;;
        -h|--help)
            usage
            exit 0
            ;;
        *)
            echo "ERROR: Unknown argument: $1" >&2
            usage >&2
            exit 1
            ;;
    esac
done

# 1. Resolve ANDROID_HOME / ANDROID_SDK_ROOT
if [[ -z "${ANDROID_HOME:-}" ]]; then
    if [[ -n "${ANDROID_SDK_ROOT:-}" ]]; then
        export ANDROID_HOME="${ANDROID_SDK_ROOT}"
    elif [[ -f "${REPO_ROOT}/local.properties" ]]; then
        SDK_FROM_PROPS="$(grep -E '^sdk\.dir=' "${REPO_ROOT}/local.properties" | head -n1 | cut -d'=' -f2- || true)"
        if [[ -n "${SDK_FROM_PROPS}" && -d "${SDK_FROM_PROPS}" ]]; then
            export ANDROID_HOME="${SDK_FROM_PROPS}"
        fi
    elif [[ -d "/usr/lib/android-sdk" ]]; then
        export ANDROID_HOME="/usr/lib/android-sdk"
    fi
fi

if [[ -z "${ANDROID_HOME:-}" || ! -d "${ANDROID_HOME}" ]]; then
    echo "ERROR: Android SDK not found. Set ANDROID_HOME or configure sdk.dir in local.properties." >&2
    exit 1
fi

# 2. Compute clean versionName and monotonic integer versionCode
compute_version() {
    local raw_ver=""
    local is_snapshot=0

    if [[ -n "${OVERRIDE_VERSION}" ]]; then
        raw_ver="${OVERRIDE_VERSION#v}"
    elif git describe --tags --exact-match --match 'v[0-9]*' HEAD >/dev/null 2>&1; then
        raw_ver="$(git describe --tags --exact-match --match 'v[0-9]*' HEAD)"
        raw_ver="${raw_ver#v}"
    else
        is_snapshot=1
        local nearest_tag
        nearest_tag="$(git describe --tags --abbrev=0 --match 'v[0-9]*' 2>/dev/null || echo "v1.0.0")"
        raw_ver="${nearest_tag#v}"
    fi

    local semver_part="${raw_ver%%[-+]*}"
    local major=1 minor=0 patch=0
    IFS='.' read -r major minor patch _ <<< "${semver_part}"
    major="${major:-1}"
    minor="${minor:-0}"
    patch="${patch:-0}"
    if ! [[ "${major}" =~ ^[0-9]+$ && "${minor}" =~ ^[0-9]+$ && "${patch}" =~ ^[0-9]+$ ]]; then
        major=1; minor=0; patch=0
    fi

    local base_code=$(( major * 10000 + minor * 100 + patch ))
    if [[ "${is_snapshot}" -eq 1 && -z "${OVERRIDE_VERSION}" ]]; then
        local ymd short_sha
        ymd="$(date -u +%Y%m%d)"
        short_sha="$(git rev-parse --short=7 HEAD 2>/dev/null || echo "local")"
        APP_VERSION_NAME="${semver_part}+git${ymd}.${short_sha}"
    else
        APP_VERSION_NAME="${raw_ver}"
    fi
    APP_VERSION_CODE="${base_code}"
    export APP_VERSION_NAME APP_VERSION_CODE
}

compute_version
echo "==> Building OBD Publisher versionName=${APP_VERSION_NAME} (versionCode=${APP_VERSION_CODE})"

# 3. Validate signing mode
HAS_RELEASE_KEYSTORE=0
if [[ -n "${ANDROID_KEYSTORE_PATH:-}" && -f "${ANDROID_KEYSTORE_PATH}" && \
      -n "${ANDROID_KEYSTORE_PASSWORD:-}" && -n "${ANDROID_KEY_ALIAS:-}" && \
      -n "${ANDROID_KEY_PASSWORD:-}" ]]; then
    HAS_RELEASE_KEYSTORE=1
fi

if [[ "${REQUIRE_RELEASE_SIGNING}" -eq 1 && "${HAS_RELEASE_KEYSTORE}" -eq 0 ]]; then
    cat >&2 <<'EOF'
ERROR: Release signing credentials are required (--require-release-signing),
but ANDROID_KEYSTORE_PATH / ANDROID_KEYSTORE_PASSWORD / ANDROID_KEY_ALIAS / ANDROID_KEY_PASSWORD
are missing or ANDROID_KEYSTORE_PATH does not exist.

To generate a persistent release signing keystore and configure GitHub Actions Secrets:
  1. Generate a keystore locally (keep this file backed up outside the git repository):
       keytool -genkeypair -v \
         -keystore ~/obd-publisher-release.jks \
         -storetype PKCS12 \
         -keyalg RSA -keysize 4096 -validity 10000 \
         -alias obdpublisher \
         -dname "CN=OBD Publisher, O=GCoffland, C=US"
  2. Base64-encode the keystore for GitHub Actions:
       base64 -w0 ~/obd-publisher-release.jks
  3. Add these 4 Repository Secrets in GitHub -> Settings -> Secrets and variables -> Actions:
       - ANDROID_KEYSTORE_BASE64
       - ANDROID_KEYSTORE_PASSWORD
       - ANDROID_KEY_ALIAS        (e.g. obdpublisher)
       - ANDROID_KEY_PASSWORD
EOF
    exit 1
fi

# 4. Run JVM Unit Tests
if [[ "${SKIP_TESTS}" -eq 0 ]]; then
    echo "==> Running unit test suite (testDebugUnitTest)..."
    ./gradlew testDebugUnitTest --no-daemon \
        -PappVersionName="${APP_VERSION_NAME}" \
        -PappVersionCode="${APP_VERSION_CODE}"
fi

# 5. Locate Android SDK build-tools (apksigner, zipalign, aapt2)
find_build_tool() {
    local tool_name="$1"
    if [[ -d "${ANDROID_HOME}/build-tools" ]]; then
        local found
        found="$(find "${ANDROID_HOME}/build-tools" -maxdepth 2 -type f -name "${tool_name}" 2>/dev/null | sort -V | tail -n1 || true)"
        if [[ -n "${found}" && -x "${found}" ]]; then
            echo "${found}"
            return 0
        fi
    fi
    if command -v "${tool_name}" >/dev/null 2>&1; then
        command -v "${tool_name}"
        return 0
    fi
    return 1
}

APKSIGNER_BIN="$(find_build_tool apksigner || true)"
ZIPALIGN_BIN="$(find_build_tool zipalign || true)"
AAPT2_BIN="$(find_build_tool aapt2 || true)"

if [[ -z "${APKSIGNER_BIN}" ]]; then
    echo "ERROR: Could not locate apksigner in ${ANDROID_HOME}/build-tools or PATH." >&2
    exit 1
fi

# 6. Assemble and sign APK
rm -rf "${DIST_DIR}"
mkdir -p "${DIST_DIR}"

SAFE_FILE_VER="$(echo "${APP_VERSION_NAME}" | tr '+' '-')"

if [[ "${HAS_RELEASE_KEYSTORE}" -eq 1 ]]; then
    echo "==> Building production release-signed APK (:app:assembleRelease)..."
    ./gradlew :app:assembleRelease --no-daemon \
        -PappVersionName="${APP_VERSION_NAME}" \
        -PappVersionCode="${APP_VERSION_CODE}"

    BUILT_APK="${REPO_ROOT}/app/build/outputs/apk/release/app-release.apk"
    OUT_APK_NAME="obd-publisher_${SAFE_FILE_VER}.apk"
    cp -f "${BUILT_APK}" "${DIST_DIR}/${OUT_APK_NAME}"
else
    echo "==> No ANDROID_KEYSTORE_* env vars detected; building release bytecode signed with local debug key..."
    ./gradlew :app:assembleRelease --no-daemon \
        -PappVersionName="${APP_VERSION_NAME}" \
        -PappVersionCode="${APP_VERSION_CODE}"

    UNSIGNED_APK="${REPO_ROOT}/app/build/outputs/apk/release/app-release-unsigned.apk"
    DEBUG_KS="${HOME}/.android/debug.keystore"
    if [[ ! -f "${DEBUG_KS}" ]]; then
        mkdir -p "$(dirname "${DEBUG_KS}")"
        keytool -genkeypair -v \
            -keystore "${DEBUG_KS}" \
            -storepass android \
            -alias androiddebugkey \
            -keypass android \
            -keyalg RSA -keysize 2048 -validity 10000 \
            -dname "CN=Android Debug,O=Android,C=US" >/dev/null 2>&1
    fi

    OUT_APK_NAME="obd-publisher_${SAFE_FILE_VER}-debug-signed.apk"
    mkdir -p "${REPO_ROOT}/build-tmp"
    ALIGNED_TMP="${REPO_ROOT}/build-tmp/aligned.apk"
    if [[ -n "${ZIPALIGN_BIN}" ]]; then
        "${ZIPALIGN_BIN}" -f -p 4 "${UNSIGNED_APK}" "${ALIGNED_TMP}"
    else
        cp -f "${UNSIGNED_APK}" "${ALIGNED_TMP}"
    fi

    "${APKSIGNER_BIN}" sign \
        --ks "${DEBUG_KS}" \
        --ks-pass pass:android \
        --ks-key-alias androiddebugkey \
        --key-pass pass:android \
        --v1-signing-enabled false \
        --v2-signing-enabled true \
        --v3-signing-enabled true \
        --v4-signing-enabled false \
        --out "${DIST_DIR}/${OUT_APK_NAME}" \
        "${ALIGNED_TMP}"
    rm -rf "${REPO_ROOT}/build-tmp"
fi

FINAL_APK="${DIST_DIR}/${OUT_APK_NAME}"

# 7. Enforce < 95 MB size ceiling
APK_BYTES="$(stat -c '%s' "${FINAL_APK}")"
if (( APK_BYTES <= 0 )); then
    echo "ERROR: Built APK is empty: ${FINAL_APK}" >&2
    exit 1
fi
if (( APK_BYTES > MAX_APK_BYTES )); then
    echo "ERROR: Built APK (${APK_BYTES} bytes) exceeds 95 MB GitHub limit (${MAX_APK_BYTES} bytes)." >&2
    exit 1
fi

# 8. Verify APK v2/v3 cryptographic signature & print certificate SHA-256 fingerprint
echo "==> Verifying APK v2/v3 signature with apksigner..."
SIGN_INFO="$("${APKSIGNER_BIN}" verify --verbose --print-certs "${FINAL_APK}")"
echo "${SIGN_INFO}" | grep -E "Verified using|Signer #1 certificate SHA-256"

# 9. Verify APK manifest metadata with aapt2 if available
if [[ -n "${AAPT2_BIN}" ]]; then
    echo "==> Verifying APK package metadata with aapt2..."
    BADGING="$("${AAPT2_BIN}" dump badging "${FINAL_APK}")"
    echo "${BADGING}" | grep -E "^(package:|sdkVersion:|targetSdkVersion:|application-label:)"
fi

# 10. Generate and verify SHA-256 checksum file
(
    cd "${DIST_DIR}"
    sha256sum "${OUT_APK_NAME}" > "${OUT_APK_NAME}.sha256"
    sha256sum -c "${OUT_APK_NAME}.sha256"
)

APK_MB="$(awk "BEGIN { printf \"%.2f\", ${APK_BYTES} / (1024 * 1024) }")"
echo "==> SUCCESS: ${FINAL_APK} (${APK_MB} MB)"
echo "==> SHA256 : $(cat "${DIST_DIR}/${OUT_APK_NAME}.sha256")"
