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
    val imperialConversion: PidConversion,
    val supportBitInByteA: Int? = null
) {
    fun isSupportedByFrameHeader(payload: ByteArray): Boolean {
        val bit = supportBitInByteA ?: return true
        if (payload.isEmpty()) return false
        val byteAMask = payload[0].toInt() and 0xFF
        return (byteAMask and (1 shl bit)) != 0
    }

    fun decode(payload: ByteArray, unitSystem: UnitSystem): Pair<DecodedValue, String>? {
        if (!isSupportedByFrameHeader(payload)) {
            return null
        }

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
 * metric name and formula compatibility, including SAE J1979 Byte-A hardware-support
 * bitmask validation on multi-sensor PIDs (0x66..0x7C, 0x83..0x9C).
 */
object ObdPidCatalog {

    /**
     * SAE J1979 Mode 01 multi-sensor PIDs where Byte A (payload[0], offset 0) is a
     * hardware-support bitmask (LSB bit 0 = first channel, bit 1 = second channel, ...).
     * Checking these bits prevents emitting phantom 0.00 / -40.00 values for physically
     * absent Bank 2 / Rail B / Secondary sensors on inline-4 and single-bank engines.
     */
    val BYTE_A_SUPPORT_BITS: Map<String, Int> = mapOf(
        // 0x66: Mass air flow sensor A & B
        "airmass_maf_a" to 0,
        "airmass_maf_b" to 1,
        // 0x67: Engine coolant temperature sensors 1 & 2
        "engine_coolant_temp_1" to 0,
        "engine_coolant_temp_2" to 1,
        // 0x68: Intake air temperature sensors (Bank 1 S1..S3, Bank 2 S1..S3)
        "intake_air_temp_b1s1" to 0,
        "intake_air_temp_b1s2" to 1,
        "intake_air_temp_b1s3" to 2,
        "intake_air_temp_b2s1" to 3,
        "intake_air_temp_b2s2" to 4,
        "intake_air_temp_b2s3" to 5,
        // 0x69: Commanded EGR and EGR Error (A & B)
        "egr_a_dutycycle" to 0,
        "egr_a_position" to 1,
        "egr_a_error" to 2,
        "egr_b_dutycycle" to 3,
        "egr_b_position" to 4,
        "egr_b_error" to 5,
        // 0x6A: Commanded Diesel intake air flow control & position (A & B)
        "intake_air_control_a" to 0,
        "intake_air_position_a" to 1,
        "intake_air_control_b" to 2,
        "intake_air_position_b" to 3,
        // 0x6B: Exhaust gas recirculation temperature (Bank 1 S1/S2, Bank 2 S1/S2)
        "egr_temp_a" to 0,
        "egr_temp_c" to 1,
        "egr_temp_b" to 2,
        "egr_temp_d" to 3,
        // 0x6C: Commanded throttle actuator control & relative position (A & B)
        "throttle_control_a" to 0,
        "throttle_position_a" to 1,
        "throttle_control_b" to 2,
        "throttle_position_b" to 3,
        // 0x6D: Fuel pressure control system (Rail A & Rail B)
        "rail_pressure_cmd_a" to 0,
        "rail_pressure_a" to 1,
        "rail_temp_a" to 2,
        "rail_pressure_cmd_b" to 3,
        "rail_pressure_b" to 4,
        "rail_temp_b" to 5,
        // 0x6E: Injection pressure control system (A & B)
        "inject_pressure_cmd_a" to 0,
        "inject_pressure_a" to 1,
        "inject_pressure_cmd_b" to 2,
        "inject_pressure_b" to 3,
        // 0x6F: Turbocharger compressor inlet pressure (A & B)
        "charger_pressure_inlet_a" to 0,
        "charger_pressure_inlet_b" to 1,
        // 0x70: Boost pressure control (A & B)
        "boost_pressure_cmd_a" to 0,
        "boost_pressure_a" to 1,
        "boost_status_a" to 2,
        "boost_pressure_cmd_b" to 3,
        "boost_pressure_b" to 4,
        "boost_status_b" to 5,
        // 0x71: Variable Geometry Turbo (VGT) control (A & B)
        "vtg_position_cmd_a" to 0,
        "vtg_position_a" to 1,
        "vtg_status_a" to 2,
        "vtg_position_cmd_b" to 3,
        "vtg_position_b" to 4,
        "vtg_status_b" to 5,
        // 0x72: Wastegate control (A & B)
        "wastegate_position_cmd_a" to 0,
        "wastegate_position_a" to 1,
        "wastegate_position_cmd_b" to 2,
        "wastegate_position_b" to 3,
        // 0x73: Exhaust pressure (Bank 1 & Bank 2)
        "exhaust_pressure_b1" to 0,
        "exhaust_pressure_b2" to 1,
        // 0x74: Turbocharger RPM (A & B)
        "rpm_charger_a" to 0,
        "rpm_charger_b" to 1,
        // 0x75: Turbocharger A temperature
        "temp_charger_a_compressor_in" to 0,
        "temp_charger_a_compressor_out" to 1,
        "temp_charger_a_turbine_in" to 2,
        "temp_charger_a_turbine_out" to 3,
        // 0x76: Turbocharger B temperature
        "temp_charger_b_compressor_in" to 0,
        "temp_charger_b_compressor_out" to 1,
        "temp_charger_b_turbine_in" to 2,
        "temp_charger_b_turbine_out" to 3,
        // 0x77: Charge air cooler temperature (Bank 1 & Bank 2)
        "charge_air_temp_b1s1" to 0,
        "charge_air_temp_b1s2" to 1,
        "charge_air_temp_b2s1" to 2,
        "charge_air_temp_b2s2" to 3,
        // 0x78: Exhaust Gas Temperature Bank 1 (S1..S4)
        "exhaust_temperature_b1s1" to 0,
        "exhaust_temperature_b1s2" to 1,
        "exhaust_temperature_b1s3" to 2,
        "exhaust_temperature_b1s4" to 3,
        // 0x79: Exhaust Gas Temperature Bank 2 (S1..S4)
        "exhaust_temperature_b2s1" to 0,
        "exhaust_temperature_b2s2" to 1,
        "exhaust_temperature_b2s3" to 2,
        "exhaust_temperature_b2s4" to 3,
        // 0x7A: Diesel Particulate Filter Bank 1
        "dpf_b1_pressure_delta" to 0,
        "dpf_b1_pressure_in" to 1,
        "dpf_b1_pressure_out" to 2,
        // 0x7B: Diesel Particulate Filter Bank 2
        "dpf_b2_pressure_delta" to 0,
        "dpf_b2_pressure_in" to 1,
        "dpf_b2_pressure_out" to 2,
        // 0x7C: Diesel Particulate Filter temperature (Bank 1 & Bank 2)
        "dpf_b1_temperature_in" to 0,
        "dpf_b1_temperature_out" to 1,
        "dpf_b2_temperature_in" to 2,
        "dpf_b2_temperature_out" to 3,
        // 0x83: NOx sensor concentration (B1S1..B2S2)
        "ppm_nox_b1s1" to 0,
        "ppm_nox_b1s2" to 1,
        "ppm_nox_b2s1" to 2,
        "ppm_nox_b2s2" to 3,
        // 0x85: NOx reagent system
        "avg_reagent_consumption" to 0,
        "avg_demad_reagent_consumption" to 1,
        "level_reagent_tank" to 2,
        "rt_nox_warning" to 3,
        // 0x86: Particulate matter (PM) sensor (B1 & B2)
        "particle_mass_b1" to 0,
        "particle_mass_b2" to 1,
        // 0x87: Intake manifold absolute pressure (A & B)
        "press_manifold_abs_a" to 0,
        "press_manifold_abs_b" to 1,
        // 0x8B: Diesel Aftertreatment status
        "state_dpf" to 0,
        "load_dpf" to 1,
        "time_dpf_regen" to 2,
        "dist_dpf_regen" to 3,
        // 0x8C: O2 Sensor Wide Range B1S1..B2S2
        "o2_percent_b1s1" to 0,
        "o2_percent_b1s2" to 1,
        "o2_percent_b2s1" to 2,
        "o2_percent_b2s2" to 3,
        "o2_lambda_b1s1" to 4,
        "o2_lambda_b1s2" to 5,
        "o2_lambda_b2s1" to 6,
        "o2_lambda_b2s2" to 7,
        // 0x8F: Particulate Matter Sensor Output
        "state_pm_b1" to 0,
        "percent_dpf_b1" to 1,
        "state_pm_b2" to 2,
        "percent_dpf_b2" to 3,
        // 0x98: Exhaust Gas Temperature Bank 1 (S5..S8)
        "exhaust_temperature_b1s5" to 0,
        "exhaust_temperature_b1s6" to 1,
        "exhaust_temperature_b1s7" to 2,
        "exhaust_temperature_b1s8" to 3,
        // 0x99: Exhaust Gas Temperature Bank 2 (S5..S8)
        "exhaust_temperature_b2s5" to 0,
        "exhaust_temperature_b2s6" to 1,
        "exhaust_temperature_b2s7" to 2,
        "exhaust_temperature_b2s8" to 3,
        // 0x9C: O2 Sensor Wide Range B1S3..B2S4
        "o2_percent_b1s3" to 0,
        "o2_percent_b1s4" to 1,
        "o2_percent_b2s3" to 2,
        "o2_percent_b2s4" to 3,
        "o2_lambda_b1s3" to 4,
        "o2_lambda_b1s4" to 5,
        "o2_lambda_b2s3" to 6,
        "o2_lambda_b2s4" to 7
    )

    private val mode01ByPid: Map<Int, List<ObdDataItemDef>> by lazy { loadCatalog() }
    private val byMnemonic: Map<String, ObdDataItemDef> by lazy {
        mode01ByPid.values.flatten().associateBy { it.mnemonic }
    }

    fun getItemsForPid(pid: Int): List<ObdDataItemDef> = mode01ByPid[pid].orEmpty()

    fun getItemByMnemonic(mnemonic: String): ObdDataItemDef? = byMnemonic[mnemonic]

    fun unitForMetric(mnemonic: String, unitSystem: UnitSystem): String {
        val def = byMnemonic[mnemonic] ?: return if (mnemonic == "ecu_voltage") "V" else ""
        val rawUnit = if (unitSystem == UnitSystem.IMPERIAL) {
            def.imperialConversion.unit
        } else {
            def.metricConversion.unit
        }
        return if (rawUnit == "/min") "RPM" else rawUnit
    }

    fun labelForMetric(mnemonic: String): String {
        return byMnemonic[mnemonic]?.label ?: mnemonic
    }

    fun allKnownMode01Pids(): Set<Int> = mode01ByPid.keys

    fun describePidMetrics(pid: Int): String {
        val names = getItemsForPid(pid).map { it.mnemonic }
        return if (names.isEmpty()) String.format("pid_%02x", pid) else names.joinToString(", ")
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
                        imperialConversion = cnvPair.second,
                        supportBitInByteA = BYTE_A_SUPPORT_BITS[mnemonic]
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
