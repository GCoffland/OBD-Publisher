package com.gcoffland.obdpublisher.obd

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ObdPidCatalogTest {

    private fun numericOf(readings: List<DecodedReading>, metric: String): Double {
        val reading = readings.first { it.metric == metric }
        return (reading.value as DecodedValue.Numeric).value
    }

    @Test
    fun decodeEngineRpm_010C() {
        // 0x219A = 8602 -> 8602 / 4 = 2150.5 RPM
        val payload = byteArrayOf(0x21, 0x9A.toByte())
        val readings = ObdPidCatalog.decodePidPayload(0x0C, payload, UnitSystem.IMPERIAL, 1000L)
        assertEquals(1, readings.size)
        assertEquals("engine_speed", readings[0].metric)
        assertEquals(2150.5, numericOf(readings, "engine_speed"), 0.0001)
    }

    @Test
    fun decodeVehicleSpeed_010D_metricAndImperial() {
        // 100 km/h -> Metric: 100.0 km/h, Imperial: 100 * 1000 / 1609 = 62.1504 mph
        val payload = byteArrayOf(100.toByte())
        val metric = ObdPidCatalog.decodePidPayload(0x0D, payload, UnitSystem.METRIC)
        val imperial = ObdPidCatalog.decodePidPayload(0x0D, payload, UnitSystem.IMPERIAL)

        assertEquals("vehicle_speed", imperial[0].metric)
        assertEquals(100.0, numericOf(metric, "vehicle_speed"), 0.0001)
        assertEquals(62.1504, numericOf(imperial, "vehicle_speed"), 0.001)
    }

    @Test
    fun decodeCoolantAndCatalystTemps_metricAndImperial() {
        // PID 0x05: raw 130 -> 90 °C / 194 °F
        val coolantPayload = byteArrayOf(130.toByte())
        val coolantMetric = ObdPidCatalog.decodePidPayload(0x05, coolantPayload, UnitSystem.METRIC)
        val coolantImperial = ObdPidCatalog.decodePidPayload(0x05, coolantPayload, UnitSystem.IMPERIAL)

        assertEquals(90.0, numericOf(coolantMetric, "engine_coolant_temperature"), 0.0001)
        assertEquals(194.0, numericOf(coolantImperial, "engine_coolant_temperature"), 0.0001)

        // PID 0x3C (cat_temperature_b1s1): raw 0x1900 (6400) -> 600.0 °C / 1112.0 °F
        val catPayload = byteArrayOf(0x19, 0x00)
        val catMetric = ObdPidCatalog.decodePidPayload(0x3C, catPayload, UnitSystem.METRIC)
        val catImperial = ObdPidCatalog.decodePidPayload(0x3C, catPayload, UnitSystem.IMPERIAL)

        assertEquals(600.0, numericOf(catMetric, "cat_temperature_b1s1"), 0.0001)
        assertEquals(1112.0, numericOf(catImperial, "cat_temperature_b1s1"), 0.0001)
    }

    @Test
    fun decodeFuelLevel_RailPressure_FuelTrims_EcuVoltage_Distance() {
        // PID 0x2F (fuel_level): raw 255 -> 100.0%, raw 128 -> 50.1961%
        assertEquals(
            100.0,
            numericOf(
                ObdPidCatalog.decodePidPayload(0x2F, byteArrayOf(0xFF.toByte()), UnitSystem.IMPERIAL),
                "fuel_level"
            ),
            0.0001
        )
        assertEquals(
            50.1961,
            numericOf(
                ObdPidCatalog.decodePidPayload(0x2F, byteArrayOf(0x80.toByte()), UnitSystem.IMPERIAL),
                "fuel_level"
            ),
            0.001
        )

        // PID 0x23 (fuel_pressure_wr): raw 500 (0x01F4) -> 5000.0 kPa Metric, 725.2 PSI Imperial
        val rail23Payload = byteArrayOf(0x01, 0xF4.toByte())
        assertEquals(
            5000.0,
            numericOf(ObdPidCatalog.decodePidPayload(0x23, rail23Payload, UnitSystem.METRIC), "fuel_pressure_wr"),
            0.001
        )
        assertEquals(
            725.2,
            numericOf(ObdPidCatalog.decodePidPayload(0x23, rail23Payload, UnitSystem.IMPERIAL), "fuel_pressure_wr"),
            0.001
        )

        // PID 0x6D (rail_pressure_cmd_a at ofs=1..2, rail_pressure_a at ofs=3..4)
        // flags=0x03, cmd=400 (0x0190), actual=500 (0x01F4), temp=115 (75C)
        val rail6DPayload = byteArrayOf(0x03, 0x01, 0x90.toByte(), 0x01, 0xF4.toByte(), 115)
        assertEquals(
            5000.0,
            numericOf(ObdPidCatalog.decodePidPayload(0x6D, rail6DPayload, UnitSystem.METRIC), "rail_pressure_a"),
            0.001
        )
        assertEquals(
            725.2,
            numericOf(ObdPidCatalog.decodePidPayload(0x6D, rail6DPayload, UnitSystem.IMPERIAL), "rail_pressure_a"),
            0.001
        )
        assertEquals(
            580.16,
            numericOf(ObdPidCatalog.decodePidPayload(0x6D, rail6DPayload, UnitSystem.IMPERIAL), "rail_pressure_cmd_a"),
            0.001
        )

        // PID 0x06 & 0x07 (fuel_trim_short_b1, fuel_trim_long_b1): raw 124 -> -3.125%, raw 136 -> +6.25%
        assertEquals(
            -3.125,
            numericOf(
                ObdPidCatalog.decodePidPayload(0x06, byteArrayOf(124), UnitSystem.IMPERIAL),
                "fuel_trim_short_b1"
            ),
            0.0001
        )
        assertEquals(
            6.25,
            numericOf(
                ObdPidCatalog.decodePidPayload(0x07, byteArrayOf(136.toByte()), UnitSystem.IMPERIAL),
                "fuel_trim_long_b1"
            ),
            0.0001
        )

        // PID 0x42 (ecu_voltage): raw 14220 (0x378C) -> 14.22 V
        assertEquals(
            14.22,
            numericOf(
                ObdPidCatalog.decodePidPayload(0x42, byteArrayOf(0x37, 0x8C.toByte()), UnitSystem.IMPERIAL),
                "ecu_voltage"
            ),
            0.0001
        )

        // PID 0x31 (distance_since_ecu_reset): raw 1609 (0x0649) -> 1609 km Metric, 1000.0 miles Imperial
        assertEquals(
            1000.0,
            numericOf(
                ObdPidCatalog.decodePidPayload(0x31, byteArrayOf(0x06, 0x49), UnitSystem.IMPERIAL),
                "distance_since_ecu_reset"
            ),
            0.0001
        )
    }

    @Test
    fun classify3TierPollingCorrectly() {
        assertEquals(PollTier.STATIC, ObdPidCatalog.classifyPidTier(0x1C)) // obd_type
        assertEquals(PollTier.STATIC, ObdPidCatalog.classifyPidTier(0x51)) // fuel_type
        assertEquals(PollTier.FAST, ObdPidCatalog.classifyPidTier(0x0C))   // engine_speed
        assertEquals(PollTier.FAST, ObdPidCatalog.classifyPidTier(0x0D))   // vehicle_speed
        assertEquals(PollTier.FAST, ObdPidCatalog.classifyPidTier(0x23))   // rail_pressure_a
        assertEquals(PollTier.FAST, ObdPidCatalog.classifyPidTier(0x6D))   // rail_pressure_cmd_a / rail_pressure_a
        assertEquals(PollTier.SLOW, ObdPidCatalog.classifyPidTier(0x05))   // engine_coolant_temperature
        assertEquals(PollTier.SLOW, ObdPidCatalog.classifyPidTier(0x2F))   // fuel_level
        assertEquals(PollTier.SLOW, ObdPidCatalog.classifyPidTier(0x3C))   // cat_temperature_b1s1
        assertEquals(PollTier.SLOW, ObdPidCatalog.classifyPidTier(0x42))   // ecu_voltage
        assertTrue(ObdPidCatalog.allKnownMode01Pids().size > 100)
    }

    @Test
    fun strictRealDataOnly_truncatedPayloadsAndDeadPidPruning() {
        // Truncated 1-byte reply for 2-byte PID 0x0C -> skipped completely (empty list, no 0 or "N/A")
        val truncatedRpm = ObdPidCatalog.decodePidPayload(0x0C, byteArrayOf(0x21), UnitSystem.IMPERIAL)
        assertTrue(truncatedRpm.isEmpty())

        // Multi-sub-item PID 0x6D with only Bank A bytes (6 bytes) -> Bank A decoded, Bank B skipped (no "N/A")
        val bankAOnly = byteArrayOf(0x03, 0x01, 0x90.toByte(), 0x01, 0xF4.toByte(), 115)
        val decoded6D = ObdPidCatalog.decodePidPayload(0x6D, bankAOnly, UnitSystem.IMPERIAL)
        assertEquals(setOf("rail_pressure_cmd_a", "rail_pressure_a", "rail_temp_a"), decoded6D.map { it.metric }.toSet())

        // PidPruneTracker: prunes dead PID 0x42 after 3 consecutive NO DATA / ? strikes while bus is alive
        val tracker = PidPruneTracker(maxConsecutiveStrikes = 3)
        org.junit.Assert.assertFalse(tracker.recordDeadReply(0x42, "NO DATA"))
        tracker.recordValidReply(0x0C) // Other PID succeeds -> bus is alive
        org.junit.Assert.assertFalse(tracker.recordDeadReply(0x42, "?"))
        tracker.recordValidReply(0x0C)
        assertTrue(tracker.recordDeadReply(0x42, "NO DATA")) // 3rd consecutive failure -> pruned!
        assertTrue(tracker.isPruned(0x42))

        // Valid reply in between resets consecutive strike counter
        org.junit.Assert.assertFalse(tracker.recordDeadReply(0x2F, "NO DATA"))
        tracker.recordValidReply(0x0C)
        org.junit.Assert.assertFalse(tracker.recordDeadReply(0x2F, "NO DATA"))
        tracker.recordValidReply(0x2F) // Recovered! Counter resets to 0
        org.junit.Assert.assertFalse(tracker.recordDeadReply(0x2F, "NO DATA"))
        org.junit.Assert.assertFalse(tracker.isPruned(0x2F))
    }
}
