package games.nullpointer.obdtelemetry.obd

data class SupportedPidBlockResult(
    val basePid: Int,
    val supportedPids: Set<Int>,
    val hasNextBlock: Boolean,
    val combinedBitmask: Long
)

sealed class ElmParseOutcome {
    data class DataFrames(val payloads: List<ByteArray>) : ElmParseOutcome()
    data class ElmError(val errorToken: String) : ElmParseOutcome()
    object Empty : ElmParseOutcome()
}

/**
 * Stateless ELM327 / STN2120 (OBDLink MX+) response parser handling:
 * - Supported-PID bitmask responses (0100, 0120, ..., 01C0) across one or multiple ECUs
 * - Single-frame and ISO-TP multi-frame CAN hex replies (014 / 0:... / 1:... / 2:...)
 * - ELM error detection (NO DATA, UNABLE TO CONNECT, BUS INIT: ERROR, CAN ERROR, STOPPED)
 * - ATRV adapter supply voltage replies
 */
object ElmProtocolParser {

    private val ERROR_TOKENS = listOf(
        "UNABLE TO CONNECT",
        "UNABLETOCONNECT",
        "BUS INIT",
        "BUSINIT",
        "BUS ERROR",
        "BUSERROR",
        "CAN ERROR",
        "CANERROR",
        "NO DATA",
        "NODATA",
        "BUFFER FULL",
        "BUFFERFULL",
        "DATA ERROR",
        "DATAERROR",
        "FB ERROR",
        "FBERROR",
        "STOPPED",
        "ERROR",
        "?"
    )

    private val HEX_LINE_REGEX = Regex("^[0-9A-Fa-f]+$")
    private val VOLTAGE_REGEX = Regex("([0-9]+(?:\\.[0-9]+)?)\\s*[Vv]")

    fun detectElmError(rawResponse: String): String? {
        val upper = rawResponse.uppercase()
        for (token in ERROR_TOKENS) {
            if (upper.contains(token)) {
                return token
            }
        }
        return null
    }

    /**
     * Parse a Mode 01 supported-PID bitmask response for basePid (0x00, 0x20, 0x40, ...).
     * Combines bitmasks via bitwise OR if multiple ECUs (e.g. ECM + TCM) reply.
     */
    fun parseSupportedPidsBitmask(basePid: Int, rawResponse: String): SupportedPidBlockResult? {
        val expectedPrefix = String.format("41%02X", basePid and 0xFF)
        val lines = splitCleanedLines(rawResponse)
        var combinedMask = 0L
        var matchedAny = false

        for (line in lines) {
            val compact = line.replace(" ", "").uppercase()
            val prefixIdx = compact.indexOf(expectedPrefix)
            if (prefixIdx < 0) continue

            val frame = compact.substring(prefixIdx)
            // As in AndrOBD ObdProt.java: optional message count byte makes length mod 4 != 0
            val payloadOffset = if ((frame.length - 4) >= 8) {
                if (frame.length == 14) 6 else 4
            } else {
                continue
            }
            if (frame.length < payloadOffset + 8) continue
            val maskHex = frame.substring(payloadOffset, payloadOffset + 8)
            val mask = maskHex.toLongOrNull(16) ?: continue
            combinedMask = combinedMask or mask
            matchedAny = true
        }

        if (!matchedAny) return null

        val pids = LinkedHashSet<Int>()
        for (bit in 0 until 31) {
            if ((combinedMask and (0x80000000L ushr bit)) != 0L) {
                pids.add(basePid + bit + 1)
            }
        }
        val hasNext = (combinedMask and 1L) != 0L
        return SupportedPidBlockResult(
            basePid = basePid,
            supportedPids = pids,
            hasNextBlock = hasNext,
            combinedBitmask = combinedMask
        )
    }

    /**
     * Parse Mode 01 data response for expectedPid into one or more binary payloads
     * (with the 2-byte "41 <PID>" response header removed).
     */
    fun parseMode01Response(expectedPid: Int, rawResponse: String): ElmParseOutcome {
        val rawLines = splitCleanedLines(rawResponse)
        if (rawLines.isEmpty()) return ElmParseOutcome.Empty

        val expectedHeader = String.format("41%02X", expectedPid and 0xFF)

        // Check for ISO-TP multi-frame format: optional 3-hex-digit byte length + "0:...", "1:..."
        var expectedBytesTotal: Int? = null
        val numberedFrames = ArrayList<Pair<Int, String>>()
        val singleFrames = ArrayList<String>()

        for (line in rawLines) {
            val upper = line.trim().uppercase()
            if (upper.isEmpty() || upper == "SEARCHING..." || upper.startsWith("01")) {
                // Skip echoed command or SEARCHING... banner
                if (upper.startsWith("01") && upper.length <= 5) continue
            }

            val colonIdx = upper.indexOf(':')
            if (colonIdx > 0) {
                val seq = upper.substring(0, colonIdx).trim().toIntOrNull(16)
                val dataHex = upper.substring(colonIdx + 1).replace(" ", "")
                if (seq != null && HEX_LINE_REGEX.matches(dataHex)) {
                    numberedFrames.add(seq to dataHex)
                    continue
                }
            }

            val compact = upper.replace(" ", "")
            if (compact.length == 3 && compact[0] == '0' && HEX_LINE_REGEX.matches(compact)) {
                expectedBytesTotal = compact.toIntOrNull(16)
                continue
            }

            if (HEX_LINE_REGEX.matches(compact) && compact.length >= 6) {
                val hdrIdx = compact.indexOf(expectedHeader)
                if (hdrIdx >= 0) {
                    singleFrames.add(compact.substring(hdrIdx))
                }
            }
        }

        if (numberedFrames.isNotEmpty()) {
            val combinedHex = buildString {
                numberedFrames.sortedBy { it.first }.forEach { append(it.second) }
            }
            val hdrIdx = combinedHex.indexOf(expectedHeader)
            if (hdrIdx >= 0) {
                var trimmed = combinedHex.substring(hdrIdx)
                if (expectedBytesTotal != null && expectedBytesTotal * 2 <= trimmed.length && expectedBytesTotal >= 3) {
                    trimmed = trimmed.substring(0, expectedBytesTotal * 2)
                }
                val payloadHex = trimmed.substring(4)
                hexToByteArrayOrNull(payloadHex)?.let { bytes ->
                    return ElmParseOutcome.DataFrames(listOf(bytes))
                }
            }
        }

        if (singleFrames.isNotEmpty()) {
            val payloads = singleFrames.mapNotNull { frame ->
                hexToByteArrayOrNull(frame.substring(4))
            }.filter { it.isNotEmpty() }
            if (payloads.isNotEmpty()) {
                return ElmParseOutcome.DataFrames(payloads)
            }
        }

        detectElmError(rawResponse)?.let { err ->
            return ElmParseOutcome.ElmError(err)
        }

        return ElmParseOutcome.Empty
    }

    fun parseAtrvVoltage(rawResponse: String): Double? {
        val match = VOLTAGE_REGEX.find(rawResponse)
        if (match != null) {
            return match.groupValues[1].toDoubleOrNull()
        }
        // Fallback if adapter omits 'V' unit
        for (line in splitCleanedLines(rawResponse)) {
            val clean = line.trim()
            if (clean.equals("ATRV", ignoreCase = true)) continue
            clean.toDoubleOrNull()?.let { v ->
                if (v in 5.0..36.0) return v
            }
        }
        return null
    }

    fun hexToByteArrayOrNull(hex: String): ByteArray? {
        val clean = hex.replace(" ", "").trim()
        if (clean.isEmpty() || clean.length % 2 != 0) return null
        val out = ByteArray(clean.length / 2)
        for (i in out.indices) {
            val hi = Character.digit(clean[i * 2], 16)
            val lo = Character.digit(clean[i * 2 + 1], 16)
            if (hi < 0 || lo < 0) return null
            out[i] = ((hi shl 4) or lo).toByte()
        }
        return out
    }

    private fun splitCleanedLines(raw: String): List<String> {
        return raw
            .replace(">", "\n")
            .replace("\r", "\n")
            .split('\n')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
    }
}
