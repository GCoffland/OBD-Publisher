package com.gcoffland.obdpublisher.mqtt

import com.gcoffland.obdpublisher.db.PendingReading
import org.json.JSONArray
import org.json.JSONObject
import java.nio.charset.StandardCharsets

/**
 * Serializes PendingReading chunks into the backend wire contract JSON array:
 * [
 *   {"ts": 1797359824551, "m": "engine_speed", "v": 2150.5},
 *   {"ts": 1797359824568, "m": "vehicle_speed", "v": 64}
 * ]
 * Never emits null, empty, or "N/A" placeholder values.
 */
object BatchPayloadSerializer {

    fun serializeToJsonString(readings: List<PendingReading>): String {
        val array = JSONArray()
        for (row in readings) {
            if (row.metric.isBlank()) continue
            val num = row.valNum
            val str = row.valStr?.trim()

            val obj = JSONObject()
            obj.put("ts", row.tsMs)
            obj.put("m", row.metric)

            if (num != null && num.isFinite()) {
                if (num % 1.0 == 0.0 && num >= Long.MIN_VALUE.toDouble() && num <= Long.MAX_VALUE.toDouble()) {
                    obj.put("v", num.toLong())
                } else {
                    obj.put("v", num)
                }
                array.put(obj)
            } else if (!str.isNullOrEmpty() && !str.equals("N/A", ignoreCase = true)) {
                obj.put("v", str)
                array.put(obj)
            }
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
