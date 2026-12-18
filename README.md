# OBD Publisher

**OBD Publisher** is a standalone, headless Android OBD-II to MQTT telemetry application written in Kotlin (`minSdk = 31`, `targetSdk = 36`) with **zero Google Play Services dependencies** (fully compatible with GrapheneOS and stock Android 12+).

It connects directly to a Classic Bluetooth SPP ELM327 / STN2120 adapter (such as an `OBDLink MX+`), polls instantaneous SAE J1979 Mode `01` ECU metrics using a **Continuous Per-Metric Deadline Scheduler** with a **Human-in-the-Loop Iterative Step-Down Optimizer**, persists every reading into a local SQLite (Room) store-and-forward queue, and publishes batched JSON payloads over MQTT (`tcp`, `ssl`, `ws`, or `wss`) with optional hardware-backed Android `KeyChain` mTLS client certificates.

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

- **Human-in-the-Loop Iterative Step-Down Optimizer (Zero Silent Downgrades):**
  - Newly discovered metrics start fast (`0 ms` Max Speed by default) and continuously measure the **shortest intra-drive elapsed interval ever observed between two distinct changes (`minChangeIntervalMs`)** beyond a 0.2% / `0.01` sensor-jitter deadband.
  - Marks genuinely dynamic metrics (`minChangeIntervalMs < 2 s` or Nyquist target `<= current rate`) as **Proven Fast** and never suggests slowing them down.
  - After observing a metric for `>= 15 min` across `>= 2 trips` at its current rate, recommends safe Nyquist step-downs (`<= minChangeIntervalMs / 2`) or iterative quiet-metric step-downs (`Max → 2s → 5s → 15s → 60s → STATIC`, with diagnostic fault/MIL/voltage/coolant/fuel metrics capped at `30s`) for one-tap review in the **Data** tab.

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
  - Thread-safe rotating file logger (`5 MB` x 2 files: `obd_publisher.log` + `obd_publisher.log.1`), periodic 10-second health heartbeats, and a live filterable monospace viewer (`ALL`, `ERROR`, `TRIGGER`, `OBD`, `OPTIMIZER`, `SQLITE`, `MQTT`, `MTLS`).
  - Automatically redacts configured passwords (`***`) across log messages, stack traces, and exported configuration headers.
  - One-tap **Share `.log`**, **Save to Downloads**, **Copy**, and **Clear** actions.

---

## Architecture

```text
+--------------------+      Bluetooth RFCOMM SPP       +---------------------------+
|  OBD-II Adapter    | <-----------------------------> |  ObdPoller + Deadline     |
| (ELM327 / STN2120) |   AT Init, 0100..01C0 Discovery |  Scheduler + MetricOptim. |
+--------------------+   Per-Metric Mode 01 + ATRV     |  + 3-Strike PID Pruner    |
                                                       +-------------+-------------+
                                                                     |
                                                       Validated real readings only
                                                       (stamped with capture ts_ms)
                                                                     |
                                                                     v
                                                       +---------------------------+
                                                       |     Room SQLite (v2)      |
                                                       | pending_readings &        |
                                                       | metric_profiles           |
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
| **New PID Default Interval** | `0 ms` | Max speed probing for newly discovered metrics (per-metric overrides live in **Data** tab) |
| **Min Observation Before Suggestion** | `15 min` | Minimum active observation time (across `>= 2` trips) at current rate before suggesting a step-down |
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
│   │   ├── db/                             # Room v2 (pending_readings queue + metric_profiles + MIGRATION_1_2)
│   │   ├── log/AppLogger.kt                # Thread-safe 5 MB rotating file logger + secret redaction
│   │   ├── mqtt/                           # Paho MQTT 3.1.1, KeyChain X509ExtendedKeyManager mTLS, burst scheduler
│   │   ├── obd/                            # ELM327/ISO-TP parser, Byte-A catalog, deadline scheduler, MetricOptimizer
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
    ├── obd/MetricOptimizerTest.kt          # Proven Fast, Nyquist step-down, quiet ladder, 30s floor, Lock immunity
    ├── obd/ObdPidCatalogTest.kt            # Metric/Imperial conversions, Byte-A bitmask, 3-strike PID pruner
    └── trigger/TriggerEvaluatorTest.kt     # Multi-device ANY-connect / ALL-disconnect trigger rules
```

---

## Acknowledgments

- SAE J1979 Mode `01` PID definitions (`pids.csv`) and unit conversion tables (`conversions.csv`) are adapted from [fr3ts0n/AndrOBD](https://github.com/fr3ts0n/AndrOBD).
- MQTT client transport provided by [Eclipse Paho Java Client (`mqttv3`)](https://github.com/eclipse-paho/paho.mqtt.java).
