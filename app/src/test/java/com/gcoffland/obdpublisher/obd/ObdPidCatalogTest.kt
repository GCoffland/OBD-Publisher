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
    fun catalogMetadataAndMultiSensorPidDefinitionsExist() {
        assertTrue(ObdPidCatalog.allKnownMode01Pids().size > 100)
        assertEquals("RPM", ObdPidCatalog.unitForMetric("engine_speed", UnitSystem.IMPERIAL))
        assertEquals("mph", ObdPidCatalog.unitForMetric("vehicle_speed", UnitSystem.IMPERIAL))
        assertEquals("km/h", ObdPidCatalog.unitForMetric("vehicle_speed", UnitSystem.METRIC))
        assertTrue(ObdPidCatalog.getItemsForPid(0x6D).map { it.mnemonic }.contains("rail_pressure_a"))
        assertTrue(ObdPidCatalog.getItemsForPid(0x68).map { it.mnemonic }.contains("intake_air_temp_b1s1"))
        // Every Byte-A bitmask mnemonic must map 1:1 to a real catalog item in pids.csv
        for (mnemonic in ObdPidCatalog.BYTE_A_SUPPORT_BITS.keys) {
            org.junit.Assert.assertNotNull(
                "BYTE_A_SUPPORT_BITS key '$mnemonic' missing from pids.csv",
                ObdPidCatalog.getItemByMnemonic(mnemonic)
            )
        }
    }

    @Test
    fun byteASupportBitmask_suppressesUnsupportedBankBAndSensorChannels() {
        // 1. PID 0x6D (Fuel Pressure Control System): full 11-byte ISO-TP frame from an inline-4 engine
        // Byte A = 0x03 (only Bit 0 rail_pressure_cmd_a & Bit 1 rail_pressure_a supported;
        // Bit 2 rail_temp_a = 0, Bits 3..5 Rail B = 0), trailing bytes all 0x00!
        val inline4Pid6D = byteArrayOf(
            0x03,                   // Byte A support mask: only Rail A cmd + actual pressure
            0x01, 0x90.toByte(),    // Rail A cmd = 400 -> 4000 kPa
            0x01, 0xF4.toByte(),    // Rail A actual = 500 -> 5000 kPa
            0x00,                   // Unsupported Rail A temp slot (would decode to -40°C without mask!)
            0x00, 0x00,             // Unsupported Rail B cmd slot (would decode to 0.00 kPa without mask!)
            0x00, 0x00,             // Unsupported Rail B actual slot (would decode to 0.00 kPa without mask!)
            0x00                    // Unsupported Rail B temp slot (would decode to -40°C without mask!)
        )
        val decoded6D = ObdPidCatalog.decodePidPayload(0x6D, inline4Pid6D, UnitSystem.METRIC)
        assertEquals(
            setOf("rail_pressure_cmd_a", "rail_pressure_a"),
            decoded6D.map { it.metric }.toSet()
        )
        assertEquals(4000.0, numericOf(decoded6D, "rail_pressure_cmd_a"), 0.001)
        assertEquals(5000.0, numericOf(decoded6D, "rail_pressure_a"), 0.001)

        // When Byte A = 0x3F (dual-bank V6/V8 supporting all 6 channels), Bank B decodes normally
        val dualBankPid6D = byteArrayOf(
            0x3F,
            0x01, 0x90.toByte(),
            0x01, 0xF4.toByte(),
            115,                    // 75°C
            0x01, 0x95.toByte(),
            0x01, 0xFA.toByte(),
            120                     // 80°C
        )
        val decodedDual6D = ObdPidCatalog.decodePidPayload(0x6D, dualBankPid6D, UnitSystem.METRIC)
        assertEquals(
            setOf(
                "rail_pressure_cmd_a", "rail_pressure_a", "rail_temp_a",
                "rail_pressure_cmd_b", "rail_pressure_b", "rail_temp_b"
            ),
            decodedDual6D.map { it.metric }.toSet()
        )
        assertEquals(80.0, numericOf(decodedDual6D, "rail_temp_b"), 0.001)

        // 2. PID 0x68 (Intake Air Temperature Sensor): full 7-byte frame from inline-4 with only B1S1 (Bit 0 = 0x01)
        val inline4Pid68 = byteArrayOf(
            0x01, // Byte A: only Bank 1 Sensor 1 supported; B1S2..S3 & Bank 2 S1..S3 unsupported!
            65,   // B1S1 = 65 - 40 = 25°C (77°F)
            0, 0, // Unsupported B1S2, B1S3 (zero-padded; would be -40°C / -40°F without Byte A check!)
            0, 0, 0 // Unsupported Bank 2 S1..S3 (zero-padded; would be -40°C / -40°F without Byte A check!)
        )
        val decoded68 = ObdPidCatalog.decodePidPayload(0x68, inline4Pid68, UnitSystem.IMPERIAL)
        assertEquals(listOf("intake_air_temp_b1s1"), decoded68.map { it.metric })
        assertEquals(77.0, numericOf(decoded68, "intake_air_temp_b1s1"), 0.01)

        // 3. PID 0x67 (Engine Coolant Temperature Sensors 1 & 2): Byte A = 0x01 (Sensor 2 unsupported)
        val singleSensorPid67 = byteArrayOf(
            0x01, // Only Sensor 1 (Bit 0) supported
            130.toByte(), // 90°C
            0     // Zero-padded Sensor 2 slot
        )
        val decoded67 = ObdPidCatalog.decodePidPayload(0x67, singleSensorPid67, UnitSystem.METRIC)
        assertEquals(listOf("engine_coolant_temp_1"), decoded67.map { it.metric })
        assertEquals(90.0, numericOf(decoded67, "engine_coolant_temp_1"), 0.001)
    }

    @Test
    fun strictRealDataOnly_truncatedPayloadsAndDeadPidPruning() {
        // Truncated 1-byte reply for 2-byte PID 0x0C -> skipped completely (empty list, no 0 or "N/A")
        val truncatedRpm = ObdPidCatalog.decodePidPayload(0x0C, byteArrayOf(0x21), UnitSystem.IMPERIAL)
        assertTrue(truncatedRpm.isEmpty())

        // Multi-sub-item PID 0x6D with Byte A = 0x07 (all 3 Bank A fields supported) & 6 bytes -> Bank A decoded, Bank B skipped
        val bankAOnly = byteArrayOf(0x07, 0x01, 0x90.toByte(), 0x01, 0xF4.toByte(), 115)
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
