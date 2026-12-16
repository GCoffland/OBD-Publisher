package com.gcoffland.obdpublisher.obd

import java.io.BufferedReader
import java.io.InputStream
import java.io.InputStreamReader
import java.math.BigDecimal
import java.math.RoundingMode
import java.nio.charset.StandardCharsets

enum class UnitSystem {
    METRIC,
    IMPERIAL
}

enum class PollTier {
    STATIC,
    FAST,
    SLOW
}

sealed class DecodedValue {
    data class Numeric(val value: Double) : DecodedValue()
    data class Text(val value: String) : DecodedValue()
}

data class DecodedReading(
    val timestampMs: Long,
    val pid: Int,
    val metric: String,
    val value: DecodedValue,
    val unit: String
)

sealed class PidConversion(val unit: String) {
    abstract fun convert(raw: Long): DecodedValue?

    class Linear(
        val factor: Int,
        val divider: Int,
        val offset: Int,
        val physOffset: Int,
        unit: String
    ) : PidConversion(unit) {
        override fun convert(raw: Long): DecodedValue? {
            if (divider == 0) return null
            val exact = ((raw + offset).toDouble() * factor.toDouble() / divider.toDouble()) + physOffset.toDouble()
            if (!exact.isFinite()) return null
            val rounded = BigDecimal.valueOf(exact)
                .setScale(4, RoundingMode.HALF_UP)
                .stripTrailingZeros()
                .toDouble()
            return DecodedValue.Numeric(rounded)
        }
    }

    class RawInteger(unit: String = "") : PidConversion(unit) {
        override fun convert(raw: Long): DecodedValue = DecodedValue.Numeric(raw.toDouble())
    }

    class Ascii : PidConversion("") {
        override fun convert(raw: Long): DecodedValue? = null
    }
}

data class ObdDataItemDef(
    val pid: Int,
    val byteOffset: Int,
    val byteLength: Int,
    val bitOffset: Int,
    val bitLength: Int,
    val bitMask: Long,
    val formulaId: String,
    val format: String,
    val mnemonic: String,
    val label: String,
    val metricConversion: PidConversion,
    val imperialConversion: PidConversion
) {
    fun decode(payload: ByteArray, unitSystem: UnitSystem): Pair<DecodedValue, String>? {
        val cnv = if (unitSystem == UnitSystem.IMPERIAL) imperialConversion else metricConversion
        if (cnv is PidConversion.Ascii) {
            if (byteOffset < 0 || byteOffset >= payload.size) return null
            val len = if (byteLength <= 0) (payload.size - byteOffset) else (payload.size - byteOffset).coerceAtMost(byteLength)
            if (byteLength > 0 && byteOffset + byteLength > payload.size) return null
            val text = String(payload, byteOffset, len, StandardCharsets.US_ASCII)
                .trim { it <= ' ' || it == '\u0000' }
            if (text.isEmpty() || text.equals("N/A", ignoreCase = true)) return null
            return DecodedValue.Text(text) to cnv.unit
        }

        val effectiveLen = if (byteLength == 0) (payload.size - byteOffset) else byteLength
        if (effectiveLen <= 0 || byteOffset < 0 || byteOffset + effectiveLen > payload.size) {
            return null
        }

        var raw = 0L
        for (i in byteOffset until (byteOffset + effectiveLen)) {
            raw = (raw shl 8) or (payload[i].toLong() and 0xFFL)
        }
        raw = raw ushr bitOffset
        val widthMask = when {
            bitLength >= 64 -> -1L
            bitLength <= 0 -> 0L
            else -> (1L shl bitLength) - 1L
        }
        raw = (raw and widthMask) and bitMask
        val converted = cnv.convert(raw) ?: return null
        return converted to cnv.unit
    }
}

/**
 * Loads the complete SAE J1979 Mode 01 PID catalog and Metric/Imperial conversions
 * referenced from fr3ts0n/AndrOBD (pids.csv & conversions.csv) for 100% snake_case
 * metric name and formula compatibility.
 */
object ObdPidCatalog {

    val STATIC_TIER_MNEMONICS: Set<String> = setOf(
        "obd_type",
        "fuel_type",
        "number_oxygen_sensors",
        "map_oxygen_sensors_present",
        "obd_requirements",
        "ethanol_fuel_percentage"
    )

    val FAST_TIER_MNEMONICS: Set<String> = setOf(
        "engine_speed",
        "vehicle_speed",
        "engine_load",
        "engine_load_calculated",
        "throttle_position",
        "throttle_position_rel",
        "throttle_position_abs",
        "throttle_position_abs_b",
        "throttle_position_d",
        "throttle_position_e",
        "commanded_throttle_position",
        "mass_airflow",
        "intake_manifold_pressure",
        "ignition_timing_advance_cyl1",
        "fuel_pressure",
        "fuel_pressure_rel",
        "fuel_pressure_wr",
        "rail_pressure_a",
        "rail_pressure_cmd_a",
        "fuel_trim_short_b1",
        "fuel_trim_long_b1",
        "o2_wr_lambda_s1",
        "o2_wr_lambda_b1s1"
    )

    private val mode01ByPid: Map<Int, List<ObdDataItemDef>> by lazy { loadCatalog() }
    private val byMnemonic: Map<String, ObdDataItemDef> by lazy {
        mode01ByPid.values.flatten().associateBy { it.mnemonic }
    }

    fun getItemsForPid(pid: Int): List<ObdDataItemDef> = mode01ByPid[pid].orEmpty()

    fun getItemByMnemonic(mnemonic: String): ObdDataItemDef? = byMnemonic[mnemonic]

    fun allKnownMode01Pids(): Set<Int> = mode01ByPid.keys

    fun describePidMetrics(pid: Int): String {
        val names = getItemsForPid(pid).map { it.mnemonic }
        return if (names.isEmpty()) String.format("pid_%02x", pid) else names.joinToString(", ")
    }

    fun classifyPidTier(pid: Int): PollTier {
        val items = getItemsForPid(pid)
        if (items.isEmpty()) return PollTier.SLOW
        if (items.any { it.mnemonic in FAST_TIER_MNEMONICS }) return PollTier.FAST
        if (items.all { it.mnemonic in STATIC_TIER_MNEMONICS }) return PollTier.STATIC
        return PollTier.SLOW
    }

    fun decodePidPayload(
        pid: Int,
        payload: ByteArray,
        unitSystem: UnitSystem,
        timestampMs: Long = System.currentTimeMillis()
    ): List<DecodedReading> {
        if (payload.isEmpty()) return emptyList()
        val defs = mode01ByPid[pid]
        if (defs.isNullOrEmpty()) {
            var raw = 0L
            val count = minOf(payload.size, 4)
            for (i in 0 until count) {
                raw = (raw shl 8) or (payload[i].toLong() and 0xFFL)
            }
            return listOf(
                DecodedReading(
                    timestampMs = timestampMs,
                    pid = pid,
                    metric = String.format("pid_%02x", pid),
                    value = DecodedValue.Numeric(raw.toDouble()),
                    unit = ""
                )
            )
        }

        val out = ArrayList<DecodedReading>(defs.size)
        for (def in defs) {
            val decoded = def.decode(payload, unitSystem) ?: continue
            out.add(
                DecodedReading(
                    timestampMs = timestampMs,
                    pid = pid,
                    metric = def.mnemonic,
                    value = decoded.first,
                    unit = decoded.second
                )
            )
        }
        return out
    }

    private fun openResource(path: String): InputStream {
        return ObdPidCatalog::class.java.classLoader?.getResourceAsStream(path)
            ?: ObdPidCatalog::class.java.getResourceAsStream("/$path")
            ?: throw IllegalStateException("Missing classpath resource: $path")
    }

    private fun loadConversions(): Map<String, Pair<PidConversion, PidConversion>> {
        val result = HashMap<String, Pair<PidConversion, PidConversion>>()
        val defaultInt = PidConversion.RawInteger()
        result["DEFAULT"] = defaultInt to defaultInt

        openResource("obd/conversions.csv").use { stream ->
            BufferedReader(InputStreamReader(stream, StandardCharsets.UTF_8)).useLines { lines ->
                lines.drop(1).forEach { rawLine ->
                    if (rawLine.isBlank() || rawLine.startsWith("#")) return@forEach
                    val clean = rawLine.replace("\"", "")
                    val cols = clean.split('\t')
                    if (cols.size < 9) return@forEach

                    val id = cols[0].trim()
                    val type = cols[1].trim()
                    val system = cols[3].trim()
                    val factor = cols[4].trim().toIntOrNull() ?: 1
                    val divider = cols[5].trim().toIntOrNull() ?: 1
                    val offset = cols[6].trim().toIntOrNull() ?: 0
                    val physOffset = cols[7].trim().toIntOrNull() ?: 0
                    val unit = cols[8].trim()

                    val cnv: PidConversion = when (type) {
                        "LINEAR" -> PidConversion.Linear(factor, divider, offset, physOffset, unit)
                        "ASCII" -> PidConversion.Ascii()
                        else -> PidConversion.RawInteger(unit)
                    }

                    val existing = result[id]
                    if (existing == null) {
                        result[id] = cnv to cnv
                    } else {
                        result[id] = when (system) {
                            "METRIC" -> cnv to existing.second
                            "IMPERIAL" -> existing.first to cnv
                            else -> existing
                        }
                    }
                }
            }
        }
        return result
    }

    private fun loadCatalog(): Map<Int, List<ObdDataItemDef>> {
        val conversions = loadConversions()
        val defaultPair = PidConversion.RawInteger() to PidConversion.RawInteger()
        val grouped = LinkedHashMap<Int, MutableList<ObdDataItemDef>>()

        openResource("obd/pids.csv").use { stream ->
            BufferedReader(InputStreamReader(stream, StandardCharsets.UTF_8)).useLines { lines ->
                lines.drop(1).forEach { rawLine ->
                    if (rawLine.isBlank() || rawLine.startsWith("#")) return@forEach
                    val clean = rawLine.replace("\"", "")
                    val cols = clean.split('\t')
                    if (cols.size < 14) return@forEach

                    val services = cols[0].split(',').map { it.trim() }
                    val isMode01 = services.any { svc ->
                        runCatching { Integer.decode(svc) == 0x01 }.getOrDefault(false)
                    }
                    if (!isMode01) return@forEach

                    val pid = runCatching { Integer.decode(cols[1].trim()) }.getOrNull() ?: return@forEach
                    val ofs = cols[2].trim().toIntOrNull() ?: 0
                    val len = cols[3].trim().toIntOrNull() ?: 1
                    val bitOfs = cols[4].trim().toIntOrNull() ?: 0
                    val bitLen = cols[5].trim().toIntOrNull() ?: (len * 8)
                    val bitMask = parseUnsignedHexOrDec(cols[6].trim())
                    val formulaId = cols[7].trim()
                    val fmt = cols[8].trim()
                    val mnemonic = cols[12].trim()
                    val label = cols[13].trim()
                    if (mnemonic.isEmpty()) return@forEach

                    val cnvPair = conversions[formulaId] ?: defaultPair
                    val item = ObdDataItemDef(
                        pid = pid,
                        byteOffset = ofs,
                        byteLength = len,
                        bitOffset = bitOfs,
                        bitLength = bitLen,
                        bitMask = bitMask,
                        formulaId = formulaId,
                        format = fmt,
                        mnemonic = mnemonic,
                        label = label,
                        metricConversion = cnvPair.first,
                        imperialConversion = cnvPair.second
                    )
                    grouped.getOrPut(pid) { ArrayList() }.add(item)
                }
            }
        }
        return grouped
    }

    private fun parseUnsignedHexOrDec(raw: String): Long {
        val clean = raw.trim()
        return if (clean.startsWith("0x", ignoreCase = true)) {
            java.lang.Long.parseUnsignedLong(clean.substring(2), 16)
        } else {
            clean.toLongOrNull() ?: -1L
        }
    }
}
