package com.gcoffland.obdpublisher.obd

import com.gcoffland.obdpublisher.db.MetricProfileEntity
import com.gcoffland.obdpublisher.db.MetricProfileEntity.Companion.MODE_DISABLED
import com.gcoffland.obdpublisher.db.MetricProfileEntity.Companion.MODE_INTERVAL
import com.gcoffland.obdpublisher.db.MetricProfileEntity.Companion.MODE_STATIC
import java.util.Locale
import kotlin.math.abs

data class OptimizationSuggestion(
    val targetMode: String,
    val targetIntervalMs: Long,
    val buttonLabel: String,
    val reason: String,
    val isWakeupFromStatic: Boolean = false
)

data class MetricObservationResult(
    val updatedProfile: MetricProfileEntity,
    val didChange: Boolean,
    val staticMetricChangedAlert: Boolean
)

/**
 * Per-drive session state tracking poll-to-poll elapsed time, distinct session trip counts,
 * and ensuring minChangeIntervalMs only measures intra-drive deltaMs (never parked gaps).
 */
class MetricObservationSession {
    private val seenMetricsInDrive = HashSet<String>()
    private val lastPollMsByMetric = HashMap<String, Long>()
    private val changedInDrive = HashSet<String>()

    fun observe(
        existing: MetricProfileEntity?,
        metricName: String,
        pidHex: Int,
        value: DecodedValue,
        nowMs: Long,
        defaultNewIntervalMs: Long = 0L
    ): MetricObservationResult {
        val isFirstPollThisDrive = seenMetricsInDrive.add(metricName)
        val prevPollMs = lastPollMsByMetric.put(metricName, nowMs)
        val elapsedTickMs = if (prevPollMs != null && nowMs > prevPollMs) {
            (nowMs - prevPollMs).coerceAtMost(MetricOptimizer.MAX_POLL_OBSERVATION_TICK_MS)
        } else {
            0L
        }

        if (existing == null) {
            val (num, str) = when (value) {
                is DecodedValue.Numeric -> value.value to null
                is DecodedValue.Text -> null to value.value
            }
            val seeded = MetricProfileEntity(
                metricName = metricName,
                pidHex = pidHex,
                scheduleMode = MODE_INTERVAL,
                pollIntervalMs = defaultNewIntervalMs.coerceAtLeast(0L),
                isLocked = false,
                minChangeIntervalMs = null,
                totalChangesEver = 0L,
                observedAtCurrentIntervalMs = 0L,
                tripsAtCurrentInterval = 1,
                lastChangeTimestampMs = null,
                lastValueNum = num,
                lastValueStr = str,
                lastSeenMs = nowMs
            )
            return MetricObservationResult(
                updatedProfile = seeded,
                didChange = false,
                staticMetricChangedAlert = false
            )
        }

        val nextTrips = if (isFirstPollThisDrive) {
            existing.tripsAtCurrentInterval + 1
        } else {
            existing.tripsAtCurrentInterval
        }
        val nextObservedMs = existing.observedAtCurrentIntervalMs + elapsedTickMs

        val (didChange, newNum, newStr) = when (value) {
            is DecodedValue.Numeric -> {
                val prev = existing.lastValueNum
                val changed = if (prev == null) {
                    existing.lastValueStr != null // First numeric after non-numeric
                } else {
                    MetricOptimizer.isDistinctNumericChange(prev, value.value)
                }
                val anchorNum = if (prev == null || changed) value.value else prev
                Triple(changed, anchorNum, null)
            }
            is DecodedValue.Text -> {
                val prev = existing.lastValueStr
                val changed = if (prev == null) {
                    existing.lastValueNum != null
                } else {
                    value.value != prev
                }
                val anchorStr = if (prev == null || changed) value.value else prev
                Triple(changed, null, anchorStr)
            }
        }

        var nextTotalChanges = existing.totalChangesEver
        var nextMinChangeInterval = existing.minChangeIntervalMs
        var nextLastChangeTs = existing.lastChangeTimestampMs

        if (didChange) {
            nextTotalChanges += 1L
            val hadEarlierChangeThisDrive = !changedInDrive.add(metricName)
            val prevChangeTs = existing.lastChangeTimestampMs
            if (hadEarlierChangeThisDrive && prevChangeTs != null) {
                val deltaMs = nowMs - prevChangeTs
                if (deltaMs in 1L until MetricOptimizer.MAX_SAME_DRIVE_CHANGE_GAP_MS) {
                    val prevMin = nextMinChangeInterval
                    nextMinChangeInterval = if (prevMin == null) deltaMs else minOf(prevMin, deltaMs)
                }
            }
            nextLastChangeTs = nowMs
        }

        val staticWakeAlert = didChange && existing.scheduleMode == MODE_STATIC

        val updated = existing.copy(
            pidHex = pidHex,
            minChangeIntervalMs = nextMinChangeInterval,
            totalChangesEver = nextTotalChanges,
            observedAtCurrentIntervalMs = nextObservedMs,
            tripsAtCurrentInterval = nextTrips,
            lastChangeTimestampMs = nextLastChangeTs,
            lastValueNum = newNum,
            lastValueStr = newStr,
            lastSeenMs = nowMs
        )
        return MetricObservationResult(
            updatedProfile = updated,
            didChange = didChange,
            staticMetricChangedAlert = staticWakeAlert
        )
    }
}

/**
 * Pure, deterministic Human-in-the-Loop Step-Down Optimizer.
 * Never mutates schedules silently — computes recommendations for user review in the Data tab.
 */
object MetricOptimizer {

    const val DEFAULT_MIN_OBSERVATION_MS = 15L * 60_000L
    const val DEFAULT_MIN_TRIPS = 2
    const val MAX_POLL_OBSERVATION_TICK_MS = 60_000L
    const val MAX_SAME_DRIVE_CHANGE_GAP_MS = 30L * 60_000L
    const val PROTECTED_QUIET_FLOOR_MS = 30_000L

    /** Ordered Nyquist step ladder (ms) for snapping minChangeIntervalMs / 2 recommendations. */
    val NYQUIST_LADDER_MS: List<Long> = listOf(
        0L,
        500L,
        1_000L,
        2_000L,
        5_000L,
        10_000L,
        15_000L,
        30_000L,
        60_000L,
        120_000L,
        300_000L
    )

    /** Iterative step-down ladder for non-protected metrics with 0 observed changes (followed by STATIC). */
    val QUIET_LADDER_MS: List<Long> = listOf(
        2_000L,
        5_000L,
        15_000L,
        60_000L
    )

    /** Iterative step-down ladder for protected diagnostic metrics with 0 observed changes (caps at 30s). */
    val PROTECTED_QUIET_LADDER_MS: List<Long> = listOf(
        2_000L,
        5_000L,
        15_000L,
        PROTECTED_QUIET_FLOOR_MS
    )

    val PROTECTED_DIAGNOSTIC_METRICS: Set<String> = setOf(
        "number_fault_codes",
        "status_mil",
        "distance_sine_mil_active",
        "ecu_voltage",
        "engine_coolant_temperature",
        "fuel_level"
    )

    fun isDistinctNumericChange(prevVal: Double, newVal: Double): Boolean {
        val threshold = maxOf(0.01, abs(prevVal) * 0.002)
        return abs(newVal - prevVal) > threshold
    }

    fun snapToNyquistLadder(nyquistHalfMs: Long): Long {
        if (nyquistHalfMs <= 0L) return 0L
        return NYQUIST_LADDER_MS.lastOrNull { it <= nyquistHalfMs } ?: 0L
    }

    fun isProvenFast(profile: MetricProfileEntity): Boolean {
        if (profile.scheduleMode != MODE_INTERVAL) return false
        val minDelta = profile.minChangeIntervalMs ?: return false
        val safeTarget = snapToNyquistLadder(minDelta / 2L)
        return minDelta < 2_000L || safeTarget <= maxOf(profile.pollIntervalMs, 500L)
    }

    fun computeSuggestion(
        profile: MetricProfileEntity,
        minObservationMs: Long = DEFAULT_MIN_OBSERVATION_MS,
        minTrips: Int = DEFAULT_MIN_TRIPS
    ): OptimizationSuggestion? {
        if (profile.isLocked) return null
        if (profile.scheduleMode == MODE_DISABLED) return null

        if (profile.scheduleMode == MODE_STATIC) {
            return if (profile.totalChangesEver > 0L && profile.lastChangeTimestampMs != null) {
                OptimizationSuggestion(
                    targetMode = MODE_INTERVAL,
                    targetIntervalMs = 15_000L,
                    buttonLabel = "Enable → 15s",
                    reason = "Static metric changed value — re-enable 15s interval polling?",
                    isWakeupFromStatic = true
                )
            } else {
                null
            }
        }

        // scheduleMode == MODE_INTERVAL
        if (isProvenFast(profile)) return null

        if (profile.observedAtCurrentIntervalMs < minObservationMs ||
            profile.tripsAtCurrentInterval < minTrips
        ) {
            return null
        }

        val currentLabel = formatRateBadge(profile.scheduleMode, profile.pollIntervalMs)

        // Case 1: Metric has demonstrated at least 2 intra-drive changes -> Nyquist safe target
        val minDelta = profile.minChangeIntervalMs
        if (minDelta != null) {
            val safeTargetMs = snapToNyquistLadder(minDelta / 2L)
            if (safeTargetMs <= maxOf(profile.pollIntervalMs, 500L)) {
                return null
            }
            val targetLabel = formatRateBadge(MODE_INTERVAL, safeTargetMs)
            return OptimizationSuggestion(
                targetMode = MODE_INTERVAL,
                targetIntervalMs = safeTargetMs,
                buttonLabel = "Step → $targetLabel",
                reason = "Fastest change ever: ${formatDurationSeconds(minDelta)} — safe to slow from $currentLabel → $targetLabel"
            )
        }

        // Case 2: Metric has NEVER changed (totalChangesEver == 0)
        if (profile.totalChangesEver == 0L) {
            val isProtected = profile.metricName in PROTECTED_DIAGNOSTIC_METRICS
            val obsMinText = formatMinutes(profile.observedAtCurrentIntervalMs)
            if (isProtected) {
                val nextProtectedMs = PROTECTED_QUIET_LADDER_MS.firstOrNull { it > profile.pollIntervalMs }
                    ?: return null
                val targetLabel = formatRateBadge(MODE_INTERVAL, nextProtectedMs)
                return OptimizationSuggestion(
                    targetMode = MODE_INTERVAL,
                    targetIntervalMs = nextProtectedMs,
                    buttonLabel = "Step → $targetLabel",
                    reason = "No changes seen in $obsMinText across ${profile.tripsAtCurrentInterval} trips — step down to $targetLabel?"
                )
            } else {
                val nextQuietMs = QUIET_LADDER_MS.firstOrNull { it > profile.pollIntervalMs }
                return if (nextQuietMs != null) {
                    val targetLabel = formatRateBadge(MODE_INTERVAL, nextQuietMs)
                    OptimizationSuggestion(
                        targetMode = MODE_INTERVAL,
                        targetIntervalMs = nextQuietMs,
                        buttonLabel = "Step → $targetLabel",
                        reason = "No changes seen in $obsMinText across ${profile.tripsAtCurrentInterval} trips — step down to $targetLabel?"
                    )
                } else {
                    OptimizationSuggestion(
                        targetMode = MODE_STATIC,
                        targetIntervalMs = profile.pollIntervalMs,
                        buttonLabel = "→ Static",
                        reason = "No changes seen across drives — move to Static (1x/drive)?"
                    )
                }
            }
        }

        // Edge case: changed once ever (e.g. between drives) so minChangeIntervalMs is still null;
        // allow cautious stepping up to 15s (never STATIC) while waiting for a 2nd change.
        val cautiousLadder = listOf(2_000L, 5_000L, 15_000L)
        val nextCautiousMs = cautiousLadder.firstOrNull { it > profile.pollIntervalMs } ?: return null
        val targetLabel = formatRateBadge(MODE_INTERVAL, nextCautiousMs)
        return OptimizationSuggestion(
            targetMode = MODE_INTERVAL,
            targetIntervalMs = nextCautiousMs,
            buttonLabel = "Step → $targetLabel",
            reason = "Only ${profile.totalChangesEver} change seen in ${formatMinutes(profile.observedAtCurrentIntervalMs)} — step down to $targetLabel?"
        )
    }

    fun applySuggestion(
        profile: MetricProfileEntity,
        suggestion: OptimizationSuggestion
    ): MetricProfileEntity {
        val nextTotalChanges = if (suggestion.isWakeupFromStatic) profile.totalChangesEver else profile.totalChangesEver
        return profile.copy(
            scheduleMode = suggestion.targetMode,
            pollIntervalMs = suggestion.targetIntervalMs,
            totalChangesEver = nextTotalChanges,
            observedAtCurrentIntervalMs = 0L,
            tripsAtCurrentInterval = 0
        )
    }

    fun formatRateBadge(scheduleMode: String, pollIntervalMs: Long): String {
        return when (scheduleMode) {
            MODE_DISABLED -> "Off"
            MODE_STATIC -> "Static"
            else -> when {
                pollIntervalMs <= 0L -> "Max"
                pollIntervalMs < 1_000L -> "${pollIntervalMs}ms"
                pollIntervalMs > 60_000L && pollIntervalMs % 60_000L == 0L -> "${pollIntervalMs / 60_000L}m"
                pollIntervalMs % 1_000L == 0L -> "${pollIntervalMs / 1_000L}s"
                else -> String.format(Locale.US, "%.1fs", pollIntervalMs / 1000.0)
            }
        }
    }

    fun formatDurationSeconds(durationMs: Long): String {
        return when {
            durationMs < 1_000L -> String.format(Locale.US, "%.2fs", durationMs / 1000.0)
            durationMs < 60_000L -> String.format(Locale.US, "%.1fs", durationMs / 1000.0)
            else -> String.format(Locale.US, "%.1fm", durationMs / 60_000.0)
        }
    }

    fun formatMinutes(durationMs: Long): String {
        val mins = durationMs / 60_000L
        return if (mins >= 1L) "${mins}m" else "${durationMs / 1_000L}s"
    }
}
