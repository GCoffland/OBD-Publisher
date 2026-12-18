package com.gcoffland.obdpublisher.obd

import com.gcoffland.obdpublisher.db.MetricProfileEntity
import com.gcoffland.obdpublisher.db.MetricProfileEntity.Companion.MODE_DISABLED
import com.gcoffland.obdpublisher.db.MetricProfileEntity.Companion.MODE_INTERVAL
import com.gcoffland.obdpublisher.db.MetricProfileEntity.Companion.MODE_STATIC
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MetricDeadlineSchedulerTest {

    private fun profile(
        name: String,
        pid: Int,
        mode: String = MODE_INTERVAL,
        intervalMs: Long = 0L
    ) = MetricProfileEntity(
        metricName = name,
        pidHex = pid,
        scheduleMode = mode,
        pollIntervalMs = intervalMs
    )

    @Test
    fun deadlineOrdering_timedMetricsFireWithoutStarving_andMaxSpeedPollsContinuously() {
        val catalog = mapOf(
            0x0C to listOf("engine_speed"),                // 0ms Max Speed
            0x0D to listOf("vehicle_speed"),               // 0ms Max Speed
            0x05 to listOf("engine_coolant_temperature"),  // 5,000ms Timed
            0x2F to listOf("fuel_level"),                  // 15,000ms Timed
            0x1C to listOf("obd_type")                     // STATIC (1x per drive)
        )
        val scheduler = MetricDeadlineScheduler(
            supportedMode01Pids = catalog.keys,
            initialUseAtrvForVoltage = false,
            catalogLookup = { pid -> catalog[pid].orEmpty() }
        )

        val profiles = mapOf(
            "engine_speed" to profile("engine_speed", 0x0C, MODE_INTERVAL, 0L),
            "vehicle_speed" to profile("vehicle_speed", 0x0D, MODE_INTERVAL, 0L),
            "engine_coolant_temperature" to profile("engine_coolant_temperature", 0x05, MODE_INTERVAL, 5_000L),
            "fuel_level" to profile("fuel_level", 0x2F, MODE_INTERVAL, 15_000L),
            "obd_type" to profile("obd_type", 0x1C, MODE_STATIC, 0L)
        )

        // At t = 1,000ms (initial connect): due Timed (0x05, 0x2F) & Static (0x1C) run FIRST before Max Speed (0x0C, 0x0D)!
        val pass0 = scheduler.buildNextPass(1_000L, profiles, defaultNewIntervalMs = 0L)
        assertEquals(setOf(0x05, 0x2F, 0x1C), pass0.dueTimedAndStaticPids.toSet())
        assertEquals(listOf(0x0C, 0x0D), pass0.maxSpeedPids)
        assertEquals(5, pass0.orderedPids.size)
        // Timed/Static PIDs appear strictly before Max-Speed PIDs
        assertEquals(pass0.dueTimedAndStaticPids, pass0.orderedPids.subList(0, 3))

        // Commit initial pass at t = 1,000ms
        for (pid in pass0.orderedPids) {
            val metricName = catalog[pid]!!.first()
            scheduler.filterAndCommitPidReadings(
                pid = pid,
                decodedReadings = listOf(DecodedReading(1_000L, pid, metricName, DecodedValue.Numeric(10.0), "")),
                captureTs = 1_000L,
                profiles = profiles,
                defaultNewIntervalMs = 0L
            )
        }

        // At t = 2,500ms: Static (0x1C) is complete and Timed (5s/15s) are not due yet -> ONLY 0ms Max-Speed PIDs run!
        val pass2500 = scheduler.buildNextPass(2_500L, profiles, defaultNewIntervalMs = 0L)
        assertTrue(pass2500.dueTimedAndStaticPids.isEmpty())
        assertEquals(listOf(0x0C, 0x0D), pass2500.orderedPids)

        // At t = 6,000ms (5,000ms elapsed since t = 1,000ms): 0x05 (5s) becomes due and runs ahead of 0x0C & 0x0D!
        val pass6000 = scheduler.buildNextPass(6_000L, profiles, defaultNewIntervalMs = 0L)
        assertEquals(listOf(0x05), pass6000.dueTimedAndStaticPids)
        assertEquals(listOf(0x05, 0x0C, 0x0D), pass6000.orderedPids)

        scheduler.filterAndCommitPidReadings(
            pid = 0x05,
            decodedReadings = listOf(DecodedReading(6_000L, 0x05, "engine_coolant_temperature", DecodedValue.Numeric(88.0), "C")),
            captureTs = 6_000L,
            profiles = profiles,
            defaultNewIntervalMs = 0L
        )

        // At t = 16,000ms: BOTH 0x05 (next due at 11,000ms) and 0x2F (next due at 16,000ms) fire ahead of Max-Speed PIDs,
        // ordered by earliest deadline (0x05 due at 11,000ms before 0x2F due at 16,000ms), while STATIC 0x1C never re-fires!
        val pass16000 = scheduler.buildNextPass(16_000L, profiles, defaultNewIntervalMs = 0L)
        assertEquals(listOf(0x05, 0x2F), pass16000.dueTimedAndStaticPids)
        assertFalse(0x1C in pass16000.orderedPids)
    }

    @Test
    fun sharedHexPid_filtersDisabledAndNonDueSubMetrics_andReactsLiveToScheduleEdits() {
        // Shared multi-metric PID 0x6D with 3 sub-metrics at different schedules:
        // - rail_pressure_a: 0ms (Max Speed)
        // - rail_pressure_cmd_a: 30,000ms (Timed 30s)
        // - rail_temp_a: DISABLED
        val catalog = mapOf(
            0x6D to listOf("rail_pressure_a", "rail_pressure_cmd_a", "rail_temp_a")
        )
        val scheduler = MetricDeadlineScheduler(
            supportedMode01Pids = setOf(0x6D),
            initialUseAtrvForVoltage = false,
            catalogLookup = { pid -> catalog[pid].orEmpty() }
        )

        val profiles = HashMap<String, MetricProfileEntity>().apply {
            put("rail_pressure_a", profile("rail_pressure_a", 0x6D, MODE_INTERVAL, 0L))
            put("rail_pressure_cmd_a", profile("rail_pressure_cmd_a", 0x6D, MODE_INTERVAL, 30_000L))
            put("rail_temp_a", profile("rail_temp_a", 0x6D, MODE_DISABLED, 0L))
        }

        fun frameAt(ts: Long) = listOf(
            DecodedReading(ts, 0x6D, "rail_pressure_a", DecodedValue.Numeric(5000.0), "kPa"),
            DecodedReading(ts, 0x6D, "rail_pressure_cmd_a", DecodedValue.Numeric(4950.0), "kPa"),
            DecodedReading(ts, 0x6D, "rail_temp_a", DecodedValue.Numeric(75.0), "C")
        )

        // Pass 1 at t = 1,000ms: 0ms and 30s are both due on first poll; DISABLED rail_temp_a is filtered out!
        val emitted1000 = scheduler.filterAndCommitPidReadings(0x6D, frameAt(1_000L), 1_000L, profiles, 0L)
        assertEquals(listOf("rail_pressure_a", "rail_pressure_cmd_a"), emitted1000.map { it.metric })

        // Pass 2 at t = 1,200ms: ONLY 0ms rail_pressure_a is emitted; 30s rail_pressure_cmd_a & DISABLED rail_temp_a are suppressed!
        val emitted1200 = scheduler.filterAndCommitPidReadings(0x6D, frameAt(1_200L), 1_200L, profiles, 0L)
        assertEquals(listOf("rail_pressure_a"), emitted1200.map { it.metric })

        // Pass 3 at t = 31,000ms (30s elapsed): BOTH rail_pressure_a and rail_pressure_cmd_a emit; rail_temp_a still suppressed!
        val emitted31000 = scheduler.filterAndCommitPidReadings(0x6D, frameAt(31_000L), 31_000L, profiles, 0L)
        assertEquals(listOf("rail_pressure_a", "rail_pressure_cmd_a"), emitted31000.map { it.metric })

        // Live schedule update in Data tab: user enables rail_temp_a at 5s -> takes effect immediately on next poll!
        profiles["rail_temp_a"] = profile("rail_temp_a", 0x6D, MODE_INTERVAL, 5_000L)
        val emitted31500 = scheduler.filterAndCommitPidReadings(0x6D, frameAt(31_500L), 31_500L, profiles, 0L)
        assertEquals(listOf("rail_pressure_a", "rail_temp_a"), emitted31500.map { it.metric })
    }
}
