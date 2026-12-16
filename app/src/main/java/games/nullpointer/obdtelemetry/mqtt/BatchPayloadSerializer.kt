package games.nullpointer.obdtelemetry.mqtt

import games.nullpointer.obdtelemetry.db.PendingReading
import org.json.JSONArray
import org.json.JSONObject
import java.nio.charset.StandardCharsets

/**
 * Serializes PendingReading chunks into the exact backend wire contract JSON array:
 * [
 *   {"ts": 1797359824551, "m": "engine_speed", "v": 2150.5},
 *   {"ts": 1797359824585, "m": "fuel_trim_long_sec_b3", "v": "N/A"}
 * ]
 */
object BatchPayloadSerializer {

    fun serializeToJsonString(readings: List<PendingReading>): String {
        val array = JSONArray()
        for (row in readings) {
            val obj = JSONObject()
            obj.put("ts", row.tsMs)
            obj.put("m", row.metric)
            val num = row.valNum
            if (num != null && num.isFinite()) {
                if (num % 1.0 == 0.0 && num >= Long.MIN_VALUE.toDouble() && num <= Long.MAX_VALUE.toDouble()) {
                    obj.put("v", num.toLong())
                } else {
                    obj.put("v", num)
                }
            } else {
                obj.put("v", row.valStr ?: "N/A")
            }
            array.put(obj)
        }
        return array.toString()
    }

    fun serializeToBytes(readings: List<PendingReading>): ByteArray {
        return serializeToJsonString(readings).toByteArray(StandardCharsets.UTF_8)
    }

    fun buildConnectionTestPayload(nowMs: Long = System.currentTimeMillis()): ByteArray {
        val obj = JSONObject()
        obj.put("ts", nowMs)
        obj.put("val", "connection_test")
        return obj.toString().toByteArray(StandardCharsets.UTF_8)
    }
}
