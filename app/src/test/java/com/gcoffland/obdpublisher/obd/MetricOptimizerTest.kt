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
    fun provenFastDetection_changes350msApart_neverSuggestsSlowdown() {
        var profile: MetricProfileEntity? = null

        // Drive 1: changes spaced 350ms apart across 12 minutes
        val session1 = MetricObservationSession()
        var t = 1_000_000L
        var rpm = 800.0
        for (i in 0 until 2100) {
            rpm += 25.0
            profile = session1.observe(
                existing = profile,
                metricName = "engine_speed",
                pidHex = 0x0C,
                value = DecodedValue.Numeric(rpm),
                nowMs = t,
                defaultNewIntervalMs = 0L
            ).updatedProfile
            t += 350L
        }

        // Drive 2: another 12 minutes of polls (> 20 minutes total, 2 trips)
        val session2 = MetricObservationSession()
        t += 3_600_000L // 1 hour parked gap — must NOT corrupt minChangeIntervalMs
        for (i in 0 until 2100) {
            rpm += 15.0
            profile = session2.observe(
                existing = profile,
                metricName = "engine_speed",
                pidHex = 0x0C,
                value = DecodedValue.Numeric(rpm),
                nowMs = t,
                defaultNewIntervalMs = 0L
            ).updatedProfile
            t += 350L
        }

        val finalProfile = profile!!
        assertEquals(350L, finalProfile.minChangeIntervalMs)
        assertEquals(2, finalProfile.tripsAtCurrentInterval)
        assertTrue(finalProfile.observedAtCurrentIntervalMs >= 20L * 60_000L)
        assertTrue(MetricOptimizer.isProvenFast(finalProfile))
        assertNull(MetricOptimizer.computeSuggestion(finalProfile))
    }

    @Test
    fun continuousNyquistStepDown_14sChanges_suggests5000ms_andStopsAfterApply() {
        var profile: MetricProfileEntity? = null

        // Drive 1: 10 minutes of polling every 1,000ms, value changes every 14,000ms
        val session1 = MetricObservationSession()
        var t = 10_000L
        var temp = 150.0
        for (sec in 0..600) {
            if (sec > 0 && sec % 14 == 0) {
                temp += 2.0
            }
            profile = session1.observe(
                existing = profile,
                metricName = "cat_temperature_b1s1",
                pidHex = 0x3C,
                value = DecodedValue.Numeric(temp),
                nowMs = t,
                defaultNewIntervalMs = 0L
            ).updatedProfile
            t += 1_000L
        }

        // Only 1 trip & 10 minutes so far -> no suggestion yet
        assertNull(MetricOptimizer.computeSuggestion(profile!!))

        // Drive 2: another 10 minutes (total 20 minutes across 2 trips), changes spaced 14,000ms
        val session2 = MetricObservationSession()
        t += 7_200_000L // 2 hours parked
        for (sec in 0..600) {
            if (sec > 0 && sec % 14 == 0) {
                temp += 2.0
            }
            profile = session2.observe(
                existing = profile,
                metricName = "cat_temperature_b1s1",
                pidHex = 0x3C,
                value = DecodedValue.Numeric(temp),
                nowMs = t,
                defaultNewIntervalMs = 0L
            ).updatedProfile
            t += 1_000L
        }

        val observedProfile = profile!!
        assertEquals(14_000L, observedProfile.minChangeIntervalMs)
        assertEquals(2, observedProfile.tripsAtCurrentInterval)
        assertTrue(observedProfile.observedAtCurrentIntervalMs >= 20L * 60_000L)

        // Nyquist safe target = 14,000 / 2 = 7,000ms -> snaps down to 5,000ms on ladder!
        val suggestion = MetricOptimizer.computeSuggestion(observedProfile)
        assertNotNull(suggestion)
        assertEquals(MODE_INTERVAL, suggestion!!.targetMode)
        assertEquals(5_000L, suggestion.targetIntervalMs)
        assertEquals("Step → 5s", suggestion.buttonLabel)

        // Apply suggestion -> resets observedAtCurrentIntervalMs to 0 & tripsAtCurrentInterval to 0
        val steppedProfile = MetricOptimizer.applySuggestion(observedProfile, suggestion)
        assertEquals(5_000L, steppedProfile.pollIntervalMs)
        assertEquals(0L, steppedProfile.observedAtCurrentIntervalMs)
        assertEquals(0, steppedProfile.tripsAtCurrentInterval)
        assertNull(MetricOptimizer.computeSuggestion(steppedProfile))

        // Even after another 30 minutes across 3 trips at 5,000ms, safeTarget (5,000ms) <= pollIntervalMs (5,000ms)
        // -> marked Proven Fast at 5s and never suggests slowing further!
        val matureAt5s = steppedProfile.copy(
            observedAtCurrentIntervalMs = 30L * 60_000L,
            tripsAtCurrentInterval = 3
        )
        assertTrue(MetricOptimizer.isProvenFast(matureAt5s))
        assertNull(MetricOptimizer.computeSuggestion(matureAt5s))
    }

    @Test
    fun iterativeQuietMetricLadder_nonProtectedReachesStatic_protectedCapsAt30s() {
        // 1. Non-protected unchanging metric: Max (0ms) -> 2s -> 5s -> 15s -> 60s -> STATIC
        var quiet = MetricProfileEntity(
            metricName = "obd_type",
            pidHex = 0x1C,
            scheduleMode = MODE_INTERVAL,
            pollIntervalMs = 0L,
            totalChangesEver = 0L,
            observedAtCurrentIntervalMs = 20L * 60_000L,
            tripsAtCurrentInterval = 2
        )

        val expectedIntervals = listOf(2_000L, 5_000L, 15_000L, 60_000L)
        for (expectedMs in expectedIntervals) {
            val sug = MetricOptimizer.computeSuggestion(quiet)
            assertNotNull("Expected step to $expectedMs", sug)
            assertEquals(MODE_INTERVAL, sug!!.targetMode)
            assertEquals(expectedMs, sug.targetIntervalMs)

            quiet = MetricOptimizer.applySuggestion(quiet, sug)
            assertEquals(0L, quiet.observedAtCurrentIntervalMs)
            // Must wait for fresh observation at new rate before next suggestion
            assertNull(MetricOptimizer.computeSuggestion(quiet))

            // Accumulate fresh 20m across 2 trips at the new slower rate
            quiet = quiet.copy(
                observedAtCurrentIntervalMs = 20L * 60_000L,
                tripsAtCurrentInterval = 2
            )
        }

        // At 60s with still 0 changes across 20m & 2 trips -> suggests STATIC (1x/drive)
        val toStatic = MetricOptimizer.computeSuggestion(quiet)
        assertNotNull(toStatic)
        assertEquals(MODE_STATIC, toStatic!!.targetMode)
        assertEquals("→ Static", toStatic.buttonLabel)

        quiet = MetricOptimizer.applySuggestion(quiet, toStatic)
        assertEquals(MODE_STATIC, quiet.scheduleMode)
        assertNull(MetricOptimizer.computeSuggestion(quiet))

        // If a STATIC metric later changes value on a future drive -> suggests re-enabling interval polling!
        val wakeSession = MetricObservationSession()
        val seededStatic = quiet.copy(lastValueStr = "OBD-II")
        val woken = wakeSession.observe(
            existing = seededStatic,
            metricName = "obd_type",
            pidHex = 0x1C,
            value = DecodedValue.Text("EOBD"),
            nowMs = 99_000_000L
        )
        assertTrue(woken.staticMetricChangedAlert)
        val wakeSug = MetricOptimizer.computeSuggestion(woken.updatedProfile)
        assertNotNull(wakeSug)
        assertTrue(wakeSug!!.isWakeupFromStatic)
        assertEquals(MODE_INTERVAL, wakeSug.targetMode)
        assertEquals(15_000L, wakeSug.targetIntervalMs)

        // 2. Protected diagnostic metrics (number_fault_codes, status_mil) cap at 30s and NEVER suggest STATIC
        for (protectedName in listOf("number_fault_codes", "status_mil")) {
            var prot = MetricProfileEntity(
                metricName = protectedName,
                pidHex = 0x01,
                scheduleMode = MODE_INTERVAL,
                pollIntervalMs = 0L,
                totalChangesEver = 0L,
                observedAtCurrentIntervalMs = 25L * 60_000L,
                tripsAtCurrentInterval = 2
            )

            for (expectedProtectedStep in listOf(2_000L, 5_000L, 15_000L, 30_000L)) {
                val sug = MetricOptimizer.computeSuggestion(prot)
                assertNotNull("Expected $protectedName to step to $expectedProtectedStep", sug)
                assertEquals(MODE_INTERVAL, sug!!.targetMode)
                assertEquals(expectedProtectedStep, sug.targetIntervalMs)
                prot = MetricOptimizer.applySuggestion(prot, sug).copy(
                    observedAtCurrentIntervalMs = 25L * 60_000L,
                    tripsAtCurrentInterval = 3
                )
            }

            // At 30,000ms with 0 changes -> capped! Must return null and NEVER suggest 60s or STATIC
            assertEquals(30_000L, prot.pollIntervalMs)
            assertNull(MetricOptimizer.computeSuggestion(prot))
        }
    }

    @Test
    fun lockPinImmunity_suppressesAllOptimizationSuggestions() {
        val lockedQuiet = MetricProfileEntity(
            metricName = "fuel_type",
            pidHex = 0x51,
            scheduleMode = MODE_INTERVAL,
            pollIntervalMs = 0L,
            isLocked = true,
            totalChangesEver = 0L,
            observedAtCurrentIntervalMs = 60L * 60_000L,
            tripsAtCurrentInterval = 5
        )
        assertNull(MetricOptimizer.computeSuggestion(lockedQuiet))

        val lockedSlowChange = MetricProfileEntity(
            metricName = "ambient_air_temperature",
            pidHex = 0x46,
            scheduleMode = MODE_INTERVAL,
            pollIntervalMs = 0L,
            isLocked = true,
            minChangeIntervalMs = 45_000L,
            totalChangesEver = 12L,
            observedAtCurrentIntervalMs = 60L * 60_000L,
            tripsAtCurrentInterval = 4
        )
        assertNull(MetricOptimizer.computeSuggestion(lockedSlowChange))
    }

    @Test
    fun noiseDeadbandAndCustomIntervalParserWorkDeterministically() {
        // 0.2% or 0.01 deadband suppresses 1-bit jitter
        assertFalse(MetricOptimizer.isDistinctNumericChange(14.20, 14.205))
        assertTrue(MetricOptimizer.isDistinctNumericChange(14.20, 14.25))

        // Custom continuous interval parser in Bottom Sheet
        assertEquals(0L, MetricConfigBottomSheet.parseIntervalInputToMs("Max"))
        assertEquals(0L, MetricConfigBottomSheet.parseIntervalInputToMs("0ms"))
        assertEquals(500L, MetricConfigBottomSheet.parseIntervalInputToMs("0.5s"))
        assertEquals(3_500L, MetricConfigBottomSheet.parseIntervalInputToMs("3.5 s"))
        assertEquals(45_000L, MetricConfigBottomSheet.parseIntervalInputToMs("45s"))
        assertEquals(300_000L, MetricConfigBottomSheet.parseIntervalInputToMs("5m"))
        assertEquals(250L, MetricConfigBottomSheet.parseIntervalInputToMs("250"))
    }
}
