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
    val isSlowdown: Boolean
)

/**
 * Pure, deterministic Human-in-the-Loop Safe-Period Optimizer driven by ProvenBoundsTracker:
 * - Never auto-changes schedules behind the user's back.
 * - Uses Safe Nyquist Period = provenLowerBoundMs / 2 (< 250ms -> 0ms Max Speed; else rounded down to 100ms).
 * - Recommends STATIC only after 0 changes across >= 2 rides and >= 20 minutes cumulative observation.
 * - Resets censored provenLowerBoundMs == 0L on remaining 0ms metrics when slowdowns free up CAN bus time.
 */
object MetricOptimizer {

    const val DEFAULT_MIN_STATIC_CUMULATIVE_MS = 20L * 60_000L
    const val DEFAULT_MIN_ZERO_CHANGE_RIDES = 2
    const val INTERIM_FIRST_RIDE_UNBROKEN_MS = 10L * 60_000L
    const val INTERIM_MAX_PERIOD_MS = 60_000L
    const val MIN_TIMED_SAFE_PERIOD_MS = 250L
    const val MEANINGFUL_INTERVAL_DIFF_MS = 250L

    /**
     * Computes exact Safe Nyquist Period (ms) from provenLowerBoundMs:
     *   safeRaw = provenLowerBoundMs / 2
     *   if safeRaw < 250ms -> 0ms (Max Speed)
     *   else -> rounded down to clean 100ms precision.
     */
    fun computeSafePeriodMs(provenLowerBoundMs: Long): Long {
        if (provenLowerBoundMs <= 0L) return 0L
        val half = provenLowerBoundMs / 2L
        if (half < MIN_TIMED_SAFE_PERIOD_MS) return 0L
        return (half / 100L) * 100L
    }

    fun computeSuggestion(
        profile: MetricProfileEntity,
        minStaticCumulativeMs: Long = DEFAULT_MIN_STATIC_CUMULATIVE_MS,
        minZeroChangeRides: Int = DEFAULT_MIN_ZERO_CHANGE_RIDES
    ): OptimizationSuggestion? {
        if (profile.isLocked) return null
        if (profile.scheduleMode == MODE_DISABLED) return null

        val lowerMs = profile.provenLowerBoundMs
        if (lowerMs != null) {
            val safePeriodMs = computeSafePeriodMs(lowerMs)
            val needsUpdate = when {
                profile.scheduleMode != MODE_INTERVAL -> true
                safePeriodMs == 0L && profile.pollIntervalMs > 0L -> true
                abs(safePeriodMs - profile.pollIntervalMs) >= MEANINGFUL_INTERVAL_DIFF_MS -> true
                else -> false
            }
            if (!needsUpdate) return null

            val targetText = formatRateShort(MODE_INTERVAL, safePeriodMs)
            val isSlowing = profile.scheduleMode == MODE_INTERVAL && safePeriodMs > profile.pollIntervalMs
            val currentText = formatRateShort(profile.scheduleMode, profile.pollIntervalMs)
            val reason = if (isSlowing) {
                "Min proven hold ${formatBoundDuration(lowerMs)} → safe Nyquist rate $targetText"
            } else {
                "Faster hold ${formatBoundDuration(lowerMs)} observed — tighten $currentText → $targetText"
            }
            return OptimizationSuggestion(
                targetMode = MODE_INTERVAL,
                targetIntervalMs = safePeriodMs,
                buttonLabel = "Set $targetText",
                reason = reason,
                isSlowdown = isSlowing
            )
        }

        // provenLowerBoundMs == null (0 completed interior states so far)
        if (profile.totalChangesEver == 0L) {
            // 2+ rides and >= 20m cumulative with 0 changes -> STATIC (Once per drive)
            if (profile.zeroChangeRidesCount >= minZeroChangeRides &&
                profile.cumulativeUnchangedMs >= minStaticCumulativeMs
            ) {
                if (profile.scheduleMode == MODE_STATIC) return null
                return OptimizationSuggestion(
                    targetMode = MODE_STATIC,
                    targetIntervalMs = profile.pollIntervalMs,
                    buttonLabel = "Set Static",
                    reason = "0 changes across ${profile.zeroChangeRidesCount} rides (${formatBoundDuration(profile.cumulativeUnchangedMs)}) → Static (1x/drive)",
                    isSlowdown = true
                )
            }

            // Interim Ride 1 recommendation once unbroken hold >= 10 minutes
            if (profile.scheduleMode == MODE_INTERVAL &&
                profile.maxUnbrokenHoldMs >= INTERIM_FIRST_RIDE_UNBROKEN_MS
            ) {
                val interimMs = ((minOf(profile.maxUnbrokenHoldMs / 2L, INTERIM_MAX_PERIOD_MS)) / 100L) * 100L
                if ((interimMs - profile.pollIntervalMs) >= MEANINGFUL_INTERVAL_DIFF_MS) {
                    val targetText = formatRateShort(MODE_INTERVAL, interimMs)
                    return OptimizationSuggestion(
                        targetMode = MODE_INTERVAL,
                        targetIntervalMs = interimMs,
                        buttonLabel = "Set $targetText",
                        reason = "Unchanged for ${formatBoundDuration(profile.maxUnbrokenHoldMs)} — interim rate until ≥$minZeroChangeRides rides confirm Static",
                        isSlowdown = true
                    )
                }
            }
            return null
        }

        // Changed at least once while in STATIC -> suggest re-probing at Max Speed
        if (profile.scheduleMode == MODE_STATIC && profile.totalChangesEver > 0L) {
            return OptimizationSuggestion(
                targetMode = MODE_INTERVAL,
                targetIntervalMs = 0L,
                buttonLabel = "Set Max",
                reason = "Static metric changed value — re-probe at Max Speed",
                isSlowdown = false
            )
        }

        // Changed once per ride so far, no bracketed A -> B -> C interior state yet
        return null
    }

    fun applySuggestion(
        profile: MetricProfileEntity,
        suggestion: OptimizationSuggestion
    ): MetricProfileEntity {
        return profile.copy(
            scheduleMode = suggestion.targetMode,
            pollIntervalMs = suggestion.targetIntervalMs.coerceAtLeast(0L)
        )
    }

    /**
     * Rule 3.D.3: When slowdowns free up CAN bus bandwidth, any metric remaining at 0ms (Max Speed)
     * whose provenLowerBoundMs was censored to 0L on a crowded bus resets provenLowerBoundMs = null
     * (while preserving provenUpperBoundMs!) so the faster bus lap can measure its true hold time.
     */
    fun resetCensoredZeroLowerBoundsForReprobe(
        profiles: Map<String, MetricProfileEntity>
    ): List<MetricProfileEntity> {
        val resetList = ArrayList<MetricProfileEntity>()
        for (p in profiles.values) {
            if (p.scheduleMode == MODE_INTERVAL &&
                p.pollIntervalMs == 0L &&
                p.provenLowerBoundMs == 0L
            ) {
                resetList.add(p.copy(provenLowerBoundMs = null))
            }
        }
        return resetList
    }

    fun formatBoundsReadout(profile: MetricProfileEntity): String {
        val lower = profile.provenLowerBoundMs
        val upperText = profile.provenUpperBoundMs?.let { formatBoundDuration(it) } ?: "Static (∞)"

        if (lower != null) {
            val lowerText = if (lower == 0L) "0ms (Max)" else formatBoundDuration(lower)
            return "Min Proven Hold: $lowerText  |  Max Ceiling: $upperText"
        }

        if (profile.totalChangesEver == 0L) {
            val spanMs = maxOf(profile.cumulativeUnchangedMs, profile.maxUnbrokenHoldMs)
            val rides = profile.zeroChangeRidesCount
            val rideLabel = if (rides == 1) "1 ride" else "$rides rides"
            return "Unchanged: ${formatBoundDuration(spanMs)} ($rideLabel)  |  Max Ceiling: $upperText"
        }

        val chgWord = if (profile.totalChangesEver == 1L) "1 change" else "${profile.totalChangesEver} changes"
        return "Collecting bounds ($chgWord seen)  |  Max Ceiling: $upperText"
    }

    fun formatPollingBadge(scheduleMode: String, pollIntervalMs: Long): String {
        return when (scheduleMode) {
            MODE_DISABLED -> "Off"
            MODE_STATIC -> "Polling: Static"
            else -> "Polling: ${formatRateShort(MODE_INTERVAL, pollIntervalMs)}"
        }
    }

    fun formatRateShort(scheduleMode: String, pollIntervalMs: Long): String {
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

    fun formatBoundDuration(durationMs: Long): String {
        return when {
            durationMs <= 0L -> "0ms"
            durationMs < 1_000L -> "${durationMs}ms"
            durationMs < 60_000L -> {
                if (durationMs % 1_000L == 0L) {
                    "${durationMs / 1_000L}s"
                } else {
                    String.format(Locale.US, "%.1fs", durationMs / 1000.0)
                }
            }
            else -> String.format(Locale.US, "%.1fm", durationMs / 60_000.0)
        }
    }
}
