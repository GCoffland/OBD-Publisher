package com.gcoffland.obdpublisher.obd

import com.gcoffland.obdpublisher.db.MetricProfileEntity
import org.junit.Assert.assertEquals
import org.junit.Test

class PlateauDeduplicatorTest {

    private fun sample(ts: Long, value: Double, metric: String = "vehicle_speed") = DecodedReading(
        timestampMs = ts,
        pid = 0x0D,
        metric = metric,
        value = DecodedValue.Numeric(value),
        unit = "mph"
    )

    @Test
    fun test6_plateauCornerRbeExactness_preservesCornersAndEndOfRide_whileTrackerSeesAllRawSamples() {
        val rawStream = listOf(
            sample(0L, 0.0),
            sample(1_000L, 0.0),
            sample(2_000L, 0.0),
            sample(3_000L, 15.0),
            sample(4_000L, 22.0),
            sample(5_000L, 22.0)
        )

        val boundsTracker = ProvenBoundsTracker()
        val deduplicator = PlateauDeduplicator()
        var profile: MetricProfileEntity? = null
        val emitted = ArrayList<DecodedReading>()

        // Pipeline invariant: ProvenBoundsTracker observes 100% of raw samples BEFORE RBE deduplication
        for (raw in rawStream) {
            profile = boundsTracker.observe(
                existing = profile,
                metricName = raw.metric,
                pidHex = raw.pid,
                value = raw.value,
                nowMs = raw.timestampMs
            ).updatedProfile
            emitted.addAll(deduplicator.processReading(raw, rbeEnabled = true, maxSilenceHeartbeatMs = 0L))
        }

        // End of ride flush before final SQLite/MQTT upload
        emitted.addAll(deduplicator.flushAllHeldCorners())

        val expectedPairs = listOf(
            0L to 0.0,       // Ride start
            2_000L to 0.0,   // Right corner of [0..2000] plateau (1000ms middle duplicate suppressed!)
            3_000L to 15.0,  // Single-sample state 15.0 emitted once
            4_000L to 22.0,  // Left corner / transition to 22.0
            5_000L to 22.0   // Ride-end corner flushed by flushAllHeldCorners()
        )
        val actualPairs = emitted.map { it.timestampMs to (it.value as DecodedValue.Numeric).value }
        assertEquals(expectedPairs, actualPairs)

        // Verify RBE accounting: 6 raw polled, 5 queued, 1 middle sample suppressed
        val stats = deduplicator.snapshotStats()
        assertEquals(6L, stats.rawPolledCount)
        assertEquals(5L, stats.queuedCount)
        assertEquals(1L, stats.suppressedCount)
        assertEquals(1, stats.endOfRideCornersFlushed)

        // Verify ProvenBoundsTracker observed all 6 raw samples & scored interior state 15.0 (L=0, U=4000-2000=2000)
        val observed = profile!!
        assertEquals(1L, observed.interiorStatesCount)
        assertEquals(0L, observed.provenLowerBoundMs)
        assertEquals(2_000L, observed.provenUpperBoundMs)
        assertEquals(2L, observed.totalChangesEver)
    }

    @Test
    fun maxSilenceHeartbeat_andDisabledPassthrough_behaveDeterministically() {
        val deduplicator = PlateauDeduplicator()
        val out = ArrayList<DecodedReading>()

        // Constant plateau across 130 seconds with 60s max-silence heartbeat
        for (sec in listOf(0L, 20L, 40L, 60L, 80L, 100L, 120L, 130L)) {
            out.addAll(
                deduplicator.processReading(
                    reading = sample(sec * 1_000L, 65.0),
                    rbeEnabled = true,
                    maxSilenceHeartbeatMs = 60_000L
                )
            )
        }
        out.addAll(deduplicator.flushAllHeldCorners())

        // Emits t=0s (start), t=60s (heartbeat), t=120s (heartbeat), and t=130s (ride-end corner)
        assertEquals(listOf(0L, 60_000L, 120_000L, 130_000L), out.map { it.timestampMs })

        // When rbeEnabled = false, 100% of samples pass straight through
        val passthrough = PlateauDeduplicator()
        val rawThree = listOf(sample(0L, 10.0), sample(1_000L, 10.0), sample(2_000L, 10.0))
        val rawOut = passthrough.processReadings(rawThree, rbeEnabled = false)
        assertEquals(3, rawOut.size)
        assertEquals(0L, passthrough.snapshotStats().suppressedCount)
    }
}
