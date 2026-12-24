# AGENTS.md — Engineering Guide for Coding Agents

This file provides architectural context, upstream lineage, and non-obvious platform/library invariants for AI coding agents working on **OBD Publisher** (`com.gcoffland.obdpublisher`). Read `README.md` first for user-facing features and wire formats, then follow every invariant below before modifying code.

---

## 1. Lineage & Divergences from Reference Implementations

OBD Publisher replaces a two-app setup ([`fr3ts0n/AndrOBD`](https://github.com/fr3ts0n/AndrOBD) + [`fr3ts0n/AndrOBD-Plugin`](https://github.com/fr3ts0n/AndrOBD-Plugin) `:MqttPublisher`) with a single standalone Kotlin `connectedDevice` Foreground Service.

### Why Standalone Instead of an AndrOBD Plugin
- **Android 10–17 Background Restrictions:** Cross-package `startService` plugin broadcast intents (`~50–100 intents/sec` during fast polling) and Background Activity Launch (BAL) restrictions made headless pocket startup and configuration brittle on modern Android / GrapheneOS.
- **End-to-End Backpressure & Durability:** Polling, SQLite persistence, and MQTT QoS 1 batching now live in one process with explicit coroutines, eliminating broadcast drops and unbounded Paho memory/file buffer stalls.

### What Is Adapted from `fr3ts0n/AndrOBD` (and What Intentionally Diverges)
- **Preserved 1:1 (`app/src/main/resources/obd/pids.csv` & `conversions.csv`):**
  - SAE J1979 Mode `01` byte offsets, bit offsets/lengths/masks, `snake_case` `mnemonic` names (`engine_speed`, `vehicle_speed`, `engine_coolant_temperature`, `cat_temperature_b1s1`, `rail_pressure_a`, `ecu_voltage`, `fuel_trim_short_b1`, `distance_since_ecu_reset`, etc.), and Metric/US Imperial linear scaling factors (`FACT`, `DIV`, `OFFS`, `PhOf`).
  - **CRITICAL SCHEMA RULE:** Never rename `mnemonic` values in `pids.csv`. Downstream consumers (e.g., Node-RED / PostgreSQL / TimescaleDB) key on exact AndrOBD `snake_case` metric names.
- **Intentional Divergences from `fr3ts0n/AndrOBD`:**
  1. **Zero Placeholders (`"N/A"` Eliminated) & SAE J1979 Byte-A Multi-Sensor Bitmask Checks:** Stock AndrOBD pre-populates PID tables, emits `"n/a"` on truncated multi-sensor frames, and decodes zero-filled trailing Bank B / Sensor N bytes on multi-sensor PIDs (`0x66`–`0x9C`, e.g., `0x67`, `0x68`, `0x6D`) into phantom `0.00 kPa` / `-40.00 °C` values on inline-4 engines. OBD Publisher checks Byte A (`payload[0]`) hardware-support bits in `ObdPidCatalog.BYTE_A_SUPPORT_BITS` and **never** emits `0`, `null`, `""`, or `"N/A"` for unsupported or truncated fields.
  2. **Clean Decimal Rounding:** Stock AndrOBD uses 32-bit `float` math, producing IEEE-754 artifacts when serialized to JSON. `PidConversion.Linear` uses `Double` + `BigDecimal` (`scale = 4`, `HALF_UP`, `stripTrailingZeros()`).
  3. **Continuous Per-Metric Deadline Scheduler + Hold-Time "Proven Bounds" Optimizer + Plateau-Corner RBE + 3-Strike Dead-PID Pruning:** Every discovered metric persists its own schedule (`MODE_INTERVAL` with `0 ms` Max Speed or custom ms, `MODE_STATIC`, `MODE_DISABLED`, `isLocked`, with `number_fault_codes` & `status_mil` defaulting to `15s` locked) and exact bracketed interior hold-time bounds (`provenLowerBoundMs = t_last - t_first`, `provenUpperBoundMs = t_after - t_before`, `interiorStatesCount`, `zeroChangeRidesCount`, `cumulativeUnchangedMs`, `maxUnbrokenHoldMs`) in Room v3 (`metric_profiles`, migrated non-destructively via `MIGRATION_1_2` and `MIGRATION_2_3`). `ProvenBoundsTracker` uses exact `1e-6` digital register equality, ignores unbracketed ride-start/ride-end states, and observes **100% of raw polled samples** *before* `PlateauDeduplicator` suppresses middle plateau duplicates while preserving ride-start, both plateau corners (`t_first`, `t_last`), transitions, and end-of-ride `flushAllHeldCorners()` prior to final MQTT shutdown flush.

---

## 2. Critical Platform & Library Pitfalls (Do Not Regress)

### A. Android Conscrypt mTLS (`mqtt/MqttManager.kt`)
- **MUST extend `X509ExtendedKeyManager` (not `X509KeyManager`) and override BOTH `chooseClientAlias` AND `chooseEngineClientAlias` to unconditionally return the configured `alias`:**
  - Android's Conscrypt TLS 1.2/1.3 stack drives `SSLEngine` under the hood and frequently passes `issuers` or `keyType` constraints that cause standard `KeyManager` implementations to return `null` and silently omit the client certificate during the TLS handshake (causing mTLS reverse proxies like Nginx to fail `$ssl_client_verify` and return HTTP 302/400/403 on WebSocket upgrade).
- **Preserve System Trust Store:** Always initialize `SSLContext.getInstance("TLS")` with `sslContext.init(arrayOf<KeyManager>(extendedKeyManager), null, null)` — keeping `TrustManager[]` as `null` preserves Android's system CA store for server certificate validation.
- **Threading:** `KeyChain.getPrivateKey(context, alias)` and `KeyChain.getCertificateChain(context, alias)` block on Binder IPC and throw `IllegalStateException` if called on the main thread. Keep all `MqttManager` connection/test calls on `Dispatchers.IO`.
- **Apply to Both `ssl://` and `wss://`:** Attach `options.socketFactory` whenever `config.isTlsScheme()` is true (`ssl` or `wss`) and `mtlsEnabled` is true.

### B. Eclipse Paho MQTTv3 WebSocket Bug (`mqtt/MqttManager.kt`)
- **MUST keep `options.mqttVersion = MqttConnectOptions.MQTT_VERSION_3_1_1`:**
  - In `org.eclipse.paho.client.mqttv3:1.2.5`, leaving `mqttVersion = 0` (`MQTT_VERSION_DEFAULT`) causes Paho to auto-retry with MQTT 3.1 if the initial connect fails, reusing the same `WebSocketSecureNetworkModule` `PipedOutputStream` and throwing `java.io.IOException: Already connected` (Eclipse Paho Issue #481), which completely masks the underlying TLS/HTTP/auth exception.

### C. Store-and-Forward Durability Contract (`db/` & `mqtt/UploadScheduler.kt`)
- **Room SQLite (`pending_readings`) is the single source of truth for offline buffering:**
  - Paho is intentionally configured with `MemoryPersistence()` and `isCleanSession = true` so Paho's internal file persistence cannot corrupt or duplicate in-flight delivery tokens.
  - **At-Least-Once Rule:** `UploadScheduler` MUST call `repository.markBatchAcked(ids)` **only after** `mqttManager.publishBatchAwaitAck(...)` (`qos = 1`, `retained = false`) returns from `token.waitForCompletion(...)`.
  - **Never set `retained = true`** on telemetry batches.

### D. Strict Real-Data-Only & `PidPruneTracker` Bus-Epoch Guard (`obd/ObdPoller.kt`)
- **Never inject fallback Mode `01` PIDs** that were not advertised in the ECU's `0100`–`01C0` bitmasks (only `ATRV` adapter voltage is allowed when `0x42` is unsupported or pruned).
- **Keep `busSuccessEpoch` check in `PidPruneTracker`:** Strikes 2 and 3 for a PID only advance when `busSuccessEpoch` has incremented since the previous strike (proving the ECU is still answering other PIDs). Without this guard, turning the vehicle's ignition off would prune all active Fast-tier PIDs in ~2 seconds before `engineOffTimeoutSec` (`30 s`) triggers clean shutdown.

### E. TargetSDK 36 Edge-to-Edge & IME `WindowInsets` (`res/values/themes.xml` & `ui/MainActivity.kt`)
- **NEVER add `<item name="android:fitsSystemWindows">true</item>` to `themes.xml`:**
  - `android:fitsSystemWindows` is a `View` attribute; setting it in an Activity theme causes every inflated child `View` to inherit it and collapse/overwrite its padding whenever a dialog or soft keyboard (`IME`) dispatches `WindowInsets` on Android 16/17 (`targetSdk = 36`).
  - Keep `ViewCompat.setOnApplyWindowInsetsListener(binding.rootContainer)` strictly on the root container in `MainActivity.kt` returning `WindowInsetsCompat.CONSUMED`.

### F. AGP 9.x Built-In Kotlin & Zero Google Play Services (`build.gradle.kts`, `app/build.gradle.kts`)
- **AGP 9.5.1 has built-in Kotlin support:** Do **not** apply `id("org.jetbrains.kotlin.android")` — it conflicts with AGP 9's built-in Kotlin compiler. KSP (`com.google.devtools.ksp`) works directly alongside `com.android.application`.
- **Zero Google Play Services:** Target environment includes GrapheneOS without Play Services. Use only pure AOSP / AndroidX / Material 3 APIs (e.g., `BluetoothDevice.ACTION_ACL_CONNECTED`, `UiModeManager.ACTION_ENTER_CAR_MODE`, `MediaStore.Downloads`).

### G. Neutral Defaults & Password Redaction (`config/DaemonPrefs.kt`, `log/AppLogger.kt`)
- **Keep repository setup-agnostic:** Never hardcode personal broker hostnames, domains, topic prefixes, usernames, or `mtlsEnabled = true` in defaults, UI strings, or unit tests.
- **Secret Safety:** Any new credential field must be registered with `AppLogger.setRedactedSecret(...)` and masked in `DaemonConfig.redactedSummary()` so exported `.log` files can be pasted directly into AI coding agents safely.

---

## 3. Build, Test & Verification Workflow

Always run Gradle with `--no-daemon` in headless/container environments and verify **both** unit tests and full APK assembly before committing:

```bash
./gradlew testDebugUnitTest --no-daemon
./gradlew assembleDebug --no-daemon
```

- **Classpath Resources in JVM Tests:** `pids.csv` and `conversions.csv` live under `app/src/main/resources/obd/` (not Android `assets/`) specifically so `ObdPidCatalog` loads identically in pure JVM JUnit tests (`testDebugUnitTest`) and on Android without Robolectric.
- **Pure-JVM Testability Pattern:** Keep protocol parsers (`ElmProtocolParser`), PID pruning (`PidPruneTracker`), trigger state transitions (`TriggerEvaluator`), batch serialization (`BatchPayloadSerializer`), and log rotation/redaction (`RotatingLogEngine`) free of `android.*` runtime dependencies so every state machine edge case is covered by fast JUnit tests under `app/src/test/`.

---

## 4. Reading Diagnostic Logs Exported from the App

Users export combined logs via the **Logs** tab (`Share .log` or `Save Downloads`), which concatenates a non-secret device/config header + `obd_publisher.log.1` + `obd_publisher.log`. Key log prefixes when diagnosing field issues:

- `[TRIGGER]` — Bluetooth `ACL_CONNECTED` / `ACL_DISCONNECTED`, `ENTER_CAR_MODE` / `EXIT_CAR_MODE`, `BOOT_COMPLETED`, and active multi-device trigger set transitions.
- `[SERVICE]` — Foreground promotion, permissions & battery-optimization audit (`batteryUnrestricted`), `WakeLock` lifecycle, graceful shutdown reasons, and 10-second `HEARTBEAT` lines (`phase | Poll(hz, max, timed, static, off, elmErrors) | RBE(raw, queued, suppressed, saved) | SQLite(pending) | MQTT(state, batchesAcked, rowsAcked)`).
- `[BT]` / `[OBD]` — RFCOMM wake-up retries, raw `AT` init TX/RX lines, `0100`–`01C0` bitmask discovery, skipped/truncated frame warnings, and `Pruned unresponsive PID 0xXX (...)` events.
- `[OPTIMIZER]` — Human-approved safe-bound rate updates (`Applied safe bound <metric>: <old> -> <new> (<reason>)`), `0 ms` lower-bound re-probe resets when slowdowns free CAN bus bandwidth, manual config/lock updates, and bound resets.
- `[RBE]` — End-of-ride plateau-corner flushes (`Flushed N end-of-ride plateau corners (...)`) guaranteed to commit to SQLite before final MQTT shutdown flush.
- `[MTLS]` / `[MQTT]` / `[UPLOAD]` — `KeyChain` key algorithm, cert chain Subject/Issuer DNs, `handshakeRequestedCert` (`chooseClientAlias` / `chooseEngineClientAlias` invocation proof), Paho connect/disconnect callbacks, and SQLite QoS 1 drain counts.
