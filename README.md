# OBD Publisher

**OBD Publisher** is a standalone, headless Android OBD-II to MQTT telemetry application written in Kotlin (`minSdk = 31`, `targetSdk = 36`) with **zero Google Play Services dependencies** (fully compatible with GrapheneOS and stock Android 12+).

It connects directly to a Classic Bluetooth SPP ELM327 / STN2120 adapter (such as an `OBDLink MX+`), polls instantaneous SAE J1979 Mode `01` ECU metrics across a 3-tier schedule, persists every reading into a local SQLite (Room) store-and-forward queue, and publishes batched JSON payloads over MQTT (`tcp`, `ssl`, `ws`, or `wss`) with optional hardware-backed Android `KeyChain` mTLS client certificates.

---

## Key Features

- **Zero-Touch Pocket Operation (`connectedDevice` Foreground Service):**
  - Automatically wakes and starts polling while locked in a pocket when connected to your vehicle, and shuts down cleanly to **0% idle battery** when you park.
  - **Multi-Device Bluetooth Auto-Start / Auto-Stop:** Select one or more paired Bluetooth devices (car head units, Wireless Android Auto adapters, multiple vehicles). Starts automatically when **any** selected device connects (**OR** logic), and stops once **all** active trigger sources disconnect.
  - **Android Auto / Car Mode Trigger:** Optional pure-AOSP `UiModeManager` Car Mode trigger (no Google Play Services required).
  - **Engine-Off Idle Safeguard:** Automatically flushes pending SQLite readings and stops the service if the OBD Bluetooth socket drops or the ECU stops responding (`NO DATA` / `UNABLE TO CONNECT`) for a configurable timeout (default `30 s`).

- **Direct Classic Bluetooth SPP & 3-Tier Instantaneous Polling:**
  - Connects via RFCOMM SPP (`00001101-0000-1000-8000-00805F9B34FB`) with automatic wake-up retry backoff (3 retries over 15 seconds) for sleeping adapters.
  - Dynamically discovers all supported Mode `01` PIDs (`0100` through `01C0`), merging bitmasks across multiple responding ECUs (e.g., ECM + TCM) and reassembling multi-frame ISO-TP CAN responses.
  - Polls **instantaneous** ECU readings (never averaged on the phone), stamped with the exact epoch millisecond the ECU replied.
  - Uses `fr3ts0n/AndrOBD`-compatible `snake_case` metric names and supports **US Imperial (`°F`, `mph`, `psi`, `mi`)** or **Metric (`°C`, `km/h`, `kPa`, `km`)** units, plus `ATRV` supply voltage fallback when PID `0142` is unsupported.

- **Strict Real-Data-Only Policy (Never Emits Placeholders):**
  - Enforces bitmask intersection, invalid/truncated frame filtering, 3-strike dead-PID auto-pruning, and zero synthetic repeats so `0`, `null`, `""`, or `"N/A"` placeholders never enter SQLite or MQTT.

- **Decoupled SQLite Store-and-Forward Queue & Burst Uploader:**
  - Every decoded reading is written to a local Room SQLite table (`pending_readings`) before any network I/O occurs, surviving cellular dead zones, underground garages, and process restarts.
  - Configurable upload schedule: **Continuous (`0 s`)** or **Burst Mode** (e.g., every `10 s`, `30 s`, `60 s`) draining up to `200` readings per MQTT message.
  - **At-Least-Once (`QoS 1`) Delivery Guarantee:** Rows are deleted from SQLite **only after** the MQTT broker returns a `QoS 1` `PUBACK`. Includes a configurable FIFO row cap (default `500,000` rows) to bound local storage.

- **MQTT over TCP / TLS / WebSockets + Hardware-Backed mTLS:**
  - Protocol dropdown supporting `tcp`, `ssl`, `ws`, and `wss` transports (explicitly pinned to MQTT `3.1.1`).
  - Optional MQTT username/password authentication and hardware-backed Android `KeyChain` mTLS client certificate authentication (`X509ExtendedKeyManager` compatible with Android Conscrypt TLS 1.2 / 1.3 while preserving Android's system CA trust store).
  - Built-in **Test MQTT** and **Test OBD** diagnostic dialogs with copyable TLS/mTLS handshake and adapter reports.

- **Structured Rotating Logs with Secret Redaction:**
  - Thread-safe rotating file logger (`5 MB` x 2 files: `obd_publisher.log` + `obd_publisher.log.1`), periodic 10-second health heartbeats, and a live filterable monospace viewer (`ALL`, `ERROR`, `TRIGGER`, `OBD`, `SQLITE`, `MQTT`, `MTLS`).
  - Automatically redacts configured passwords (`***`) across log messages, stack traces, and exported configuration headers.
  - One-tap **Share `.log`**, **Save to Downloads**, **Copy**, and **Clear** actions.

---

## Architecture

```text
+--------------------+      Bluetooth RFCOMM SPP       +------------------------+
|  OBD-II Adapter    | <-----------------------------> |       ObdPoller        |
| (ELM327 / STN2120) |   AT Init, 0100..01C0 Discovery | Static / Fast / Slow   |
+--------------------+   3-Tier Mode 01 + ATRV Polling | + 3-Strike PID Pruner  |
                                                       +-----------+------------+
                                                                   |
                                                     Validated real readings only
                                                     (stamped with capture ts_ms)
                                                                   |
                                                                   v
                                                       +------------------------+
                                                       |   Room SQLite Queue    |
                                                       |   (pending_readings)   |
                                                       +-----------+------------+
                                                                   |
                                                     Continuous (0s) or Burst (>0s)
                                                      chunks of up to 200 rows
                                                                   |
                                                                   v
+--------------------+    MQTT v3.1.1 (QoS 1, Retain=0) +-----------------------+
|    MQTT Broker     | <------------------------------- |     MqttManager &     |
| tcp/ssl/ws/wss     |    Delete rows ONLY on PUBACK    |    UploadScheduler    |
+--------------------+    Optional Auth + KeyChain mTLS +-----------------------+
```

---

## 3-Tier OBD-II Polling Schedule

| Tier | Default Interval | Behavior & Example Metrics |
| :--- | :--- | :--- |
| **Static** | Once on connect | Vehicle/ECU metadata polled once per drive (`obd_type`, `fuel_type`, `number_oxygen_sensors`, `map_oxygen_sensors_present`, `obd_requirements`). |
| **Fast** | `0 ms` (Max Speed) | High-rate powertrain & driving dynamics (`engine_speed`, `vehicle_speed`, `engine_load`, `engine_load_calculated`, throttle/pedal positions, `mass_airflow`, `intake_manifold_pressure`, `ignition_timing_advance_cyl1`, fuel rail pressures, `fuel_trim_short_b1`, `fuel_trim_long_b1`, wideband lambda). Configurable to `0 ms` or custom delay (e.g. `250`–`2000 ms`). |
| **Slow** | `15000 ms` | Interleaved 1 PID per fast sweep so fast polling never stalls (`engine_coolant_temperature`, `cat_temperature_b1s1`, `fuel_level`, `ecu_voltage` / `ATRV`, air/oil temperatures, `barometric_pressure`, `distance_since_ecu_reset`, `running_time`, fault counts, readiness monitors, and all other discovered Mode `01` PIDs). |

---

## Data Integrity & Strict Real-Data-Only Rules

OBD Publisher is designed to feed downstream time-series databases without polluting tables with synthetic defaults or placeholder strings:

1. **Intersect with ECU Bitmask (`0100`–`01C0`):** Only schedules Static, Fast, and Slow Tier PIDs explicitly reported as supported by the vehicle's responding ECUs (plus `ATRV` adapter supply voltage when PID `0142` is unsupported or unresponsive). Never pre-populates a PID table or emits default `0` values for unsupported PIDs.
2. **Skip Invalid, Missing, or Truncated Replies:** Readings are persisted to SQLite only when the ECU returns a valid, properly framed Mode `01` response (`41 <PID> <bytes>`) containing the full byte width required by each field. Adapter replies such as `NO DATA`, `?`, `ERROR`, `STOPPED`, `CAN ERROR`, empty frames, or truncated multi-sensor payloads are logged and skipped — never emitted as `0`, `null`, `""`, or `"N/A"`.
3. **Auto-Prune Dead PIDs (`PidPruneTracker`):** If a PID advertised by the ECU bitmask returns `NO DATA` or `?` **3 consecutive times** while the ECU bus is actively answering other PIDs, it is dropped from the active poll list for the remainder of that drive and logged (`[OBD] Pruned unresponsive PID 0xXX (<metric>)`) so bus bandwidth and Fast Tier polling rate (`Hz`) are not wasted. (Requires other ECU replies to advance between strikes so turning the engine off does not falsely prune active PIDs before the engine-off safeguard fires.)
4. **No Synthetic Repeats:** Never caches or re-emits stale telemetry values from a previous poll cycle when a read fails.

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
| **Fast Tier Interval** | `0 ms` | Max speed / no artificial sleep between fast sweeps |
| **Slow Tier Interval** | `15000 ms` | Interleaved 1 slow PID per fast sweep |
| **Engine-Off Timeout** | `30 s` | Flushes SQLite queue and stops service after 30s of ECU silence |
| **Car Mode Trigger** | `true` | Auto-start/stop on AOSP `ACTION_ENTER_CAR_MODE` / `ACTION_EXIT_CAR_MODE` |
| **Upload Interval** | `10 s` | `0 s` = Continuous real-time; `> 0 s` = Burst mode every N seconds |
| **Max SQLite Cache Rows** | `500,000` | Oldest rows evicted FIFO only if cap is exceeded |
| **MQTT Protocol** | `tcp` | Dropdown options: `tcp` (`1883`), `ssl` (`8883`), `ws` (`80`), `wss` (`443`) |
| **Broker Host** | *(empty)* | User-configured hostname or IP |
| **Topic Prefix** | *(empty)* | Optional prefix (`<prefix>/batch` when set, `batch` when empty) |
| **mTLS Client Certificate** | `false` | Optional Android `KeyChain` hardware-backed client cert for `ssl` / `wss` |
| **Verbose Logging** | `false` | Logs raw OBD hex replies and full MQTT batch payloads when enabled |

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

### Build Debug APK
```bash
./gradlew assembleDebug
```
The compiled APK is written to:
```text
app/build/outputs/apk/debug/app-debug.apk
```

---

## Project Layout

```text
app/src/
├── main/
│   ├── AndroidManifest.xml
│   ├── java/com/gcoffland/obdpublisher/
│   │   ├── ObdTelemetryApp.kt
│   │   ├── config/DaemonPrefs.kt           # Reactive SharedPreferences & URI normalization
│   │   ├── db/                             # Room SQLite store-and-forward queue (pending_readings)
│   │   ├── log/AppLogger.kt                # Thread-safe 5 MB rotating file logger + secret redaction
│   │   ├── mqtt/                           # Paho MQTT 3.1.1, KeyChain X509ExtendedKeyManager mTLS, burst scheduler
│   │   ├── obd/                            # ELM327/ISO-TP parser, SAE J1979 catalog, 3-tier poller, 3-strike PID pruner
│   │   ├── service/                        # connectedDevice Foreground Service, WakeLock, 10s heartbeat
│   │   ├── trigger/                        # Multi-device ACL & Car Mode auto-start/auto-stop evaluator
│   │   └── ui/                             # Material 3 3-tab UI (Status, Settings, Logs)
│   └── resources/obd/
│       ├── pids.csv                        # SAE J1979 Mode 01 PID bit/byte definitions & mnemonics
│       └── conversions.csv                 # Metric & US Imperial scaling factors
└── test/java/com/gcoffland/obdpublisher/
    ├── log/AppLoggerTest.kt                # Password redaction & 5 MB log file rotation tests
    ├── mqtt/BatchPayloadSerializerTest.kt  # Wire-contract JSON batching, placeholder filtering, defaults
    ├── obd/ElmProtocolParserTest.kt        # Multi-ECU bitmasks, ISO-TP multi-frame CAN, ATRV, ELM errors
    ├── obd/ObdPidCatalogTest.kt            # Metric/Imperial conversions, truncated-frame skipping, 3-strike PID pruner
    └── trigger/TriggerEvaluatorTest.kt     # Multi-device ANY-connect / ALL-disconnect trigger rules
```

---

## Acknowledgments

- SAE J1979 Mode `01` PID definitions (`pids.csv`) and unit conversion tables (`conversions.csv`) are adapted from [fr3ts0n/AndrOBD](https://github.com/fr3ts0n/AndrOBD).
- MQTT client transport provided by [Eclipse Paho Java Client (`mqttv3`)](https://github.com/eclipse-paho/paho.mqtt.java).
