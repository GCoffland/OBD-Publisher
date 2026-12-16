package games.nullpointer.obdtelemetry.obd

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothSocket
import android.content.Context
import android.content.pm.PackageManager
import androidx.core.content.ContextCompat
import android.Manifest
import games.nullpointer.obdtelemetry.config.DaemonConfig
import games.nullpointer.obdtelemetry.log.AppLogger
import games.nullpointer.obdtelemetry.log.LogCategory
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.charset.StandardCharsets
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong

data class ObdLiveStats(
    val connected: Boolean = false,
    val adapterFirmware: String = "",
    val supportedPidCount: Int = 0,
    val fastPidCount: Int = 0,
    val slowPidCount: Int = 0,
    val fastPollHz: Double = 0.0,
    val slowCyclesCompleted: Long = 0L,
    val elmErrorCount: Long = 0L,
    val latestRpm: Double? = null,
    val latestSpeed: Double? = null,
    val latestSpeedUnit: String = "mph",
    val latestCoolantTemp: Double? = null,
    val latestCoolantUnit: String = "°F",
    val latestVoltage: Double? = null
)

data class ObdTestResult(
    val success: Boolean,
    val title: String,
    val message: String
)

class ObdPoller(
    private val context: Context,
    private val configProvider: () -> DaemonConfig,
    private val onReadingsCaptured: suspend (List<DecodedReading>) -> Unit,
    private val onStatsUpdated: (ObdLiveStats) -> Unit,
    private val onEngineOffDetected: suspend (String) -> Unit
) {
    private var pollJob: Job? = null

    @Volatile
    private var activeSocket: BluetoothSocket? = null

    private val totalElmErrors = AtomicLong(0L)
    private val slowCycleCounter = AtomicLong(0L)

    fun start(scope: CoroutineScope) {
        if (pollJob?.isActive == true) return
        pollJob = scope.launch(Dispatchers.IO) {
            runPollLifecycle()
        }
    }

    fun stop() {
        pollJob?.cancel()
        pollJob = null
        closeSocketQuietly(activeSocket)
        activeSocket = null
    }

    private suspend fun runPollLifecycle() {
        val cfg = configProvider()
        val mac = cfg.obdAdapterMac.trim()
        if (mac.isEmpty()) {
            AppLogger.w(LogCategory.OBD, "OBD adapter MAC is not configured; cannot start OBD polling.")
            onEngineOffDetected("OBD adapter MAC address is not configured in Settings")
            return
        }

        if (!hasBluetoothConnectPermission(context)) {
            AppLogger.e(LogCategory.BT, "Missing BLUETOOTH_CONNECT permission; cannot open RFCOMM socket.")
            onEngineOffDetected("Missing BLUETOOTH_CONNECT permission")
            return
        }

        val socket = connectWithRetryBackoff(mac)
        if (socket == null) {
            onStatsUpdated(ObdLiveStats(connected = false))
            onEngineOffDetected("Could not connect to OBD adapter ($mac) after 3 retries over 15s")
            return
        }
        activeSocket = socket

        try {
            val input = socket.inputStream
            val output = socket.outputStream

            // 1. ELM327 / STN2120 Initialization
            val firmware = runElmInitialization(input, output)
            AppLogger.i(LogCategory.OBD, "ELM327 initialized. Adapter identity: $firmware")

            // 2. Dynamic Supported-PID Bitmask Discovery (0100..01C0)
            val discoveredPids = discoverSupportedMode01Pids(input, output)
            val staticPids = discoveredPids.filter { ObdPidCatalog.classifyPidTier(it) == PollTier.STATIC }
            val fastPids = discoveredPids.filter { ObdPidCatalog.classifyPidTier(it) == PollTier.FAST }
            val slowPids = discoveredPids.filter { ObdPidCatalog.classifyPidTier(it) == PollTier.SLOW }
            val supportsPid42 = 0x42 in discoveredPids

            AppLogger.i(
                LogCategory.OBD,
                "Supported PID discovery complete: total=${discoveredPids.size} " +
                    "(static=${staticPids.size}, fast=${fastPids.size}, slow=${slowPids.size}, pid0142=$supportsPid42) " +
                    "PIDs=${discoveredPids.joinToString(",") { String.format("0x%02X", it) }}"
            )

            if (discoveredPids.isEmpty()) {
                AppLogger.w(LogCategory.OBD, "ECU returned 0 supported PIDs (ignition/engine likely off).")
                // Wait up to engineOffTimeoutSec retrying 0100 before declaring engine off
                val deadline = System.currentTimeMillis() + (configProvider().engineOffTimeoutSec * 1000L)
                var retryDiscovered = emptySet<Int>()
                while (System.currentTimeMillis() < deadline && retryDiscovered.isEmpty()) {
                    delay(2500L)
                    retryDiscovered = discoverSupportedMode01Pids(input, output)
                }
                if (retryDiscovered.isEmpty()) {
                    onEngineOffDetected("ECU did not respond to 0100 within ${configProvider().engineOffTimeoutSec}s")
                    return
                }
            }

            var liveStats = ObdLiveStats(
                connected = true,
                adapterFirmware = firmware,
                supportedPidCount = discoveredPids.size,
                fastPidCount = fastPids.size,
                slowPidCount = slowPids.size
            )
            onStatsUpdated(liveStats)

            val pendingMicroBatch = ArrayList<DecodedReading>(64)
            var lastBatchFlushMs = System.currentTimeMillis()
            var lastValidEcuReplyMs = System.currentTimeMillis()

            suspend fun flushMicroBatch(force: Boolean) {
                val now = System.currentTimeMillis()
                if (pendingMicroBatch.isNotEmpty() && (force || pendingMicroBatch.size >= 32 || (now - lastBatchFlushMs) >= 100L)) {
                    val copy = ArrayList(pendingMicroBatch)
                    pendingMicroBatch.clear()
                    lastBatchFlushMs = now
                    onReadingsCaptured(copy)
                }
            }

            // 3. Static Tier: Poll ONCE per drive on connect
            val initialUnitSystem = if (configProvider().useImperialUnits) UnitSystem.IMPERIAL else UnitSystem.METRIC
            for (pid in staticPids) {
                val readings = pollSinglePid(input, output, pid, initialUnitSystem, configProvider().verboseLogging)
                if (readings != null) {
                    lastValidEcuReplyMs = System.currentTimeMillis()
                    pendingMicroBatch.addAll(readings)
                }
            }
            flushMicroBatch(force = true)

            // 4. Continuous 3-Tier Fast + Slow Polling Loop
            val effectiveFastPids = if (fastPids.isNotEmpty()) fastPids else listOf(0x0C, 0x0D)
            var lastSlowCycleStartMs = 0L
            var slowCursor = slowPids.size // Start due for initial slow sweep
            var atrvPendingForSlowSweep = false
            var fastQueriesInWindow = 0L
            var hzWindowStartMs = System.currentTimeMillis()

            while (kotlin.coroutines.coroutineContext.isActive) {
                val activeCfg = configProvider()
                val unitSys = if (activeCfg.useImperialUnits) UnitSystem.IMPERIAL else UnitSystem.METRIC
                val verbose = activeCfg.verboseLogging

                // Fast Tier sweep
                for (pid in effectiveFastPids) {
                    if (!kotlin.coroutines.coroutineContext.isActive) break
                    val readings = pollSinglePid(input, output, pid, unitSys, verbose)
                    fastQueriesInWindow++
                    if (readings != null) {
                        lastValidEcuReplyMs = System.currentTimeMillis()
                        pendingMicroBatch.addAll(readings)
                        liveStats = updatePreviewStats(liveStats, readings, unitSys)
                    } else {
                        checkEngineOffTimeout(lastValidEcuReplyMs, activeCfg.engineOffTimeoutSec)?.let { reason ->
                            flushMicroBatch(force = true)
                            onEngineOffDetected(reason)
                            return
                        }
                    }
                    flushMicroBatch(force = false)
                }

                // Interleave Slow Tier PIDs (1 slow PID per fast sweep so fast polling never stalls)
                val now = System.currentTimeMillis()
                if (slowCursor >= slowPids.size && !atrvPendingForSlowSweep) {
                    if (lastSlowCycleStartMs == 0L || (now - lastSlowCycleStartMs) >= activeCfg.slowPollIntervalMs) {
                        lastSlowCycleStartMs = now
                        slowCursor = 0
                        atrvPendingForSlowSweep = !supportsPid42
                    }
                }

                if (slowCursor < slowPids.size) {
                    val slowPid = slowPids[slowCursor++]
                    val readings = pollSinglePid(input, output, slowPid, unitSys, verbose)
                    if (readings != null) {
                        lastValidEcuReplyMs = System.currentTimeMillis()
                        pendingMicroBatch.addAll(readings)
                        liveStats = updatePreviewStats(liveStats, readings, unitSys)
                        if (slowPid == 0x42 && readings.none { it.metric == "ecu_voltage" }) {
                            atrvPendingForSlowSweep = true
                        }
                    } else if (slowPid == 0x42) {
                        atrvPendingForSlowSweep = true
                    }
                    if (slowCursor >= slowPids.size && !atrvPendingForSlowSweep) {
                        slowCycleCounter.incrementAndGet()
                    }
                } else if (atrvPendingForSlowSweep) {
                    atrvPendingForSlowSweep = false
                    pollAtrvFallback(input, output, verbose)?.let { reading ->
                        pendingMicroBatch.add(reading)
                        liveStats = liveStats.copy(latestVoltage = (reading.value as? DecodedValue.Numeric)?.value)
                    }
                    slowCycleCounter.incrementAndGet()
                }

                flushMicroBatch(force = false)

                // Update Hz & stats every ~1s
                val elapsedHzMs = System.currentTimeMillis() - hzWindowStartMs
                if (elapsedHzMs >= 1000L) {
                    val hz = (fastQueriesInWindow * 1000.0) / elapsedHzMs.toDouble()
                    fastQueriesInWindow = 0L
                    hzWindowStartMs = System.currentTimeMillis()
                    liveStats = liveStats.copy(
                        fastPollHz = hz,
                        slowCyclesCompleted = slowCycleCounter.get(),
                        elmErrorCount = totalElmErrors.get()
                    )
                    onStatsUpdated(liveStats)
                }

                checkEngineOffTimeout(lastValidEcuReplyMs, activeCfg.engineOffTimeoutSec)?.let { reason ->
                    flushMicroBatch(force = true)
                    onEngineOffDetected(reason)
                    return
                }

                val sleepMs = activeCfg.fastPollIntervalMs
                if (sleepMs > 0L) {
                    flushMicroBatch(force = true)
                    delay(sleepMs)
                }
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (ioe: IOException) {
            AppLogger.w(LogCategory.BT, "OBD Bluetooth SPP socket dropped: ${ioe.message}", ioe)
            onStatsUpdated(ObdLiveStats(connected = false))
            onEngineOffDetected("OBD Bluetooth socket disconnected (${ioe.message})")
        } catch (e: Exception) {
            AppLogger.e(LogCategory.OBD, "Unexpected OBD poller failure: ${e.message}", e)
            onStatsUpdated(ObdLiveStats(connected = false))
            onEngineOffDetected("OBD poller error: ${e.message}")
        } finally {
            closeSocketQuietly(socket)
            if (activeSocket === socket) activeSocket = null
        }
    }

    private fun checkEngineOffTimeout(lastValidReplyMs: Long, timeoutSec: Int): String? {
        val silenceMs = System.currentTimeMillis() - lastValidReplyMs
        if (silenceMs >= timeoutSec * 1000L) {
            return "ECU unresponsive / NO DATA for ${silenceMs / 1000}s (threshold ${timeoutSec}s) — assuming engine off"
        }
        return null
    }

    private fun updatePreviewStats(
        current: ObdLiveStats,
        readings: List<DecodedReading>,
        unitSystem: UnitSystem
    ): ObdLiveStats {
        var next = current
        for (r in readings) {
            val num = (r.value as? DecodedValue.Numeric)?.value ?: continue
            when (r.metric) {
                "engine_speed" -> next = next.copy(latestRpm = num)
                "vehicle_speed" -> next = next.copy(
                    latestSpeed = num,
                    latestSpeedUnit = if (unitSystem == UnitSystem.IMPERIAL) "mph" else "km/h"
                )
                "engine_coolant_temperature" -> next = next.copy(
                    latestCoolantTemp = num,
                    latestCoolantUnit = if (unitSystem == UnitSystem.IMPERIAL) "°F" else "°C"
                )
                "ecu_voltage" -> next = next.copy(latestVoltage = num)
            }
        }
        return next
    }

    @SuppressLint("MissingPermission")
    private suspend fun connectWithRetryBackoff(mac: String): BluetoothSocket? {
        val btMgr = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        val adapter: BluetoothAdapter? = btMgr?.adapter
        if (adapter == null || !adapter.isEnabled) {
            AppLogger.w(LogCategory.BT, "Bluetooth adapter unavailable or disabled.")
            return null
        }

        val device = try {
            adapter.getRemoteDevice(mac)
        } catch (e: IllegalArgumentException) {
            AppLogger.e(LogCategory.BT, "Invalid OBD Bluetooth MAC '$mac'", e)
            return null
        }

        val backoffDelaysMs = listOf(0L, 3_000L, 5_000L, 7_000L) // Initial + 3 retries over 15s
        for ((attemptIdx, delayMs) in backoffDelaysMs.withIndex()) {
            if (delayMs > 0L) {
                AppLogger.i(LogCategory.BT, "Waiting ${delayMs}ms before retry #${attemptIdx} for ${device.name ?: mac} to wake...")
                delay(delayMs)
            }
            if (hasBluetoothScanPermission(context)) {
                runCatching { adapter.cancelDiscovery() }
            }

            AppLogger.i(LogCategory.BT, "RFCOMM connect attempt ${attemptIdx + 1}/${backoffDelaysMs.size} to ${device.name ?: "OBD"} ($mac)")
            var socket: BluetoothSocket? = null
            try {
                socket = device.createRfcommSocketToServiceRecord(SPP_UUID)
                socket.connect()
                AppLogger.i(LogCategory.BT, "RFCOMM SPP connected to ${device.name ?: mac} on attempt ${attemptIdx + 1}")
                return socket
            } catch (primaryEx: IOException) {
                closeSocketQuietly(socket)
                AppLogger.w(LogCategory.BT, "Secure RFCOMM attempt ${attemptIdx + 1} failed (${primaryEx.message}); trying fallback insecure RFCOMM")
                var fallbackSocket: BluetoothSocket? = null
                try {
                    fallbackSocket = device.createInsecureRfcommSocketToServiceRecord(SPP_UUID)
                    fallbackSocket.connect()
                    AppLogger.i(LogCategory.BT, "Insecure RFCOMM SPP connected to ${device.name ?: mac} on attempt ${attemptIdx + 1}")
                    return fallbackSocket
                } catch (fallbackEx: IOException) {
                    closeSocketQuietly(fallbackSocket)
                    AppLogger.w(LogCategory.BT, "Attempt ${attemptIdx + 1} failed: ${fallbackEx.message}")
                }
            }
        }
        return null
    }

    private fun runElmInitialization(input: InputStream, output: OutputStream): String {
        drainPendingBytes(input)
        var firmwareBanner = "ELM327"
        val initCommands = listOf(
            "ATZ" to 2500L,
            "ATE0" to 1000L,
            "ATL0" to 1000L,
            "ATS0" to 1000L,
            "ATH0" to 1000L,
            "ATSP0" to 1500L
        )
        for ((cmd, timeoutMs) in initCommands) {
            val reply = sendElmCommand(input, output, cmd, timeoutMs)
            val cleanReply = reply.replace("\r", " | ").replace("\n", " | ").trim()
            AppLogger.i(LogCategory.OBD, "INIT TX='$cmd' -> RX='$cleanReply'")
            if (cmd == "ATZ") {
                val banner = reply.lineSequence()
                    .map { it.replace(">", "").trim() }
                    .firstOrNull { it.isNotEmpty() && !it.equals("ATZ", ignoreCase = true) }
                if (!banner.isNullOrBlank()) {
                    firmwareBanner = banner
                }
            }
        }
        return firmwareBanner
    }

    private fun discoverSupportedMode01Pids(input: InputStream, output: OutputStream): Set<Int> {
        val discovered = LinkedHashSet<Int>()
        val basePids = listOf(0x00, 0x20, 0x40, 0x60, 0x80, 0xA0, 0xC0)
        for (basePid in basePids) {
            val cmd = String.format("01%02X", basePid)
            val timeoutMs = if (basePid == 0x00) 4500L else 2000L // First OBD bus init can take 2-4s
            val raw = sendElmCommand(input, output, cmd, timeoutMs)
            val compactLog = raw.replace("\r", " | ").replace("\n", " | ").trim()
            AppLogger.i(LogCategory.OBD, "DISCOVER TX='$cmd' -> RX='$compactLog'")

            val parsed = ElmProtocolParser.parseSupportedPidsBitmask(basePid, raw)
            if (parsed == null) {
                break
            }
            discovered.addAll(parsed.supportedPids)
            if (!parsed.hasNextBlock) {
                break
            }
        }
        return discovered
    }

    private fun pollSinglePid(
        input: InputStream,
        output: OutputStream,
        pid: Int,
        unitSystem: UnitSystem,
        verbose: Boolean
    ): List<DecodedReading>? {
        val cmd = String.format("01%02X", pid and 0xFF)
        val raw = sendElmCommand(input, output, cmd, 1500L)
        val captureTs = System.currentTimeMillis()
        if (verbose) {
            val singleLine = raw.replace("\r", " ").replace("\n", " ").trim()
            AppLogger.d(LogCategory.OBD, "POLL TX='$cmd' -> RX='$singleLine'")
        }

        return when (val outcome = ElmProtocolParser.parseMode01Response(pid, raw)) {
            is ElmParseOutcome.DataFrames -> {
                val decoded = ArrayList<DecodedReading>()
                for (payload in outcome.payloads) {
                    decoded.addAll(ObdPidCatalog.decodePidPayload(pid, payload, unitSystem, captureTs))
                }
                // Deduplicate by metric name if multiple ECUs responded to the same PID
                decoded.distinctBy { it.metric }
            }
            is ElmParseOutcome.ElmError -> {
                val errs = totalElmErrors.incrementAndGet()
                if (verbose || errs % 25L == 1L) {
                    AppLogger.w(LogCategory.OBD, "ELM error on $cmd: ${outcome.errorToken} (total=$errs)")
                }
                null
            }
            is ElmParseOutcome.Empty -> {
                totalElmErrors.incrementAndGet()
                null
            }
        }
    }

    private fun pollAtrvFallback(
        input: InputStream,
        output: OutputStream,
        verbose: Boolean
    ): DecodedReading? {
        val raw = sendElmCommand(input, output, "ATRV", 1200L)
        val ts = System.currentTimeMillis()
        if (verbose) {
            AppLogger.d(LogCategory.OBD, "POLL TX='ATRV' -> RX='${raw.replace("\r", " ").trim()}'")
        }
        val volts = ElmProtocolParser.parseAtrvVoltage(raw) ?: return null
        return DecodedReading(
            timestampMs = ts,
            pid = 0x42,
            metric = "ecu_voltage",
            value = DecodedValue.Numeric(volts),
            unit = "V"
        )
    }

    companion object {
        val SPP_UUID: UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")

        fun hasBluetoothConnectPermission(context: Context): Boolean {
            return ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.BLUETOOTH_CONNECT
            ) == PackageManager.PERMISSION_GRANTED
        }

        fun hasBluetoothScanPermission(context: Context): Boolean {
            return ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.BLUETOOTH_SCAN
            ) == PackageManager.PERMISSION_GRANTED
        }

        private fun drainPendingBytes(input: InputStream) {
            try {
                while (input.available() > 0) {
                    input.read()
                }
            } catch (_: IOException) {
            }
        }

        fun sendElmCommand(
            input: InputStream,
            output: OutputStream,
            command: String,
            timeoutMs: Long
        ): String {
            drainPendingBytes(input)
            val wire = (command.trim() + "\r").toByteArray(StandardCharsets.US_ASCII)
            output.write(wire)
            output.flush()

            val sb = StringBuilder(64)
            val deadline = System.currentTimeMillis() + timeoutMs
            while (System.currentTimeMillis() < deadline) {
                if (input.available() > 0) {
                    val b = input.read()
                    if (b < 0) throw IOException("EOF on Bluetooth SPP stream")
                    val ch = b.toChar()
                    if (ch == '>') {
                        break
                    }
                    sb.append(ch)
                } else {
                    try {
                        Thread.sleep(4L)
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        throw IOException("Interrupted waiting for ELM327 prompt")
                    }
                }
            }
            return sb.toString()
        }

        private fun closeSocketQuietly(socket: BluetoothSocket?) {
            try {
                socket?.close()
            } catch (_: Exception) {
            }
        }

        /**
         * One-shot diagnostic check invoked from Status Tab ("Test OBD Connection").
         * Runs ATZ, ATRV, and 0100 and returns firmware identity, supply voltage, and PID count.
         */
        @SuppressLint("MissingPermission")
        suspend fun runObdDiagnosticTest(context: Context, mac: String): ObdTestResult =
            withContext(Dispatchers.IO) {
                val trimmedMac = mac.trim()
                if (trimmedMac.isEmpty()) {
                    return@withContext ObdTestResult(
                        success = false,
                        title = "OBD Test Failed",
                        message = "No OBD Bluetooth adapter selected. Choose your paired OBDLink MX+ in the Settings tab first."
                    )
                }
                if (!hasBluetoothConnectPermission(context)) {
                    return@withContext ObdTestResult(
                        success = false,
                        title = "OBD Test Failed",
                        message = "BLUETOOTH_CONNECT permission is not granted."
                    )
                }

                val btMgr = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
                val adapter = btMgr?.adapter
                    ?: return@withContext ObdTestResult(false, "OBD Test Failed", "Bluetooth hardware unavailable.")
                if (!adapter.isEnabled) {
                    return@withContext ObdTestResult(false, "OBD Test Failed", "Bluetooth is currently turned off.")
                }

                var socket: BluetoothSocket? = null
                try {
                    if (hasBluetoothScanPermission(context)) {
                        runCatching { adapter.cancelDiscovery() }
                    }
                    val device = adapter.getRemoteDevice(trimmedMac)
                    AppLogger.i(LogCategory.OBD, "Running Test OBD Connection against ${device.name ?: trimmedMac}")
                    socket = try {
                        device.createRfcommSocketToServiceRecord(SPP_UUID).also { it.connect() }
                    } catch (e: IOException) {
                        closeSocketQuietly(socket)
                        device.createInsecureRfcommSocketToServiceRecord(SPP_UUID).also { it.connect() }
                    }

                    val input = socket.inputStream
                    val output = socket.outputStream

                    val atzReply = sendElmCommand(input, output, "ATZ", 2500L)
                    sendElmCommand(input, output, "ATE0", 1000L)
                    sendElmCommand(input, output, "ATL0", 1000L)
                    sendElmCommand(input, output, "ATS0", 1000L)
                    sendElmCommand(input, output, "ATH0", 1000L)
                    sendElmCommand(input, output, "ATSP0", 1500L)
                    val atrvReply = sendElmCommand(input, output, "ATRV", 1500L)
                    val pid0100Reply = sendElmCommand(input, output, "0100", 4500L)

                    val firmware = atzReply.lineSequence()
                        .map { it.replace(">", "").trim() }
                        .firstOrNull { it.isNotEmpty() && !it.equals("ATZ", ignoreCase = true) }
                        ?: atzReply.trim().ifEmpty { "Unknown ELM327" }

                    val voltage = ElmProtocolParser.parseAtrvVoltage(atrvReply)
                    val block00 = ElmProtocolParser.parseSupportedPidsBitmask(0x00, pid0100Reply)

                    val report = buildString {
                        appendLine("SUCCESS! Connected to ${device.name ?: "OBD Adapter"} ($trimmedMac)")
                        appendLine("Firmware (ATZ): $firmware")
                        appendLine("Adapter Voltage (ATRV): ${voltage?.let { String.format("%.2f V", it) } ?: atrvReply.trim()}")
                        if (block00 != null) {
                            appendLine("0100 Supported PIDs (01..20): ${block00.supportedPids.size} PIDs (hasNextBlock=${block00.hasNextBlock})")
                            append("Bitmask: 0x${java.lang.Long.toHexString(block00.combinedBitmask).uppercase()}")
                        } else {
                            append("0100 Response: ${pid0100Reply.replace("\r", " ").trim()} (Ignition may be OFF)")
                        }
                    }
                    AppLogger.i(LogCategory.OBD, "Test OBD Connection succeeded: ${report.replace("\n", " | ")}")
                    ObdTestResult(true, "OBD Connection Test", report)
                } catch (t: Throwable) {
                    AppLogger.e(LogCategory.OBD, "Test OBD Connection failed", t)
                    ObdTestResult(
                        success = false,
                        title = "OBD Test Failed",
                        message = buildString {
                            appendLine("Adapter MAC: $trimmedMac")
                            append(t.toString())
                            t.cause?.let { c ->
                                append("\n\nCaused by:\n").append(c.toString())
                            }
                        }
                    )
                } finally {
                    closeSocketQuietly(socket)
                }
            }
    }
}
