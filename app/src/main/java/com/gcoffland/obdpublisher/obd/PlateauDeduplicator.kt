package com.gcoffland.obdpublisher.obd

import java.util.Locale

data class RbeStatsSnapshot(
    val rawPolledCount: Long = 0L,
    val queuedCount: Long = 0L,
    val suppressedCount: Long = 0L,
    val endOfRideCornersFlushed: Int = 0
) {
    val savedPercent: Double
        get() = if (rawPolledCount <= 0L) 0.0 else (suppressedCount * 100.0) / rawPolledCount.toDouble()

    fun formatStatusSummary(): String {
        val nf = java.text.NumberFormat.getIntegerInstance(Locale.US)
        val pct = String.format(Locale.US, "%.1f%%", savedPercent)
        return "Raw Polled: ${nf.format(rawPolledCount)} • Queued (RBE): ${nf.format(queuedCount)} ($pct saved)"
    }
}

/**
 * Per-ride Plateau-Corner Report-by-Exception (RBE) Deduplicator.
 *
 * Sits strictly AFTER ProvenBoundsTracker (which observes 100% of raw polled samples) and
 * BEFORE SQLite PendingReading persistence:
 *   1. Emits first reading of each ride (t_0, v_0).
 *   2. Suppresses redundant middle plateau duplicates while tracking heldCornerTs = t_last
 *      (unless maxSilenceHeartbeatMs > 0 and t_i - emittedTs >= maxSilenceHeartbeatMs).
 *   3. On value change (v_i != emittedVal beyond 1e-6), emits held right-hand plateau corner
 *      (heldCornerTs, emittedVal) first (if heldCornerTs > emittedTs && heldCornerTs < t_i),
 *      followed by the new transition (t_i, v_i).
 *   4. On ride end (flushAllHeldCorners()), emits every remaining (heldCornerTs, emittedVal)
 *      before final SQLite/MQTT upload flush so ride-final values and timestamps are preserved.
 */
class PlateauDeduplicator {

    private class MetricRbeState(
        var pid: Int,
        val metric: String,
        var unit: String,
        var emittedVal: DecodedValue,
        var emittedTs: Long,
        var heldCornerTs: Long?
    )

    private val lock = Any()
    private val stateByMetric = LinkedHashMap<String, MetricRbeState>()

    private var rawPolledTotal: Long = 0L
    private var queuedTotal: Long = 0L
    private var endCornersFlushedTotal: Int = 0

    fun processReading(
        reading: DecodedReading,
        rbeEnabled: Boolean = true,
        maxSilenceHeartbeatMs: Long = 0L
    ): List<DecodedReading> = synchronized(lock) {
        processBatchInternal(listOf(reading), rbeEnabled, maxSilenceHeartbeatMs)
    }

    fun processReadings(
        readings: List<DecodedReading>,
        rbeEnabled: Boolean = true,
        maxSilenceHeartbeatMs: Long = 0L
    ): List<DecodedReading> = synchronized(lock) {
        if (readings.isEmpty()) return emptyList()
        processBatchInternal(readings, rbeEnabled, maxSilenceHeartbeatMs)
    }

    private fun processBatchInternal(
        readings: List<DecodedReading>,
        rbeEnabled: Boolean,
        maxSilenceHeartbeatMs: Long
    ): List<DecodedReading> {
        val out = ArrayList<DecodedReading>(readings.size * 2)

        for (r in readings) {
            rawPolledTotal += 1L

            if (!rbeEnabled) {
                // If RBE was toggled off mid-ride while holding a plateau corner, flush that corner first
                val st = stateByMetric[r.metric]
                val heldTs = st?.heldCornerTs
                if (st != null && heldTs != null && heldTs > st.emittedTs && heldTs < r.timestampMs) {
                    out.add(
                        DecodedReading(
                            timestampMs = heldTs,
                            pid = st.pid,
                            metric = st.metric,
                            value = st.emittedVal,
                            unit = st.unit
                        )
                    )
                    queuedTotal += 1L
                }
                stateByMetric[r.metric] = MetricRbeState(
                    pid = r.pid,
                    metric = r.metric,
                    unit = r.unit,
                    emittedVal = r.value,
                    emittedTs = r.timestampMs,
                    heldCornerTs = null
                )
                out.add(r)
                queuedTotal += 1L
                continue
            }

            val st = stateByMetric[r.metric]
            if (st == null) {
                // Event 1: First valid reading of the ride (t_0, v_0) -> emit immediately
                stateByMetric[r.metric] = MetricRbeState(
                    pid = r.pid,
                    metric = r.metric,
                    unit = r.unit,
                    emittedVal = r.value,
                    emittedTs = r.timestampMs,
                    heldCornerTs = null
                )
                out.add(r)
                queuedTotal += 1L
                continue
            }

            st.pid = r.pid
            st.unit = r.unit

            if (ProvenBoundsTracker.areValuesEqual(r.value, st.emittedVal)) {
                // Event 2: Unchanged value (within 1e-6)
                if (maxSilenceHeartbeatMs > 0L && (r.timestampMs - st.emittedTs) >= maxSilenceHeartbeatMs) {
                    out.add(r)
                    queuedTotal += 1L
                    st.emittedTs = r.timestampMs
                    st.heldCornerTs = null
                } else if (r.timestampMs > st.emittedTs) {
                    st.heldCornerTs = r.timestampMs
                }
            } else {
                // Event 3: Value CHANGED!
                val heldTs = st.heldCornerTs
                if (heldTs != null && heldTs > st.emittedTs && heldTs < r.timestampMs) {
                    out.add(
                        DecodedReading(
                            timestampMs = heldTs,
                            pid = st.pid,
                            metric = st.metric,
                            value = st.emittedVal,
                            unit = st.unit
                        )
                    )
                    queuedTotal += 1L
                }
                out.add(r)
                queuedTotal += 1L
                st.emittedVal = r.value
                st.emittedTs = r.timestampMs
                st.heldCornerTs = null
            }
        }

        return out
    }

    /**
     * Event 4: End of Ride / OBD Disconnect / Service Stop.
     * Emits every pending right-hand plateau corner (heldCornerTs, emittedVal) and clears heldCornerTs.
     */
    fun flushAllHeldCorners(): List<DecodedReading> = synchronized(lock) {
        val flushed = ArrayList<DecodedReading>()
        for (st in stateByMetric.values) {
            val heldTs = st.heldCornerTs
            if (heldTs != null && heldTs > st.emittedTs) {
                flushed.add(
                    DecodedReading(
                        timestampMs = heldTs,
                        pid = st.pid,
                        metric = st.metric,
                        value = st.emittedVal,
                        unit = st.unit
                    )
                )
                queuedTotal += 1L
            }
            st.heldCornerTs = null
        }
        endCornersFlushedTotal += flushed.size
        flushed
    }

    fun snapshotStats(): RbeStatsSnapshot = synchronized(lock) {
        val suppressed = (rawPolledTotal - queuedTotal).coerceAtLeast(0L)
        RbeStatsSnapshot(
            rawPolledCount = rawPolledTotal,
            queuedCount = queuedTotal,
            suppressedCount = suppressed,
            endOfRideCornersFlushed = endCornersFlushedTotal
        )
    }
}
