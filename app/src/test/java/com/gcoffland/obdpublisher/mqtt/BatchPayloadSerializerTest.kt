package com.gcoffland.obdpublisher.mqtt

import com.gcoffland.obdpublisher.config.DaemonConfig
import com.gcoffland.obdpublisher.db.PendingReading
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BatchPayloadSerializerTest {

    @Test
    fun serializeBatch_numericAndStringValuesMatchWireContract() {
        val rows = listOf(
            PendingReading(
                id = 1L,
                tsMs = 1797359824551L,
                metric = "engine_speed",
                valNum = 2150.5,
                valStr = null
            ),
            PendingReading(
                id = 2L,
                tsMs = 1797359824568L,
                metric = "vehicle_speed",
                valNum = 64.0,
                valStr = null
            ),
            PendingReading(
                id = 3L,
                tsMs = 1797359824585L,
                metric = "obd_standard",
                valNum = null,
                valStr = "OBD-II"
            ),
            // Placeholder/empty rows must NEVER be emitted into MQTT JSON
            PendingReading(
                id = 4L,
                tsMs = 1797359824590L,
                metric = "fuel_trim_long_sec_b3",
                valNum = null,
                valStr = "N/A"
            ),
            PendingReading(
                id = 5L,
                tsMs = 1797359824595L,
                metric = "missing_metric",
                valNum = null,
                valStr = null
            )
        )

        val jsonText = BatchPayloadSerializer.serializeToJsonString(rows)
        val parsed = JSONArray(jsonText)
        assertEquals(3, parsed.length())

        val first = parsed.getJSONObject(0)
        assertEquals(1797359824551L, first.getLong("ts"))
        assertEquals("engine_speed", first.getString("m"))
        assertEquals(2150.5, first.getDouble("v"), 0.0001)
        assertTrue(first.get("v") is Number)

        val second = parsed.getJSONObject(1)
        assertEquals(1797359824568L, second.getLong("ts"))
        assertEquals("vehicle_speed", second.getString("m"))
        assertEquals(64L, second.getLong("v"))
        assertTrue(second.get("v") is Number)

        val third = parsed.getJSONObject(2)
        assertEquals(1797359824585L, third.getLong("ts"))
        assertEquals("obd_standard", third.getString("m"))
        assertEquals("OBD-II", third.getString("v"))
        assertTrue(third.get("v") is String)
    }

    @Test
    fun neutralDefaults_andBrokerUriSanitizer() {
        val defaults = DaemonConfig()
        assertEquals("tcp", defaults.mqttProtocol)
        assertEquals(1883, defaults.mqttPort)
        assertEquals("", defaults.mqttHost)
        assertEquals("", defaults.mqttTopicPrefix)
        assertFalse(defaults.mtlsEnabled)
        assertEquals("", defaults.buildBrokerUri())
        assertEquals("batch", defaults.batchTopic())
        assertEquals("test", defaults.testTopic())

        val configured = defaults.copy(
            mqttProtocol = "wss",
            mqttHost = "mqtt.example.com",
            mqttPort = 443,
            mqttTopicPrefix = "vehicle/obd/"
        )
        assertEquals("wss://mqtt.example.com:443", configured.buildBrokerUri())
        assertEquals("vehicle/obd/batch", configured.batchTopic())
        assertEquals("vehicle/obd/test", configured.testTopic())

        val testPayload = String(BatchPayloadSerializer.buildConnectionTestPayload(1797359900000L))
        val obj = JSONObject(testPayload)
        assertEquals(1797359900000L, obj.getLong("ts"))
        assertEquals("connection_test", obj.getString("val"))

        assertEquals(
            "wss://mqtt.example.com:443",
            DaemonConfig.buildBrokerUri("tcp", "wss://mqtt.example.com:443/", 1883)
        )
    }
}
