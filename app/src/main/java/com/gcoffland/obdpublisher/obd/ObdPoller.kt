package com.gcoffland.obdpublisher.obd

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothSocket
import android.content.Context
import android.content.pm.PackageManager
import androidx.core.content.ContextCompat
import com.gcoffland.obdpublisher.config.DaemonConfig
import com.gcoffland.obdpublisher.db.MetricProfileRepository
import com.gcoffland.obdpublisher.log.AppLogger
import com.gcoffland.obdpublisher.log.LogCategory
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.charset.StandardCharsets
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

data class ObdLiveStats(
    val connected: Boolean = false,
    val adapterFirmware: String = "",
    val supportedPidCount: Int = 0,
    val maxSpeedMetricsCount: Int = 0,
    val timedMetricsCount: Int = 0,
    val staticMetricsCount: Int = 0,
    val disabledMetricsCount: Int = 0,
    val pollRateHz: Double = 0.0,
    val totalPollsCompleted: Long = 0L,
    val elmErrorCount: Long = 0L,
    val rbeRawPolledCount: Long = 0L,
    val rbeQueuedCount: Long = 0L,
    val rbeSuppressedCount: Long = 0L,
    val latestRpm: Double? = null,
    val latestSpeed: Double? = null,
    val latestSpeedUnit: String = "mph",
    val latestCoolantTemp: Double? = null,
    val latestCoolantUnit: String = "°F",
    val latestVoltage: Double? = null
) {
    val rbeSavedPercent: Double
        get() = if (rbeRawPolledCount <= 0L) 0.0 else (rbeSuppressedCount * 100.0) / rbeRawPolledCount.toDouble()
}

data class ObdTestResult(
    val success: Boolean,
    val title: String,
    val message: String
)

/**
 * Tracks consecutive dead-PID replies ("NO DATA", "?") per PID during a single drive session:
 * - Resets a PID's strike count to 0 whenever a valid reading is decoded for that PID.
 * - Requires proof that the ECU bus is still answering other PIDs (busSuccessEpoch advancing)
 *   before incrementing strikes 2 and 3, so turning the engine off does not falsely prune
 *   working PIDs before engineOffTimeoutSec triggers.
 */
class PidPruneTracker(private val maxConsecutiveStrikes: Int = 3) {
    private data class StrikeState(
        val strikes: Int,
        val lastStrikeBusEpoch: Long
    )

    private var busSuccessEpoch: Long = 1L // Starts at 1 after 0100 discovery succeeded
    private val strikesByPid = HashMap<Int, StrikeState>()
    private val prunedPids = LinkedHashSet<Int>()

    fun isPruned(pid: Int): Boolean = pid in prunedPids

    fun prunedSet(): Set<Int> = prunedPids.toSet()

    fun recordValidReply(pid: Int) {
        busSuccessEpoch++
        strikesByPid.remove(pid)
    }

    /**
     * Records a NO DATA or ? response for pid.
     * Returns true if this strike just pruned the PID for the remainder of the drive.
     */
    fun recordDeadReply(pid: Int, errorToken: String): Boolean {
        if (pid in prunedPids) return false
        val normalized = errorToken.uppercase()
        val isDeadPidToken = normalized.contains("NO DATA") ||
            normalized.contains("NODATA") ||
            normalized == "?"
        if (!isDeadPidToken) return false

        val prev = strikesByPid[pid]
        val nextStrikes = if (prev == null) {
            1
        } else if (busSuccessEpoch > prev.lastStrikeBusEpoch) {
            prev.strikes + 1
        } else {
            // Entire ECU bus has not answered any PID since our previous strike (e.g. engine off)
            prev.strikes
        }

        if (nextStrikes >= maxConsecutiveStrikes) {
            strikesByPid.remove(pid)
            prunedPids.add(pid)
            return true
        }

        strikesByPid[pid] = StrikeState(strikes = nextStrikes, lastStrikeBusEpoch = busSuccessEpoch)
        return false
    }
}

private sealed class SinglePidPollResult {
    data class ValidReadings(val readings: List<DecodedReading>) : SinglePidPollResult()
    data class SkippedInvalid(val reasonToken: String, val prunedNow: Boolean) : SinglePidPollResult()
}

class ObdPoller(
    private val context: Context,
    private val configProvider: () -> DaemonConfig,
    private val onReadingsCaptured: suspend (List<DecodedReading>) -> Unit,
    private val onStatsUpdated: (ObdLiveStats) -> Unit,
    private val onEngineOffDetected: suspend (String) -> Unit
) {
    private val metricProfileRepo = MetricProfileRepository.getInstance(context)
    private var pollJob: Job? = null

    @Volatile
    private var activeSocket: BluetoothSocket? = null

    private val totalElmErrors = AtomicLong(0L)
    private val totalPollsCounter = AtomicLong(0L)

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

    /**
     * Closes the Bluetooth socket to unblock any in-flight ELM read, cancels the polling loop,
     * and awaits completion of the finally block (guaranteeing end-of-ride RBE plateau corners
     * and ProvenBoundsTracker ride stats are written to SQLite before MQTT final flush runs).
     */
    suspend fun stopAndAwaitFinalFlush() {
        val job = pollJob
        pollJob = null
        closeSocketQuietly(activeSocket)
        activeSocket = null
        if (job != null && kotlin.coroutines.coroutineContext[Job] !== job) {
            runCatching { job.cancelAndJoin() }
        }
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

        metricProfileRepo.ensureLoaded()

        val socket = connectWithRetryBackoff(mac)
        if (socket == null) {
            onStatsUpdated(ObdLiveStats(connected = false))
            onEngineOffDetected("Could not connect to OBD adapter ($mac) after 3 retries over 15s")
            return
        }
        activeSocket = socket

        var boundsTracker = ProvenBoundsTracker()
        var lastSeenResetEpoch = metricProfileRepo.resetEpochFlow.value
        val deduplicator = PlateauDeduplicator()
        val pendingMicroBatch = ArrayList<DecodedReading>(64)
        var lastBatchFlushMs = System.currentTimeMillis()
        val rideEndFlushed = AtomicBoolean(false)

        suspend fun flushMicroBatch(force: Boolean) {
            val now = System.currentTimeMillis()
            if (pendingMicroBatch.isNotEmpty() && (force || pendingMicroBatch.size >= 32 || (now - lastBatchFlushMs) >= 100L)) {
                val copy = ArrayList(pendingMicroBatch)
                pendingMicroBatch.clear()
                lastBatchFlushMs = now
                onReadingsCaptured(copy)
            }
        }

        suspend fun finalizeRideAndFlushRbeCornersOnce() {
            if (!rideEndFlushed.compareAndSet(false, true)) return
            runCatching { flushMicroBatch(force = true) }
            val endCorners = deduplicator.flushAllHeldCorners()
            if (endCorners.isNotEmpty()) {
                runCatching { onReadingsCaptured(endCorners) }
            }
            val finalRbe = deduplicator.snapshotStats()
            AppLogger.i(
                LogCategory.RBE,
                "Flushed ${endCorners.size} end-of-ride plateau corners (${finalRbe.formatStatusSummary()})"
            )
            runCatching { metricProfileRepo.finalizeRideAndFlush(boundsTracker) }
        }

        try {
            val input = socket.inputStream
            val output = socket.outputStream

            // 1. ELM327 / STN2120 Initialization
            val firmware = runElmInitialization(input, output)
            AppLogger.i(LogCategory.OBD, "ELM327 initialized. Adapter identity: $firmware")

            // 2. Dynamic Supported-PID Bitmask Discovery (0100..01C0)
            var discoveredPids = discoverSupportedMode01Pids(input, output)
            if (discoveredPids.isEmpty()) {
                AppLogger.w(LogCategory.OBD, "ECU returned 0 supported PIDs (ignition/engine likely off).")
                val deadline = System.currentTimeMillis() + (configProvider().engineOffTimeoutSec * 1000L)
                while (System.currentTimeMillis() < deadline && discoveredPids.isEmpty()) {
                    delay(2500L)
                    discoveredPids = discoverSupportedMode01Pids(input, output)
                }
                if (discoveredPids.isEmpty()) {
                    onEngineOffDetected("ECU did not respond to 0100 within ${configProvider().engineOffTimeoutSec}s")
                    return
                }
            }

            // Strict intersection with ECU bitmask: never add unsupported fallback PIDs
            val dataPids = discoveredPids.filterNot { it % 0x20 == 0 }.toSet()
            val initialAtrvFallback = 0x42 !in dataPids
            val scheduler = MetricDeadlineScheduler(
                supportedMode01Pids = dataPids,
                initialUseAtrvForVoltage = initialAtrvFallback
            )
            val pruneTracker = PidPruneTracker(maxConsecutiveStrikes = 3)

            AppLogger.i(
                LogCategory.OBD,
                "Supported PID discovery complete: total=${dataPids.size} " +
                    "(atrvFallback=$initialAtrvFallback) " +
                    "PIDs=${dataPids.joinToString(",") { String.format("0x%02X", it) }}"
            )

            val initialSummary = scheduler.summarizeSchedule(
                metricProfileRepo.scheduleSnapshotFlow.value,
                configProvider().defaultNewMetricIntervalMs
            )
            var liveStats = ObdLiveStats(
                connected = true,
                adapterFirmware = firmware,
                supportedPidCount = dataPids.size,
                maxSpeedMetricsCount = initialSummary.maxSpeedMetricsCount,
                timedMetricsCount = initialSummary.timedMetricsCount,
                staticMetricsCount = initialSummary.staticMetricsCount,
                disabledMetricsCount = initialSummary.disabledMetricsCount
            )
            onStatsUpdated(liveStats)

            var firstUnrecoveredFailureMs: Long? = null
            var lastFailureCanaryMs = 0L
            var queriesInHzWindow = 0L
            var hzWindowStartMs = System.currentTimeMillis()

            // 3. Continuous Per-PID / Per-Metric Deadline Loop
            while (kotlin.coroutines.coroutineContext.isActive) {
                val currentResetEpoch = metricProfileRepo.resetEpochFlow.value
                if (currentResetEpoch != lastSeenResetEpoch) {
                    lastSeenResetEpoch = currentResetEpoch
                    boundsTracker = ProvenBoundsTracker()
                    scheduler.clearSessionDeadlines()
                }
                val activeCfg = configProvider()
                val unitSys = if (activeCfg.useImperialUnits) UnitSystem.IMPERIAL else UnitSystem.METRIC
                val verbose = activeCfg.verboseLogging
                val defaultNewMs = activeCfg.defaultNewMetricIntervalMs
                val liveProfiles = metricProfileRepo.scheduleSnapshotFlow.value

                val nowMs = System.currentTimeMillis()
                val passPlan = scheduler.buildNextPass(nowMs, liveProfiles, defaultNewMs)

                if (passPlan.isEmpty) {
                    flushMicroBatch(force = true)

                    // If we are in an active ECU failure streak and no PID is due soon, probe 0100 every 3s
                    val failStart = firstUnrecoveredFailureMs
                    if (failStart != null) {
                        val checkNow = System.currentTimeMillis()
                        if ((checkNow - lastFailureCanaryMs) >= 3_000L) {
                            lastFailureCanaryMs = checkNow
                            val canaryRaw = sendElmCommand(input, output, "0100", 2_000L)
                            if (ElmProtocolParser.parseSupportedPidsBitmask(0x00, canaryRaw) != null) {
                                firstUnrecoveredFailureMs = null
                            }
                        }
                        checkEngineOffTimeout(firstUnrecoveredFailureMs, activeCfg.engineOffTimeoutSec)?.let { reason ->
                            onEngineOffDetected(reason)
                            return
                        }
                    }

                    val sleepMs = scheduler.computeIdleSleepMs(
                        nowMs = System.currentTimeMillis(),
                        profiles = metricProfileRepo.scheduleSnapshotFlow.value,
                        defaultNewIntervalMs = defaultNewMs,
                        maxIdleSleepMs = 200L
                    )
                    if (sleepMs > 0L) {
                        delay(sleepMs)
                    }
                    continue
                }

                // Poll all due Timed/Static PIDs first, followed by one sweep of Max-Speed (0ms) PIDs
                for (pid in passPlan.orderedPids) {
                    if (!kotlin.coroutines.coroutineContext.isActive) break
                    val latestProfiles = metricProfileRepo.scheduleSnapshotFlow.value
                    val res = pollSinglePid(input, output, pid, unitSys, verbose, pruneTracker)
                    queriesInHzWindow++
                    totalPollsCounter.incrementAndGet()

                    when (res) {
                        is SinglePidPollResult.ValidReadings -> {
                            firstUnrecoveredFailureMs = null
                            val captureTs = res.readings.first().timestampMs
                            liveStats = updatePreviewStats(liveStats, res.readings, unitSys)

                            val dueAccepted = scheduler.filterAndCommitPidReadings(
                                pid = pid,
                                decodedReadings = res.readings,
                                captureTs = captureTs,
                                profiles = latestProfiles,
                                defaultNewIntervalMs = defaultNewMs
                            )
                            if (dueAccepted.isNotEmpty()) {
                                // 1. Always feed 100% of raw polled samples into ProvenBoundsTracker first
                                metricProfileRepo.recordRawPolledReadings(
                                    tracker = boundsTracker,
                                    readings = dueAccepted,
                                    defaultNewIntervalMs = defaultNewMs
                                )
                                // 2. Apply Plateau-Corner RBE deduplication before SQLite queueing
                                val rbeAccepted = deduplicator.processReadings(
                                    readings = dueAccepted,
                                    rbeEnabled = activeCfg.rbeEnabled,
                                    maxSilenceHeartbeatMs = activeCfg.rbeMaxSilenceMs
                                )
                                if (rbeAccepted.isNotEmpty()) {
                                    pendingMicroBatch.addAll(rbeAccepted)
                                }
                            }
                        }
                        is SinglePidPollResult.SkippedInvalid -> {
                            if (res.prunedNow) {
                                scheduler.markPidPruned(pid)
                            }
                            if (firstUnrecoveredFailureMs == null) {
                                firstUnrecoveredFailureMs = System.currentTimeMillis()
                            }
                            checkEngineOffTimeout(firstUnrecoveredFailureMs, activeCfg.engineOffTimeoutSec)?.let { reason ->
                                finalizeRideAndFlushRbeCornersOnce()
                                onEngineOffDetected(reason)
                                return
                            }
                        }
                    }
                    flushMicroBatch(force = false)
                }

                // Poll ATRV fallback when due
                if (passPlan.pollAtrvNow && kotlin.coroutines.coroutineContext.isActive) {
                    val reading = pollAtrvFallback(input, output, verbose)
                    queriesInHzWindow++
                    totalPollsCounter.incrementAndGet()
                    if (reading != null) {
                        val committed = scheduler.commitAtrvReading(
                            reading = reading,
                            profiles = metricProfileRepo.scheduleSnapshotFlow.value,
                            defaultNewIntervalMs = defaultNewMs
                        )
                        liveStats = liveStats.copy(latestVoltage = (reading.value as? DecodedValue.Numeric)?.value)
                        if (committed != null) {
                            val singleList = listOf(committed)
                            metricProfileRepo.recordRawPolledReadings(
                                tracker = boundsTracker,
                                readings = singleList,
                                defaultNewIntervalMs = defaultNewMs
                            )
                            val rbeAccepted = deduplicator.processReadings(
                                readings = singleList,
                                rbeEnabled = activeCfg.rbeEnabled,
                                maxSilenceHeartbeatMs = activeCfg.rbeMaxSilenceMs
                            )
                            if (rbeAccepted.isNotEmpty()) {
                                pendingMicroBatch.addAll(rbeAccepted)
                            }
                        }
                    }
                    flushMicroBatch(force = false)
                }

                // Refresh live Hz, schedule counts & RBE efficiency every ~1s
                val elapsedHzMs = System.currentTimeMillis() - hzWindowStartMs
                if (elapsedHzMs >= 1_000L) {
                    val hz = (queriesInHzWindow * 1_000.0) / elapsedHzMs.toDouble()
                    queriesInHzWindow = 0L
                    hzWindowStartMs = System.currentTimeMillis()
                    val summary = scheduler.summarizeSchedule(
                        metricProfileRepo.scheduleSnapshotFlow.value,
                        defaultNewMs
                    )
                    val activePidsCount = (dataPids - pruneTracker.prunedSet()).size
                    val rbeSnap = deduplicator.snapshotStats()
                    liveStats = liveStats.copy(
                        supportedPidCount = activePidsCount,
                        maxSpeedMetricsCount = summary.maxSpeedMetricsCount,
                        timedMetricsCount = summary.timedMetricsCount,
                        staticMetricsCount = summary.staticMetricsCount,
                        disabledMetricsCount = summary.disabledMetricsCount,
                        pollRateHz = hz,
                        totalPollsCompleted = totalPollsCounter.get(),
                        elmErrorCount = totalElmErrors.get(),
                        rbeRawPolledCount = rbeSnap.rawPolledCount,
                        rbeQueuedCount = rbeSnap.queuedCount,
                        rbeSuppressedCount = rbeSnap.suppressedCount
                    )
                    onStatsUpdated(liveStats)
                }
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (ioe: IOException) {
            AppLogger.w(LogCategory.BT, "OBD Bluetooth SPP socket dropped: ${ioe.message}", ioe)
            withContext(NonCancellable) { finalizeRideAndFlushRbeCornersOnce() }
            val rbeSnap = deduplicator.snapshotStats()
            onStatsUpdated(
                ObdLiveStats(
                    connected = false,
                    rbeRawPolledCount = rbeSnap.rawPolledCount,
                    rbeQueuedCount = rbeSnap.queuedCount,
                    rbeSuppressedCount = rbeSnap.suppressedCount
                )
            )
            onEngineOffDetected("OBD Bluetooth socket disconnected (${ioe.message})")
        } catch (e: Exception) {
            AppLogger.e(LogCategory.OBD, "Unexpected OBD poller failure: ${e.message}", e)
            withContext(NonCancellable) { finalizeRideAndFlushRbeCornersOnce() }
            onStatsUpdated(ObdLiveStats(connected = false))
            onEngineOffDetected("OBD poller error: ${e.message}")
        } finally {
            withContext(NonCancellable) {
                finalizeRideAndFlushRbeCornersOnce()
            }
            closeSocketQuietly(socket)
            if (activeSocket === socket) activeSocket = null
        }
    }

    private fun checkEngineOffTimeout(firstFailureMs: Long?, timeoutSec: Int): String? {
        val start = firstFailureMs ?: return null
        val silenceMs = System.currentTimeMillis() - start
        if (silenceMs >= timeoutSec * 1_000L) {
            return "ECU unresponsive / NO DATA for ${silenceMs / 1_000}s (threshold ${timeoutSec}s) — assuming engine off"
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
        verbose: Boolean,
        pruneTracker: PidPruneTracker
    ): SinglePidPollResult {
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
                val distinct = decoded.distinctBy { it.metric }
                if (distinct.isEmpty()) {
                    val errs = totalElmErrors.incrementAndGet()
                    AppLogger.w(
                        LogCategory.OBD,
                        "Skipped truncated/undecodable Mode 01 reply on $cmd (raw='${raw.replace("\r", " ").trim()}', totalErrors=$errs)"
                    )
                    SinglePidPollResult.SkippedInvalid("TRUNCATED", prunedNow = false)
                } else {
                    pruneTracker.recordValidReply(pid)
                    SinglePidPollResult.ValidReadings(distinct)
                }
            }
            is ElmParseOutcome.ElmError -> {
                val errs = totalElmErrors.incrementAndGet()
                val prunedNow = pruneTracker.recordDeadReply(pid, outcome.errorToken)
                if (prunedNow) {
                    val pidHex = String.format("0x%02X", pid and 0xFF)
                    val metricDesc = ObdPidCatalog.describePidMetrics(pid)
                    AppLogger.w(
                        LogCategory.OBD,
                        "Pruned unresponsive PID $pidHex ($metricDesc)"
                    )
                } else if (verbose || errs % 25L == 1L) {
                    AppLogger.w(LogCategory.OBD, "Skipped invalid reply on $cmd: ${outcome.errorToken} (total=$errs)")
                }
                SinglePidPollResult.SkippedInvalid(outcome.errorToken, prunedNow = prunedNow)
            }
            is ElmParseOutcome.Empty -> {
                val errs = totalElmErrors.incrementAndGet()
                if (verbose || errs % 25L == 1L) {
                    AppLogger.w(LogCategory.OBD, "Skipped empty reply on $cmd (total=$errs)")
                }
                SinglePidPollResult.SkippedInvalid("EMPTY", prunedNow = false)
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
        val volts = ElmProtocolParser.parseAtrvVoltage(raw)
        if (volts == null || !volts.isFinite()) {
            AppLogger.w(LogCategory.OBD, "Skipped invalid ATRV reply: '${raw.replace("\r", " ").trim()}'")
            return null
        }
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
         * One-shot diagnostic check invoked from Status Tab ("Test OBD").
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
                        message = "No OBD Bluetooth adapter selected. Choose your paired OBD-II adapter in the Settings tab first."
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
