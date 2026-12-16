package games.nullpointer.obdtelemetry.mqtt

import games.nullpointer.obdtelemetry.config.DaemonConfig
import games.nullpointer.obdtelemetry.db.PendingReading
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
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
                metric = "fuel_trim_long_sec_b3",
                valNum = null,
                valStr = "N/A"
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
        assertEquals("fuel_trim_long_sec_b3", third.getString("m"))
        assertEquals("N/A", third.getString("v"))
        assertTrue(third.get("v") is String)
    }

    @Test
    fun buildConnectionTestPayload_andBrokerUriSanitizer() {
        val testPayload = String(BatchPayloadSerializer.buildConnectionTestPayload(1797359900000L))
        val obj = JSONObject(testPayload)
        assertEquals(1797359900000L, obj.getLong("ts"))
        assertEquals("connection_test", obj.getString("val"))

        assertEquals(
            "wss://mqtt.nullpointer.games:443",
            DaemonConfig.buildBrokerUri("wss", "mqtt.nullpointer.games", 443)
        )
        assertEquals(
            "wss://mqtt.nullpointer.games:443",
            DaemonConfig.buildBrokerUri("tcp", "wss://mqtt.nullpointer.games:443/", 1883)
        )
    }
}
