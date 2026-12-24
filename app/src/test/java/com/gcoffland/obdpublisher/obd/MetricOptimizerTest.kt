package com.gcoffland.obdpublisher.obd

import com.gcoffland.obdpublisher.db.MetricProfileEntity
import com.gcoffland.obdpublisher.db.MetricProfileEntity.Companion.MODE_INTERVAL
import com.gcoffland.obdpublisher.db.MetricProfileEntity.Companion.MODE_STATIC
import com.gcoffland.obdpublisher.ui.MetricConfigBottomSheet
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MetricOptimizerTest {

    @Test
    fun test1_digitalEquality_detectsOdometerAndRuntimeIncrements_within1e6() {
        // Exact 1e-6 digital register equality: must NEVER mask 0.62 mi odometer or 0.0011 hr runtime steps!
        assertFalse(
            ProvenBoundsTracker.areValuesEqual(
                DecodedValue.Numeric(22504.0),
                DecodedValue.Numeric(22504.62)
            )
        )
        assertFalse(
            ProvenBoundsTracker.areValuesEqual(
                DecodedValue.Numeric(0.1000),
                DecodedValue.Numeric(0.1011)
            )
        )
        assertTrue(
            ProvenBoundsTracker.areValuesEqual(
                DecodedValue.Numeric(22504.0),
                DecodedValue.Numeric(22504.0000004)
            )
        )

        // Verify ProvenBoundsTracker records transitions on both distance_since_ecu_reset and running_time
        val tracker = ProvenBoundsTracker()
        var distProfile: MetricProfileEntity? = null
        distProfile = tracker.observe(distProfile, "distance_since_ecu_reset", 0x31, DecodedValue.Numeric(22504.0), 1_000L).updatedProfile
        val distObs = tracker.observe(distProfile, "distance_since_ecu_reset", 0x31, DecodedValue.Numeric(22504.62), 61_000L)
        assertTrue(distObs.didChangeThisSample)
        assertEquals(1L, distObs.updatedProfile.totalChangesEver)

        var runtimeProfile: MetricProfileEntity? = null
        runtimeProfile = tracker.observe(runtimeProfile, "running_time", 0x1F, DecodedValue.Numeric(0.1000), 1_000L).updatedProfile
        val runObs = tracker.observe(runtimeProfile, "running_time", 0x1F, DecodedValue.Numeric(0.1011), 5_000L)
        assertTrue(runObs.didChangeThisSample)
        assertEquals(1L, runObs.updatedProfile.totalChangesEver)
    }

    @Test
    fun test2_rideStartAndEndTruncationImmunity_ignoresUnbracketedBoundaryStates() {
        val tracker = ProvenBoundsTracker()
        var p: MetricProfileEntity? = null

        // Initial state A (already active before polling started at t=0..500): unbracketed on left!
        p = tracker.observe(p, "fuel_level", 0x2F, DecodedValue.Numeric(55.0), 0L).updatedProfile
        p = tracker.observe(p, "fuel_level", 0x2F, DecodedValue.Numeric(55.0), 500L).updatedProfile

        // Transition A -> B at t=1000, then holds B until engine stops at t=2000: B is unbracketed on right!
        p = tracker.observe(p, "fuel_level", 0x2F, DecodedValue.Numeric(54.6), 1_000L).updatedProfile
        p = tracker.observe(p, "fuel_level", 0x2F, DecodedValue.Numeric(54.6), 2_000L).updatedProfile

        val map = LinkedHashMap<String, MetricProfileEntity>().apply { put("fuel_level", p!!) }
        val finalized = tracker.finalizeRide(map)["fuel_level"] ?: p!!

        assertEquals(1L, finalized.totalChangesEver)
        assertEquals(0L, finalized.interiorStatesCount)
        assertNull(finalized.provenLowerBoundMs)
        assertNull(finalized.provenUpperBoundMs)
        assertNull(MetricOptimizer.computeSuggestion(finalized))
    }

    @Test
    fun test3_singleSampleFastSensor_yieldsLower0_Upper7600_recommendsMaxSpeed() {
        val tracker = ProvenBoundsTracker()
        var p: MetricProfileEntity? = null

        // 1820 (t=0) -> 1855 (t=3800) -> 1910 (t=7600)
        p = tracker.observe(p, "engine_speed", 0x0C, DecodedValue.Numeric(1820.0), 0L).updatedProfile
        p = tracker.observe(p, "engine_speed", 0x0C, DecodedValue.Numeric(1855.0), 3_800L).updatedProfile
        p = tracker.observe(p, "engine_speed", 0x0C, DecodedValue.Numeric(1910.0), 7_600L).updatedProfile

        val result = p!!
        assertEquals(1L, result.interiorStatesCount)
        assertEquals(0L, result.provenLowerBoundMs)
        assertEquals(7_600L, result.provenUpperBoundMs)
        assertEquals(0L, MetricOptimizer.computeSafePeriodMs(result.provenLowerBoundMs!!))
        // Already polling at 0ms (Max Speed), so no slowdown is suggested
        assertNull(MetricOptimizer.computeSuggestion(result))

        // If user had manually over-slowed engine_speed to 2,000ms, optimizer recommends tightening back to Max (0ms)!
        val overSlowed = result.copy(pollIntervalMs = 2_000L)
        val tighten = MetricOptimizer.computeSuggestion(overSlowed)
        assertNotNull(tighten)
        assertEquals(0L, tighten!!.targetIntervalMs)
        assertEquals("Set Max", tighten.buttonLabel)
        assertFalse(tighten.isSlowdown)
    }

    @Test
    fun test4_multiSampleSlowSensor_andMultiRideRunningMinimum() {
        var p: MetricProfileEntity? = null

        // Ride 1: 180 (t=2s) -> 181 (t=3s..12s) -> 182 (t=13s)
        // Interior state 181: t_before=2000, t_first=3000, t_last=12000, t_after=13000 -> L=9000, U=11000
        val ride1 = ProvenBoundsTracker()
        p = ride1.observe(p, "engine_coolant_temperature", 0x05, DecodedValue.Numeric(180.0), 2_000L).updatedProfile
        for (sec in 3..12) {
            p = ride1.observe(p, "engine_coolant_temperature", 0x05, DecodedValue.Numeric(181.0), sec * 1_000L).updatedProfile
        }
        p = ride1.observe(p, "engine_coolant_temperature", 0x05, DecodedValue.Numeric(182.0), 13_000L).updatedProfile

        assertEquals(9_000L, p!!.provenLowerBoundMs)
        assertEquals(11_000L, p.provenUpperBoundMs)
        assertEquals(4_500L, MetricOptimizer.computeSafePeriodMs(p.provenLowerBoundMs!!))
        val sug1 = MetricOptimizer.computeSuggestion(p)
        assertNotNull(sug1)
        assertEquals(4_500L, sug1!!.targetIntervalMs)
        assertEquals("Set 4.5s", sug1.buttonLabel)

        // Ride 2: faster warmup state 175 (t=0s) -> 176 (t=1s..7s) -> 177 (t=8s) -> L=6000, U=8000
        val ride2 = ProvenBoundsTracker()
        p = ride2.observe(p, "engine_coolant_temperature", 0x05, DecodedValue.Numeric(175.0), 0L).updatedProfile
        for (sec in 1..7) {
            p = ride2.observe(p, "engine_coolant_temperature", 0x05, DecodedValue.Numeric(176.0), sec * 1_000L).updatedProfile
        }
        p = ride2.observe(p, "engine_coolant_temperature", 0x05, DecodedValue.Numeric(177.0), 8_000L).updatedProfile

        assertEquals(6_000L, p!!.provenLowerBoundMs)
        assertEquals(8_000L, p.provenUpperBoundMs)
        assertEquals(3_000L, MetricOptimizer.computeSafePeriodMs(p.provenLowerBoundMs!!))
        val sug2 = MetricOptimizer.computeSuggestion(p)
        assertNotNull(sug2)
        assertEquals(3_000L, sug2!!.targetIntervalMs)

        // Ride 3: long steady cruise state 190 (t=0s) -> 191 (t=1s..301s) -> 192 (t=302s) -> L=300_000, U=302_000
        // Running minimums 6000L and 8000L MUST be preserved!
        val ride3 = ProvenBoundsTracker()
        p = ride3.observe(p, "engine_coolant_temperature", 0x05, DecodedValue.Numeric(190.0), 0L).updatedProfile
        p = ride3.observe(p, "engine_coolant_temperature", 0x05, DecodedValue.Numeric(191.0), 1_000L).updatedProfile
        p = ride3.observe(p, "engine_coolant_temperature", 0x05, DecodedValue.Numeric(191.0), 301_000L).updatedProfile
        p = ride3.observe(p, "engine_coolant_temperature", 0x05, DecodedValue.Numeric(192.0), 302_000L).updatedProfile

        assertEquals(6_000L, p!!.provenLowerBoundMs)
        assertEquals(8_000L, p.provenUpperBoundMs)
        assertEquals(3_000L, MetricOptimizer.computeSafePeriodMs(p.provenLowerBoundMs!!))
    }

    @Test
    fun test5_zeroChangeStaticProgression_andLocked15sFaultMonitors() {
        var quiet: MetricProfileEntity? = null
        var faultCodes: MetricProfileEntity? = null
        var statusMil: MetricProfileEntity? = null

        // Ride 1: 12 minutes with 0 changes
        val ride1 = ProvenBoundsTracker()
        for (min in 0..12) {
            val ts = min * 60_000L
            quiet = ride1.observe(quiet, "obd_type", 0x1C, DecodedValue.Text("OBD-II"), ts).updatedProfile
            faultCodes = ride1.observe(faultCodes, "number_fault_codes", 0x01, DecodedValue.Numeric(0.0), ts).updatedProfile
            statusMil = ride1.observe(statusMil, "status_mil", 0x01, DecodedValue.Numeric(0.0), ts).updatedProfile
        }
        val map1 = mapOf(
            "obd_type" to quiet!!,
            "number_fault_codes" to faultCodes!!,
            "status_mil" to statusMil!!
        )
        val fin1 = ride1.finalizeRide(map1)
        quiet = fin1["obd_type"]!!
        faultCodes = fin1["number_fault_codes"]!!
        statusMil = fin1["status_mil"]!!

        // Verify fault monitors defaulted to 15,000ms & isLocked = true
        assertEquals(15_000L, faultCodes.pollIntervalMs)
        assertTrue(faultCodes.isLocked)
        assertEquals(15_000L, statusMil.pollIntervalMs)
        assertTrue(statusMil.isLocked)

        // Ride 1 had 12m (>= 10m unbroken) on 1 ride -> interim 60s recommendation, NOT Static yet
        val interimSug = MetricOptimizer.computeSuggestion(quiet)
        assertNotNull(interimSug)
        assertEquals(MODE_INTERVAL, interimSug!!.targetMode)
        assertEquals(60_000L, interimSug.targetIntervalMs)

        // Ride 2: another 13 minutes with 0 changes (total 25m across 2 zero-change rides)
        val ride2 = ProvenBoundsTracker()
        for (min in 0..13) {
            val ts = 100_000_000L + min * 60_000L
            quiet = ride2.observe(quiet, "obd_type", 0x1C, DecodedValue.Text("OBD-II"), ts).updatedProfile
            faultCodes = ride2.observe(faultCodes, "number_fault_codes", 0x01, DecodedValue.Numeric(0.0), ts).updatedProfile
            statusMil = ride2.observe(statusMil, "status_mil", 0x01, DecodedValue.Numeric(0.0), ts).updatedProfile
        }
        val map2 = mapOf(
            "obd_type" to quiet!!,
            "number_fault_codes" to faultCodes!!,
            "status_mil" to statusMil!!
        )
        val fin2 = ride2.finalizeRide(map2)
        quiet = fin2["obd_type"]!!
        faultCodes = fin2["number_fault_codes"]!!
        statusMil = fin2["status_mil"]!!

        assertNull(quiet.provenUpperBoundMs)
        assertEquals(2, quiet.zeroChangeRidesCount)
        assertEquals(25L * 60_000L, quiet.cumulativeUnchangedMs)

        val staticSug = MetricOptimizer.computeSuggestion(quiet)
        assertNotNull(staticSug)
        assertEquals(MODE_STATIC, staticSug!!.targetMode)
        assertEquals("Set Static", staticSug.buttonLabel)

        // Locked fault monitors remain locked at 15s and NEVER recommend STATIC
        assertNull(MetricOptimizer.computeSuggestion(faultCodes))
        assertNull(MetricOptimizer.computeSuggestion(statusMil))
    }

    @Test
    fun reprobeReset_clearsZeroLowerBound_whileKeepingUpperCeiling_andIntervalParserWorks() {
        val censoredFast = MetricProfileEntity(
            metricName = "throttle_position",
            pidHex = 0x11,
            scheduleMode = MODE_INTERVAL,
            pollIntervalMs = 0L,
            provenLowerBoundMs = 0L,
            provenUpperBoundMs = 3_840L,
            interiorStatesCount = 4L,
            totalChangesEver = 9L
        )
        val alreadyMeasured = MetricProfileEntity(
            metricName = "engine_coolant_temperature",
            pidHex = 0x05,
            scheduleMode = MODE_INTERVAL,
            pollIntervalMs = 4_500L,
            provenLowerBoundMs = 9_000L,
            provenUpperBoundMs = 11_000L
        )

        val reprobed = MetricOptimizer.resetCensoredZeroLowerBoundsForReprobe(
            mapOf(
                censoredFast.metricName to censoredFast,
                alreadyMeasured.metricName to alreadyMeasured
            )
        )
        assertEquals(1, reprobed.size)
        assertEquals("throttle_position", reprobed[0].metricName)
        assertNull(reprobed[0].provenLowerBoundMs)
        assertEquals(3_840L, reprobed[0].provenUpperBoundMs)

        assertEquals(4_600L, MetricConfigBottomSheet.parseIntervalInputToMs("4.6s"))
        assertEquals(0L, MetricConfigBottomSheet.parseIntervalInputToMs("Max"))
        assertEquals(250L, MetricConfigBottomSheet.parseIntervalInputToMs("250ms"))
    }
}
