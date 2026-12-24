# OBD Publisher

**OBD Publisher** is a standalone, headless Android OBD-II to MQTT telemetry application written in Kotlin (`minSdk = 31`, `targetSdk = 36`) with **zero Google Play Services dependencies** (fully compatible with GrapheneOS and stock Android 12+).

It connects directly to a Classic Bluetooth SPP ELM327 / STN2120 adapter (such as an `OBDLink MX+`), polls instantaneous SAE J1979 Mode `01` ECU metrics using a **Continuous Per-Metric Deadline Scheduler** paired with an exact **Hold-Time "Proven Bounds" Optimizer**, deduplicates flat plateaus via **Plateau-Corner Report-by-Exception (RBE)**, persists queued readings into a local SQLite (Room) store-and-forward buffer, and publishes batched JSON payloads over MQTT (`tcp`, `ssl`, `ws`, or `wss`) with optional hardware-backed Android `KeyChain` mTLS client certificates.

---

## Key Features

- **Zero-Touch Pocket Operation (`connectedDevice` Foreground Service):**
  - Automatically wakes and starts polling while locked in a pocket when connected to your vehicle, and shuts down cleanly to **0% idle battery** when you park.
  - **Multi-Device Bluetooth Auto-Start / Auto-Stop:** Select one or more paired Bluetooth devices (car head units, Wireless Android Auto adapters, multiple vehicles). Starts automatically when **any** selected device connects (**OR** logic), and stops once **all** active trigger sources disconnect.
  - **Android Auto / Car Mode Trigger:** Optional pure-AOSP `UiModeManager` Car Mode trigger (no Google Play Services required).
  - **Engine-Off Idle Safeguard:** Automatically flushes pending SQLite readings and stops the service if the OBD Bluetooth socket drops or the ECU stops responding (`NO DATA` / `UNABLE TO CONNECT`) for a configurable timeout (default `30 s`).

- **Direct Classic Bluetooth SPP & Continuous Per-Metric Deadline Polling:**
  - Connects via RFCOMM SPP (`00001101-0000-1000-8000-00805F9B34FB`) with automatic wake-up retry backoff (3 retries over 15 seconds) for sleeping adapters.
  - Dynamically discovers all supported Mode `01` PIDs (`0100` through `01C0`), merging bitmasks across multiple responding ECUs (e.g., ECM + TCM) and reassembling multi-frame ISO-TP CAN responses.
  - Every discovered ECU metric has its own live-editable schedule: **`0 ms` (Max Speed)**, **any continuous interval** (e.g., `500 ms`, `3.5 s`, `15 s`, `5 m`), **`STATIC` (once per drive)**, or **`DISABLED`**, with per-metric **Lock / Pin Rate** controls in the **Data** tab.
  - Polls **instantaneous** ECU readings (never averaged on the phone), stamped with the exact epoch millisecond the ECU replied.
  - Uses `fr3ts0n/AndrOBD`-compatible `snake_case` metric names and supports **US Imperial (`°F`, `mph`, `psi`, `mi`)** or **Metric (`°C`, `km/h`, `kPa`, `km`)** units, plus `ATRV` supply voltage fallback when PID `0142` is unsupported.

- **Hold-Time "Proven Bounds" Optimizer (Human-in-the-Loop, Zero Heuristics):**
  - Uses exact digital ECU equality (`|a - b| <= 1e-6`, never masking small odometer or runtime increments) and tracks complete bracketed interior state holds (`A -> B -> C`) within each ride to compute exact **Proven Minimum Hold Time (`provenLowerBoundMs = t_last - t_first`)** and **Proven Maximum Hold Ceiling (`provenUpperBoundMs = t_after - t_before`)**, compounding across rides via running minimum while ignoring truncated ride-start and ride-end boundary states.
  - Exposes both bounds clearly per metric in the **Data** tab (`Min Proven Hold` and `Max Ceiling`), recommending the exact Nyquist safe period (`provenLowerBoundMs / 2`, or `STATIC` after `>= 2` zero-change rides and `>= 20 min` cumulative observation) via per-item **`Set <rate>`** and bulk **`Apply All Safe Bounds (N)`** buttons (`number_fault_codes` and `status_mil` default to `15s` locked).
  - Automatically resets censored `provenLowerBoundMs == 0L` on remaining `0 ms` metrics whenever slowdowns free up CAN bus bandwidth so faster bus loops can measure true multi-sample hold times.

- **Plateau-Corner Report-by-Exception (RBE) Deduplication (`PlateauDeduplicator`):**
  - Runs strictly *after* `ProvenBoundsTracker` (which observes 100% of raw polled samples) and *before* SQLite `pending_readings` insertion, keeping the MQTT JSON batch wire contract and PostgreSQL schema 100% unchanged.
  - Emits the **first reading of each ride**, **both corners (`t_first` and `t_last`) of every constant plateau** (preventing diagonal chart interpolation ramps), **every value transition**, optional **Max Silence Heartbeats** (`Off`, `60s`, `300s`), and **all pending end-of-ride corners (`flushAllHeldCorners()`)** prior to final MQTT shutdown flush.

- **Strict Real-Data-Only Policy & SAE J1979 Byte-A Multi-Sensor Bitmask Filtering:**
  - Enforces ECU bitmask intersection, SAE J1979 Byte-A hardware-support bitmask checks on multi-channel PIDs (`0x67`, `0x68`, `0x6D`, etc. so non-existent Bank 2 / Rail B channels never emit `0.00` or `-40.00`), invalid/truncated frame filtering, 3-strike dead-PID auto-pruning, and zero synthetic repeats so `0`, `null`, `""`, or `"N/A"` placeholders never enter SQLite or MQTT.

- **Decoupled SQLite Store-and-Forward Queue & Burst Uploader:**
  - Every decoded reading is written to a local Room SQLite table (`pending_readings`) before any network I/O occurs, surviving cellular dead zones, underground garages, and process restarts.
  - Configurable upload schedule: **Continuous (`0 s`)** or **Burst Mode** (e.g., every `10 s`, `30 s`, `60 s`) draining up to `200` readings per MQTT message.
  - **At-Least-Once (`QoS 1`) Delivery Guarantee:** Rows are deleted from SQLite **only after** the MQTT broker returns a `QoS 1` `PUBACK`. Includes a configurable FIFO row cap (default `500,000` rows) to bound local storage.

- **MQTT over TCP / TLS / WebSockets + Hardware-Backed mTLS:**
  - Protocol dropdown supporting `tcp`, `ssl`, `ws`, and `wss` transports (explicitly pinned to MQTT `3.1.1`).
  - Optional MQTT username/password authentication and hardware-backed Android `KeyChain` mTLS client certificate authentication (`X509ExtendedKeyManager` compatible with Android Conscrypt TLS 1.2 / 1.3 while preserving Android's system CA trust store).
  - Built-in **Test MQTT** and **Test OBD** diagnostic dialogs with copyable TLS/mTLS handshake and adapter reports.

- **Structured Rotating Logs with Secret Redaction:**
  - Thread-safe rotating file logger (`5 MB` x 2 files: `obd_publisher.log` + `obd_publisher.log.1`), periodic 10-second health heartbeats, and a live filterable monospace viewer (`ALL`, `ERROR`, `TRIGGER`, `OBD`, `OPTIMIZER`, `RBE`, `SQLITE`, `MQTT`, `MTLS`).
  - Automatically redacts configured passwords (`***`) across log messages, stack traces, and exported configuration headers.
  - One-tap **Share `.log`**, **Save to Downloads**, **Copy**, and **Clear** actions.

---

## Architecture

```text
+--------------------+      Bluetooth RFCOMM SPP       +---------------------------+
|  OBD-II Adapter    | <-----------------------------> |  ObdPoller + Deadline     |
| (ELM327 / STN2120) |   AT Init, 0100..01C0 Discovery |  Scheduler + 3-Strike     |
+--------------------+   Per-Metric Mode 01 + ATRV     |  PID Pruner               |
                                                       +-------------+-------------+
                                                                     |
                                                     100% of raw polled readings
                                                                     v
                                                       +---------------------------+
                                                       |   ProvenBoundsTracker     |
                                                       | (Room v3 metric_profiles) |
                                                       +-------------+-------------+
                                                                     |
                                                       Plateau-Corner RBE Filter
                                                      (t_first, t_last, changes)
                                                                     v
                                                       +---------------------------+
                                                       |     Room SQLite (v3)      |
                                                       |     pending_readings      |
                                                       +-------------+-------------+
                                                                     |
                                                       Continuous (0s) or Burst (>0s)
                                                        chunks of up to 200 rows
                                                                     |
                                                                     v
+--------------------+    MQTT v3.1.1 (QoS 1, Retain=0) +--------------------------+
|    MQTT Broker     | <------------------------------- |      MqttManager &       |
| tcp/ssl/ws/wss     |    Delete rows ONLY on PUBACK    |     UploadScheduler      |
+--------------------+    Optional Auth + KeyChain mTLS +--------------------------+
```

---

## Continuous Per-Metric Polling & Step-Down Optimizer (`Data` Tab)

| Mode | Interval | Behavior |
| :--- | :--- | :--- |
| **Max Speed (`INTERVAL`)** | `0 ms` | Default for newly discovered metrics so true fastest change velocity (`minChangeIntervalMs`) is measured immediately; runs continuously after any due timed PIDs. |
| **Timed (`INTERVAL`)** | `> 0 ms` (any custom ms/sec/min) | Polled ahead of `0 ms` PIDs whenever `nowMs >= nextDueMs` so timed metrics never starve. On multi-metric hex PIDs, only sub-metrics currently due are emitted. |
| **Static (`STATIC`)** | Once per drive | Polled once on connect per drive session; automatically alerts in the **Data** tab (`Enable → 15s`) if a `STATIC` metric ever changes value on a later drive. |
| **Disabled (`DISABLED`)** | Never | Excluded from OBD polling (and filtered out on shared hex PIDs). |

---

## Data Integrity & Strict Real-Data-Only Rules

OBD Publisher is designed to feed downstream time-series databases without polluting tables with synthetic defaults or placeholder strings:

1. **Intersect with ECU Bitmask (`0100`–`01C0`):** Only schedules Mode `01` PIDs explicitly reported as supported by the vehicle's responding ECUs (plus `ATRV` adapter supply voltage when PID `0142` is unsupported or unresponsive). Never pre-populates a PID table or emits default `0` values for unsupported PIDs.
2. **SAE J1979 Multi-Sensor Byte-A Hardware Bitmask Filtering:** Honors Byte A (`payload[0]`) channel-support bits on multi-sensor Mode `01` PIDs (`0x66`–`0x9C`, including `0x67` coolant sensors, `0x68` intake air temperature sensors, and `0x6D` fuel rail A/B pressure & temperature) so unsupported Bank 2 / Rail B slots never emit `0.00` or `-40.00`.
3. **Skip Invalid, Missing, or Truncated Replies:** Readings are persisted to SQLite only when the ECU returns a valid, properly framed Mode `01` response (`41 <PID> <bytes>`) containing the full byte width required by each field. Adapter replies such as `NO DATA`, `?`, `ERROR`, `STOPPED`, `CAN ERROR`, empty frames, or truncated multi-sensor payloads are logged and skipped — never emitted as `0`, `null`, `""`, or `"N/A"`.
4. **Auto-Prune Dead PIDs (`PidPruneTracker`):** If a PID advertised by the ECU bitmask returns `NO DATA` or `?` **3 consecutive times** while the ECU bus is actively answering other PIDs, it is dropped from the active poll list for the remainder of that drive and logged (`[OBD] Pruned unresponsive PID 0xXX (<metric>)`) so bus bandwidth and polling rate (`Hz`) are not wasted. (Requires other ECU replies to advance between strikes so turning the engine off does not falsely prune active PIDs before the engine-off safeguard fires.)
5. **No Synthetic Repeats:** Never caches or re-emits stale telemetry values from a previous poll cycle when a read fails.

---

## MQTT Wire Contract

### Batched Telemetry
- **Topic:** `<topic_prefix>/batch` (or `batch` if Topic Prefix is left empty)
- **QoS:** `1` (At Least Once)
- **Retained:** `false` (never retained)
- **Payload:** UTF-8 JSON array of up to `200` validated reading objects:

```json
[
  {"ts": 1797359824551, "m": "engine_speed", "v": 2150.5},
  {"ts": 1797359824568, "m": "vehicle_speed", "v": 64.2},
  {"ts": 1797359824585, "m": "ecu_voltage", "v": 14.22}
]
```

| Field | Type | Description |
| :--- | :--- | :--- |
| `ts` | `Long` | Epoch milliseconds stamped the instant the ECU response completed. |
| `m` | `String` | `snake_case` metric mnemonic matching `fr3ts0n/AndrOBD` Mode `01` definitions. |
| `v` | `Number` or `String` | Converted finite numeric measurement (or non-empty textual status); never `null` or `"N/A"`. |

### Connection Test
- **Topic:** `<topic_prefix>/test` (or `test` if Topic Prefix is empty)
- **Payload:** `{"ts": 1797359900000, "val": "connection_test"}`

---

## Configuration Defaults

| Setting | Default | Notes |
| :--- | :--- | :--- |
| **Units** | US Imperial (`true`) | `°F`, `mph`, `psi`, `mi` (toggle off for Metric `°C`, `km/h`, `kPa`, `km`) |
| **New PID Default Interval** | `0 ms` | Max speed probing for newly discovered metrics (`number_fault_codes` & `status_mil` default to `15s` locked) |
| **Min Zero-Change Time Before Static** | `20 min` | Cumulative unchanged duration across `>= 2` zero-change rides before recommending `Static` |
| **Engine-Off Timeout** | `30 s` | Flushes end-of-ride RBE corners & SQLite queue and stops service after 30s of ECU silence |
| **Car Mode Trigger** | `true` | Auto-start/stop on AOSP `ACTION_ENTER_CAR_MODE` / `ACTION_EXIT_CAR_MODE` |
| **Plateau RBE Deduplication** | `true` | Emits ride start, both plateau corners, transitions, and ride end |
| **Max Silence Heartbeat** | `Off (Pure RBE)` | Dropdown options: `Off (Pure RBE)`, `60s`, `300s` |
| **Upload Interval** | `10 s` | `0 s` = Continuous real-time; `> 0 s` = Burst mode every N seconds |
| **Max SQLite Cache Rows** | `500,000` | Oldest rows evicted FIFO only if cap is exceeded |
| **MQTT Protocol** | `tcp` | Dropdown options: `tcp` (`1883`), `ssl` (`8883`), `ws` (`80`), `wss` (`443`) |
| **Broker Host** | *(empty)* | User-configured hostname or IP |
| **Topic Prefix** | *(empty)* | Optional prefix (`<prefix>/batch` when set, `batch` when empty) |
| **mTLS Client Certificate** | `false` | Optional Android `KeyChain` hardware-backed client cert for `ssl` / `wss` |
| **Verbose Logging** | `false` | Logs raw OBD hex replies and full MQTT batch payloads when enabled |

---

## Downloading & Installing APK Releases (Android 12+ / GrapheneOS)

### Option 1: Direct Download from GitHub Releases
1. Download the latest signed `.apk` and `.apk.sha256` from [**GitHub Releases**](https://github.com/GCoffland/OBD-Publisher/releases/latest).
2. *(Optional)* Verify file integrity and signing certificate fingerprint:
   ```bash
   sha256sum -c obd-publisher_*.apk.sha256
   apksigner verify --print-certs obd-publisher_*.apk
   ```
   *(On GrapheneOS, you can also verify the signing certificate SHA-256 digest shown in each GitHub Release using [AppVerifier](https://github.com/soupslurpr/AppVerifier).)*
3. Open the `.apk` on your device to install or upgrade in place (all releases share the same persistent signing key so upgrades preserve your SQLite telemetry queue, Proven Bounds, and MQTT/mTLS configuration).

### Option 2: Automatic Updates via Obtainium (Recommended on GrapheneOS)
Add this repository URL directly in [**Obtainium**](https://github.com/ImranR98/Obtainium) for Play-Services-free update notifications and in-place upgrades:
```text
https://github.com/GCoffland/OBD-Publisher
```

---

## Setup Guide (Android 12+ / GrapheneOS)

1. **Pair Bluetooth Devices:** Pair your OBD-II adapter (e.g., `OBDLink MX+`) and any trigger Bluetooth devices (car stereo / Wireless Android Auto adapter) in Android System Bluetooth settings.
2. **Grant Pocket Readiness Permissions (Status Tab):**
   - Tap **Grant Perms** to allow Nearby Devices (`BLUETOOTH_CONNECT`, `BLUETOOTH_SCAN`) and Foreground Notifications (`POST_NOTIFICATIONS`).
   - Tap **Unrestricted Bat** to exempt **OBD Publisher** from background battery restrictions so locked-screen pocket launches and long drives are never throttled.
3. **Configure Adapter, Triggers & MQTT (Settings Tab):**
   - Select your paired **OBD Adapter** and preferred unit system (**US Imperial** or **Metric**).
   - Optionally select one or more **Trigger Bluetooth Devices** and/or **Android Auto / Car Mode**.
   - Select your MQTT **Protocol** (`tcp`, `ssl`, `ws`, or `wss`), enter your **Broker Host**, **Port**, optional **Topic Prefix**, and optional **MQTT Username / Password**.
   - For mutual TLS (`ssl` or `wss`), enable **mTLS Client Certificate** and select your installed user certificate via the Android `KeyChain` picker.
4. **Verify End-to-End (Status Tab):**
   - Tap **Test MQTT** to verify DNS, TLS/mTLS client-certificate presentation, broker authentication, and `QoS 1` `PUBACK`.
   - With vehicle ignition on, tap **Test OBD** to verify RFCOMM SPP connectivity, adapter firmware (`ATZ`), battery voltage (`ATRV`), and `0100` supported PID response.

---

## Building & Testing

### Prerequisites
- JDK 17+
- Android SDK (`compileSdk = 37`, `targetSdk = 36`, `minSdk = 31`) configured via `ANDROID_HOME` or `local.properties` (`sdk.dir=/path/to/android-sdk`)

### Run Unit Tests
```bash
./gradlew testDebugUnitTest
```

### Build Standardized Release / Distributable APK
```bash
bash scripts/build-apk.sh
```
Runs the full JUnit test suite, builds and signs the APK (using `ANDROID_KEYSTORE_*` environment variables when set, or local `~/.android/debug.keystore` fallback for contributor builds), verifies APK Signature Scheme v2/v3 and `< 95 MB` size bounds, and writes the installable package + checksum to:
```text
dist-apk/obd-publisher_<version>.apk
dist-apk/obd-publisher_<version>.apk.sha256
```

### Build Debug APK Only
```bash
./gradlew assembleDebug
```
The debug APK is written to `app/build/outputs/apk/debug/app-debug.apk`.

### Maintainer Setup: Release Signing & Automated GitHub Releases
GitHub Actions (`.github/workflows/release-apk.yml`) automatically runs unit tests, builds a release-signed APK, uploads workflow artifacts, and publishes `obd-publisher_<version>.apk` + `.sha256` to **GitHub Releases** whenever a `v*` tag is pushed (or on manual `workflow_dispatch`):

1. **Generate a persistent release signing keystore once** (back up securely outside the Git repo):
   ```bash
   keytool -genkeypair -v \
     -keystore ~/obd-publisher-release.jks \
     -storetype PKCS12 \
     -keyalg RSA -keysize 4096 -validity 10000 \
     -alias obdpublisher \
     -dname "CN=OBD Publisher, O=GCoffland, C=US"
   ```
2. **Add 4 Repository Secrets** in GitHub (`Settings -> Secrets and variables -> Actions`):
   - `ANDROID_KEYSTORE_BASE64`: output of `base64 -w0 ~/obd-publisher-release.jks`
   - `ANDROID_KEYSTORE_PASSWORD`: keystore password
   - `ANDROID_KEY_ALIAS`: `obdpublisher`
   - `ANDROID_KEY_PASSWORD`: key password
3. **Publish a new APK release** by pushing a version tag:
   ```bash
   git tag v1.0.0
   git push origin v1.0.0
   ```

---

## Project Layout

```text
app/src/
├── main/
│   ├── AndroidManifest.xml
│   ├── java/com/gcoffland/obdpublisher/
│   │   ├── ObdTelemetryApp.kt
│   │   ├── config/DaemonPrefs.kt           # Reactive SharedPreferences, RBE options & URI normalization
│   │   ├── db/                             # Room v3 (pending_readings + metric_profiles + MIGRATION_1_2 & MIGRATION_2_3)
│   │   ├── log/AppLogger.kt                # Thread-safe 5 MB rotating file logger + secret redaction
│   │   ├── mqtt/                           # Paho MQTT 3.1.1, KeyChain X509ExtendedKeyManager mTLS, burst scheduler
│   │   ├── obd/                            # ELM327 parser, Byte-A catalog, deadline scheduler, ProvenBoundsTracker, PlateauDeduplicator
│   │   ├── service/                        # connectedDevice Foreground Service, WakeLock, 10s heartbeat
│   │   ├── trigger/                        # Multi-device ACL & Car Mode auto-start/auto-stop evaluator
│   │   └── ui/                             # Material 3 4-tab UI (Status, Data, Settings, Logs) + MetricConfigBottomSheet
│   └── resources/obd/
│       ├── pids.csv                        # SAE J1979 Mode 01 PID bit/byte definitions & mnemonics
│       └── conversions.csv                 # Metric & US Imperial scaling factors
└── test/java/com/gcoffland/obdpublisher/
    ├── log/AppLoggerTest.kt                # Password redaction & 5 MB log file rotation tests
    ├── mqtt/BatchPayloadSerializerTest.kt  # Wire-contract JSON batching, placeholder filtering, defaults
    ├── obd/ElmProtocolParserTest.kt        # Multi-ECU bitmasks, ISO-TP multi-frame CAN, ATRV, ELM errors
    ├── obd/MetricDeadlineSchedulerTest.kt  # Timed vs 0ms ordering, shared-PID sub-metric filtering, live updates
    ├── obd/MetricOptimizerTest.kt          # Exact 1e-6 digital equality, truncation immunity, Proven Bounds L/U, zero-change Static
    ├── obd/ObdPidCatalogTest.kt            # Metric/Imperial conversions, Byte-A bitmask, 3-strike PID pruner
    ├── obd/PlateauDeduplicatorTest.kt      # 4-event plateau-corner RBE exactness, heartbeat & end-of-ride flush tests
    └── trigger/TriggerEvaluatorTest.kt     # Multi-device ANY-connect / ALL-disconnect trigger rules
```

---

## Acknowledgments

- SAE J1979 Mode `01` PID definitions (`pids.csv`) and unit conversion tables (`conversions.csv`) are adapted from [fr3ts0n/AndrOBD](https://github.com/fr3ts0n/AndrOBD).
- MQTT client transport provided by [Eclipse Paho Java Client (`mqttv3`)](https://github.com/eclipse-paho/paho.mqtt.java).
