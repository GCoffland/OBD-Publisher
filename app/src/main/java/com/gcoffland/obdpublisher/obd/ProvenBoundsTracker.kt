package com.gcoffland.obdpublisher.obd

import com.gcoffland.obdpublisher.db.MetricProfileEntity
import kotlin.math.abs

data class BoundsObservationOutcome(
    val updatedProfile: MetricProfileEntity,
    val didChangeThisSample: Boolean,
    val completedInteriorState: Boolean,
    val staticMetricChangedAlert: Boolean
)

/**
 * Per-ride Hold-Time ("Proven Bounds") tracker implementing exact state-dwell geometry:
 *
 * For every complete interior state B observed with both its entry transition (A -> B)
 * and exit transition (B -> C) within the same ride:
 *   - t_before : last sample timestamp of prior state A (A != B)
 *   - t_first  : first sample timestamp of state B
 *   - t_last   : last sample timestamp of state B
 *   - t_after  : first sample timestamp of next state C (C != B)
 *
 *   Proven Lower Bound: L_B = t_last - t_first (>= 0; automatically 0 when B is seen once)
 *   Proven Upper Bound: U_B = t_after - t_before (> 0)
 *
 * Ride boundary rules:
 *   1. Unbracketed initial state of the ride (t_before == null) is never scored on its exit.
 *   2. Unbracketed final state active at ride shutdown (t_after unknown) is never scored.
 *   3. Metrics with 0 intra-ride changes across >= 2 polls record rideSpanMs = t_last - t_first
 *      into zeroChangeRidesCount, cumulativeUnchangedMs, and maxUnbrokenHoldMs on finalizeRide().
 */
class ProvenBoundsTracker {

    private class RideMetricRun(
        val firstPollTs: Long,
        var lastPollTs: Long,
        var pollCount: Int,
        var rideChangesCount: Int,
        var currentVal: DecodedValue,
        var tBeforeCurrentState: Long?,
        var tFirstCurrentState: Long,
        var tLastCurrentState: Long
    )

    private val runsByMetric = LinkedHashMap<String, RideMetricRun>()
    private var rideFinalized = false

    fun observe(
        existing: MetricProfileEntity?,
        metricName: String,
        pidHex: Int,
        value: DecodedValue,
        nowMs: Long,
        defaultNewIntervalMs: Long = 0L
    ): BoundsObservationOutcome {
        val (numVal, strVal) = splitValue(value)

        val baseProfile = existing ?: MetricProfileEntity.createInitialProfile(
            metricName = metricName,
            pidHex = pidHex,
            defaultNewIntervalMs = defaultNewIntervalMs,
            lastValueNum = numVal,
            lastValueStr = strVal,
            nowMs = nowMs
        )

        val run = runsByMetric[metricName]
        if (run == null) {
            // First sample of this metric in the current ride: unbracketed initial state (t_before = null)
            runsByMetric[metricName] = RideMetricRun(
                firstPollTs = nowMs,
                lastPollTs = nowMs,
                pollCount = 1,
                rideChangesCount = 0,
                currentVal = value,
                tBeforeCurrentState = null,
                tFirstCurrentState = nowMs,
                tLastCurrentState = nowMs
            )

            // Check whether value changed relative to previous ride's stored value (e.g. STATIC metric check)
            val prevStored = storedDecodedValue(existing)
            val changedAcrossRides = prevStored != null && !areValuesEqual(prevStored, value)
            val nextChanges = if (changedAcrossRides) baseProfile.totalChangesEver + 1L else baseProfile.totalChangesEver
            val staticAlert = changedAcrossRides && baseProfile.scheduleMode == MetricProfileEntity.MODE_STATIC

            val updated = baseProfile.copy(
                pidHex = pidHex,
                totalChangesEver = nextChanges,
                lastValueNum = numVal,
                lastValueStr = strVal,
                lastSeenMs = nowMs
            )
            return BoundsObservationOutcome(
                updatedProfile = updated,
                didChangeThisSample = changedAcrossRides,
                completedInteriorState = false,
                staticMetricChangedAlert = staticAlert
            )
        }

        val sampleTs = maxOf(nowMs, run.lastPollTs)
        run.pollCount += 1
        run.lastPollTs = sampleTs

        if (areValuesEqual(value, run.currentVal)) {
            // Continuing current plateau
            run.tLastCurrentState = sampleTs
            val liveUnbrokenHold = if (run.rideChangesCount == 0) {
                maxOf(baseProfile.maxUnbrokenHoldMs, sampleTs - run.firstPollTs)
            } else {
                baseProfile.maxUnbrokenHoldMs
            }

            val updated = baseProfile.copy(
                pidHex = pidHex,
                maxUnbrokenHoldMs = liveUnbrokenHold,
                lastValueNum = numVal,
                lastValueStr = strVal,
                lastSeenMs = sampleTs
            )
            return BoundsObservationOutcome(
                updatedProfile = updated,
                didChangeThisSample = false,
                completedInteriorState = false,
                staticMetricChangedAlert = false
            )
        }

        // Distinct value transition occurred at t_after = sampleTs
        run.rideChangesCount += 1
        val nextTotalChanges = baseProfile.totalChangesEver + 1L

        var nextLower = baseProfile.provenLowerBoundMs
        var nextUpper = baseProfile.provenUpperBoundMs
        var nextInteriorCount = baseProfile.interiorStatesCount
        var scoredInterior = false

        val tBefore = run.tBeforeCurrentState
        if (tBefore != null) {
            // Outgoing state B was bracketed on BOTH entry (t_before -> t_first) and exit (t_last -> sampleTs)!
            val lowerB = (run.tLastCurrentState - run.tFirstCurrentState).coerceAtLeast(0L)
            val upperB = (sampleTs - tBefore).coerceAtLeast(maxOf(1L, lowerB))

            val newUpper = minNullable(nextUpper, upperB)
            val candidateLower = minNullable(nextLower, lowerB)
            nextUpper = newUpper
            nextLower = minOf(candidateLower, newUpper)
            nextInteriorCount += 1L
            scoredInterior = true
        }

        // Advance run into the newly entered state (with t_before = last timestamp of outgoing state)
        val outgoingLastTs = run.tLastCurrentState
        run.currentVal = value
        run.tBeforeCurrentState = outgoingLastTs
        run.tFirstCurrentState = sampleTs
        run.tLastCurrentState = sampleTs

        val staticAlert = baseProfile.scheduleMode == MetricProfileEntity.MODE_STATIC

        val updated = baseProfile.copy(
            pidHex = pidHex,
            provenLowerBoundMs = nextLower,
            provenUpperBoundMs = nextUpper,
            interiorStatesCount = nextInteriorCount,
            totalChangesEver = nextTotalChanges,
            lastValueNum = numVal,
            lastValueStr = strVal,
            lastSeenMs = sampleTs
        )
        return BoundsObservationOutcome(
            updatedProfile = updated,
            didChangeThisSample = true,
            completedInteriorState = scoredInterior,
            staticMetricChangedAlert = staticAlert
        )
    }

    /**
     * Finalizes ride-end zero-change statistics without scoring any unbracketed final state.
     * Idempotent per ride instance; returns the map of profiles modified during finalization.
     */
    fun finalizeRide(currentProfiles: Map<String, MetricProfileEntity>): Map<String, MetricProfileEntity> {
        if (rideFinalized) return emptyMap()
        rideFinalized = true

        val modified = LinkedHashMap<String, MetricProfileEntity>()
        for ((metricName, run) in runsByMetric) {
            if (run.rideChangesCount == 0 && run.pollCount >= 2) {
                val existing = currentProfiles[metricName] ?: continue
                val rideSpanMs = (run.lastPollTs - run.firstPollTs).coerceAtLeast(0L)
                modified[metricName] = existing.copy(
                    zeroChangeRidesCount = existing.zeroChangeRidesCount + 1,
                    cumulativeUnchangedMs = existing.cumulativeUnchangedMs + rideSpanMs,
                    maxUnbrokenHoldMs = maxOf(existing.maxUnbrokenHoldMs, rideSpanMs)
                )
            }
        }
        return modified
    }

    companion object {
        const val DIGITAL_EPSILON = 1e-6

        /**
         * Exact digital ECU register equality: numeric readings are equal iff |a - b| <= 1e-6;
         * textual readings are equal iff a == b.
         */
        fun areValuesEqual(a: DecodedValue, b: DecodedValue): Boolean {
            return when {
                a is DecodedValue.Numeric && b is DecodedValue.Numeric ->
                    abs(a.value - b.value) <= DIGITAL_EPSILON
                a is DecodedValue.Text && b is DecodedValue.Text ->
                    a.value == b.value
                else -> false
            }
        }

        private fun splitValue(v: DecodedValue): Pair<Double?, String?> = when (v) {
            is DecodedValue.Numeric -> v.value to null
            is DecodedValue.Text -> null to v.value
        }

        private fun storedDecodedValue(profile: MetricProfileEntity?): DecodedValue? {
            if (profile == null) return null
            profile.lastValueNum?.let { return DecodedValue.Numeric(it) }
            profile.lastValueStr?.let { return DecodedValue.Text(it) }
            return null
        }

        private fun minNullable(existing: Long?, candidate: Long): Long {
            return if (existing == null) candidate else minOf(existing, candidate)
        }
    }
}
