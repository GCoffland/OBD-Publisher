package com.gcoffland.obdpublisher.obd

import com.gcoffland.obdpublisher.db.MetricProfileEntity
import com.gcoffland.obdpublisher.db.MetricProfileEntity.Companion.MODE_DISABLED
import com.gcoffland.obdpublisher.db.MetricProfileEntity.Companion.MODE_INTERVAL
import com.gcoffland.obdpublisher.db.MetricProfileEntity.Companion.MODE_STATIC

data class PollPassPlan(
    /** Timed (>0ms) and Static PIDs due at nowMs, ordered by earliest deadline first. */
    val dueTimedAndStaticPids: List<Int>,
    /** Continuous Max-Speed (0ms) PIDs (excluding any already in dueTimedAndStaticPids). */
    val maxSpeedPids: List<Int>,
    /** True if ATRV voltage fallback should be queried on this pass. */
    val pollAtrvNow: Boolean
) {
    val orderedPids: List<Int> = dueTimedAndStaticPids + maxSpeedPids
    val isEmpty: Boolean get() = orderedPids.isEmpty() && !pollAtrvNow
}

data class ScheduleSummaryCounts(
    val activeMetricsCount: Int,
    val maxSpeedMetricsCount: Int,
    val timedMetricsCount: Int,
    val staticMetricsCount: Int,
    val disabledMetricsCount: Int
)

/**
 * Pure Kotlin Continuous Per-Metric / Per-PID Deadline Scheduler:
 * 1. Groups enabled metrics by OBD hex PID (pidHex).
 * 2. Schedules due Timed (>0ms) & Static (1x/drive) PIDs ahead of 0ms Max-Speed PIDs
 *    on every pass so timed metrics never starve.
 * 3. Filters multi-metric hex PID replies so only enabled AND currently-due sub-metrics
 *    are emitted (e.g., a 30s sub-metric sharing a PID with a 0ms sub-metric only emits every 30s).
 * 4. Reacts immediately to live MetricProfileEntity map updates without restarting the session.
 */
class MetricDeadlineScheduler(
    supportedMode01Pids: Set<Int>,
    initialUseAtrvForVoltage: Boolean = (0x42 !in supportedMode01Pids),
    private val catalogLookup: (Int) -> List<String> = { pid ->
        val items = ObdPidCatalog.getItemsForPid(pid).map { it.mnemonic }
        if (items.isEmpty()) listOf(String.format("pid_%02x", pid)) else items
    }
) {
    private val activeMode01Pids = LinkedHashSet(supportedMode01Pids.filterNot { it % 0x20 == 0 })
    private var useAtrvFallback: Boolean = initialUseAtrvForVoltage

    private val prunedPids = HashSet<Int>()
    private val hardwareDecodedByPid = HashMap<Int, Set<String>>()
    private val lastEmittedMsByMetric = HashMap<String, Long>()
    private val staticCompletedThisDrive = HashSet<String>()

    fun isAtrvFallbackActive(): Boolean = useAtrvFallback

    fun clearSessionDeadlines() {
        lastEmittedMsByMetric.clear()
        staticCompletedThisDrive.clear()
    }

    fun markPidPruned(pid: Int) {
        prunedPids.add(pid)
        activeMode01Pids.remove(pid)
        if (pid == 0x42) {
            useAtrvFallback = true
        }
    }

    private fun candidateMetricsForPid(pid: Int): Collection<String> {
        return hardwareDecodedByPid[pid] ?: catalogLookup(pid)
    }

    private fun resolveEffectiveModeAndInterval(
        metricName: String,
        profiles: Map<String, MetricProfileEntity>,
        defaultNewIntervalMs: Long
    ): Pair<String, Long> {
        val p = profiles[metricName]
        return if (p == null) {
            val defaultInterval = if (metricName in MetricProfileEntity.DEFAULT_LOCKED_FAULT_MONITORS) {
                MetricProfileEntity.DEFAULT_FAULT_MONITOR_INTERVAL_MS
            } else {
                defaultNewIntervalMs.coerceAtLeast(0L)
            }
            MODE_INTERVAL to defaultInterval
        } else {
            p.scheduleMode to p.pollIntervalMs.coerceAtLeast(0L)
        }
    }

    fun isMetricDueAt(
        metricName: String,
        nowMs: Long,
        profiles: Map<String, MetricProfileEntity>,
        defaultNewIntervalMs: Long
    ): Boolean {
        val (mode, intervalMs) = resolveEffectiveModeAndInterval(metricName, profiles, defaultNewIntervalMs)
        return when (mode) {
            MODE_DISABLED -> false
            MODE_STATIC -> metricName !in staticCompletedThisDrive
            MODE_INTERVAL -> {
                if (intervalMs <= 0L) {
                    true
                } else {
                    val lastMs = lastEmittedMsByMetric[metricName]
                    lastMs == null || (nowMs - lastMs) >= intervalMs
                }
            }
            else -> false
        }
    }

    private fun metricNextDueMs(
        metricName: String,
        nowMs: Long,
        profiles: Map<String, MetricProfileEntity>,
        defaultNewIntervalMs: Long
    ): Long? {
        val (mode, intervalMs) = resolveEffectiveModeAndInterval(metricName, profiles, defaultNewIntervalMs)
        return when (mode) {
            MODE_DISABLED -> null
            MODE_STATIC -> if (metricName !in staticCompletedThisDrive) 0L else null
            MODE_INTERVAL -> {
                if (intervalMs <= 0L) {
                    nowMs
                } else {
                    val lastMs = lastEmittedMsByMetric[metricName]
                    if (lastMs == null) 0L else (lastMs + intervalMs)
                }
            }
            else -> null
        }
    }

    /**
     * Computes the next polling pass:
     * 1. All due Static & Timed (>0ms) PIDs ordered by earliest deadline so timed PIDs never starve.
     * 2. One sweep of all Max-Speed (0ms) PIDs not already in list #1.
     */
    fun buildNextPass(
        nowMs: Long,
        profiles: Map<String, MetricProfileEntity>,
        defaultNewIntervalMs: Long
    ): PollPassPlan {
        val dueTimedWithDeadline = ArrayList<Pair<Int, Long>>()
        val maxSpeed = ArrayList<Int>()

        for (pid in activeMode01Pids) {
            if (pid in prunedPids) continue
            val metrics = candidateMetricsForPid(pid)
            var earliestTimedDue: Long? = null
            var hasMaxSpeed = false

            for (m in metrics) {
                val (mode, intervalMs) = resolveEffectiveModeAndInterval(m, profiles, defaultNewIntervalMs)
                when (mode) {
                    MODE_DISABLED -> Unit
                    MODE_STATIC -> {
                        if (m !in staticCompletedThisDrive) {
                            earliestTimedDue = 0L
                        }
                    }
                    MODE_INTERVAL -> {
                        if (intervalMs <= 0L) {
                            hasMaxSpeed = true
                        } else {
                            val lastMs = lastEmittedMsByMetric[m]
                            val dueAt = if (lastMs == null) 0L else (lastMs + intervalMs)
                            if (nowMs >= dueAt) {
                                earliestTimedDue = minOf(earliestTimedDue ?: Long.MAX_VALUE, dueAt)
                            }
                        }
                    }
                }
            }

            if (earliestTimedDue != null) {
                dueTimedWithDeadline.add(pid to earliestTimedDue)
            } else if (hasMaxSpeed) {
                maxSpeed.add(pid)
            }
        }

        dueTimedWithDeadline.sortBy { it.second }
        val dueTimedPids = dueTimedWithDeadline.map { it.first }

        val shouldPollAtrv = useAtrvFallback && isMetricDueAt(
            metricName = "ecu_voltage",
            nowMs = nowMs,
            profiles = profiles,
            defaultNewIntervalMs = defaultNewIntervalMs
        )

        return PollPassPlan(
            dueTimedAndStaticPids = dueTimedPids,
            maxSpeedPids = maxSpeed,
            pollAtrvNow = shouldPollAtrv
        )
    }

    /**
     * Filters decoded readings from a hex PID response to ONLY sub-metrics that are enabled
     * and due at captureTs, updates their deadlines, and records hardware-present sub-metrics.
     */
    fun filterAndCommitPidReadings(
        pid: Int,
        decodedReadings: List<DecodedReading>,
        captureTs: Long,
        profiles: Map<String, MetricProfileEntity>,
        defaultNewIntervalMs: Long
    ): List<DecodedReading> {
        if (decodedReadings.isEmpty()) return emptyList()

        // Record which sub-metrics actually exist on this vehicle's hardware (e.g. Byte-A bitmask)
        val presentNames = decodedReadings.mapTo(LinkedHashSet()) { it.metric }
        val existingSet = hardwareDecodedByPid[pid]
        hardwareDecodedByPid[pid] = if (existingSet == null) presentNames else (existingSet + presentNames)

        val accepted = ArrayList<DecodedReading>(decodedReadings.size)
        for (reading in decodedReadings) {
            if (!isMetricDueAt(reading.metric, captureTs, profiles, defaultNewIntervalMs)) {
                continue
            }
            val (mode, _) = resolveEffectiveModeAndInterval(reading.metric, profiles, defaultNewIntervalMs)
            if (mode == MODE_STATIC) {
                staticCompletedThisDrive.add(reading.metric)
            }
            lastEmittedMsByMetric[reading.metric] = captureTs
            accepted.add(reading)
        }
        return accepted
    }

    fun commitAtrvReading(
        reading: DecodedReading,
        profiles: Map<String, MetricProfileEntity>,
        defaultNewIntervalMs: Long
    ): DecodedReading? {
        if (!isMetricDueAt("ecu_voltage", reading.timestampMs, profiles, defaultNewIntervalMs)) {
            return null
        }
        val (mode, _) = resolveEffectiveModeAndInterval("ecu_voltage", profiles, defaultNewIntervalMs)
        if (mode == MODE_STATIC) {
            staticCompletedThisDrive.add("ecu_voltage")
        }
        lastEmittedMsByMetric["ecu_voltage"] = reading.timestampMs
        return reading
    }

    /**
     * Returns how long the polling loop may sleep until the next timed metric is due,
     * capped at maxIdleSleepMs (default 200ms) so live UI schedule edits apply promptly.
     */
    fun computeIdleSleepMs(
        nowMs: Long,
        profiles: Map<String, MetricProfileEntity>,
        defaultNewIntervalMs: Long,
        maxIdleSleepMs: Long = 200L
    ): Long {
        var earliestDueMs = Long.MAX_VALUE

        for (pid in activeMode01Pids) {
            if (pid in prunedPids) continue
            for (m in candidateMetricsForPid(pid)) {
                val dueAt = metricNextDueMs(m, nowMs, profiles, defaultNewIntervalMs) ?: continue
                if (dueAt <= nowMs) return 0L
                if (dueAt < earliestDueMs) earliestDueMs = dueAt
            }
        }
        if (useAtrvFallback) {
            metricNextDueMs("ecu_voltage", nowMs, profiles, defaultNewIntervalMs)?.let { dueAt ->
                if (dueAt <= nowMs) return 0L
                if (dueAt < earliestDueMs) earliestDueMs = dueAt
            }
        }

        if (earliestDueMs == Long.MAX_VALUE) {
            return maxIdleSleepMs
        }
        return (earliestDueMs - nowMs).coerceIn(1L, maxIdleSleepMs)
    }

    fun summarizeSchedule(
        profiles: Map<String, MetricProfileEntity>,
        defaultNewIntervalMs: Long
    ): ScheduleSummaryCounts {
        val allSessionMetrics = LinkedHashSet<String>()
        for (pid in activeMode01Pids) {
            if (pid in prunedPids) continue
            allSessionMetrics.addAll(candidateMetricsForPid(pid))
        }
        if (useAtrvFallback) {
            allSessionMetrics.add("ecu_voltage")
        }

        var maxCnt = 0
        var timedCnt = 0
        var staticCnt = 0
        var disabledCnt = 0

        for (m in allSessionMetrics) {
            val (mode, intervalMs) = resolveEffectiveModeAndInterval(m, profiles, defaultNewIntervalMs)
            when (mode) {
                MODE_DISABLED -> disabledCnt++
                MODE_STATIC -> staticCnt++
                MODE_INTERVAL -> if (intervalMs <= 0L) maxCnt++ else timedCnt++
            }
        }
        return ScheduleSummaryCounts(
            activeMetricsCount = maxCnt + timedCnt + staticCnt,
            maxSpeedMetricsCount = maxCnt,
            timedMetricsCount = timedCnt,
            staticMetricsCount = staticCnt,
            disabledMetricsCount = disabledCnt
        )
    }
}
