package games.nullpointer.obdtelemetry.obd

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ElmProtocolParserTest {

    @Test
    fun parseSupportedPids_0100_spacedAndCompact() {
        val spaced = ElmProtocolParser.parseSupportedPidsBitmask(0x00, "41 00 BE 3F A8 13 \r>")
        assertNotNull(spaced)
        spaced!!
        assertTrue(spaced.hasNextBlock) // 0x13 & 1 == 1 -> 0120 supported
        val expectedPids = setOf(
            0x01, 0x03, 0x04, 0x05, 0x06, 0x07,
            0x0B, 0x0C, 0x0D, 0x0E, 0x0F, 0x10, 0x11,
            0x13, 0x15, 0x1C, 0x1F
        )
        assertEquals(expectedPids, spaced.supportedPids)

        val compact = ElmProtocolParser.parseSupportedPidsBitmask(0x00, "SEARCHING...\r4100BE3FA813>")
        assertNotNull(compact)
        assertEquals(expectedPids, compact!!.supportedPids)
        assertTrue(compact.hasNextBlock)
    }

    @Test
    fun parseSupportedPids_0120_andMultiEcuBitwiseOr() {
        val block20 = ElmProtocolParser.parseSupportedPidsBitmask(0x20, "41208001A000>")
        assertNotNull(block20)
        block20!!
        assertFalse(block20.hasNextBlock) // LSB == 0 -> 0140 not supported
        assertEquals(setOf(0x21, 0x30, 0x31, 0x33), block20.supportedPids)

        // Two ECUs responding to 0100: ECM + TCM
        val multiEcu = ElmProtocolParser.parseSupportedPidsBitmask(
            0x00,
            "410080000000\r410000100001>"
        )
        assertNotNull(multiEcu)
        assertEquals(setOf(0x01, 0x0C), multiEcu!!.supportedPids)
        assertTrue(multiEcu.hasNextBlock)
    }

    @Test
    fun parseMode01Response_singleFrameAndMultiFrameIsoTp() {
        val single = ElmProtocolParser.parseMode01Response(0x0C, "410C219A\r>")
        assertTrue(single is ElmParseOutcome.DataFrames)
        val singlePayloads = (single as ElmParseOutcome.DataFrames).payloads
        assertEquals(1, singlePayloads.size)
        assertArrayEquals(byteArrayOf(0x21, 0x9A.toByte()), singlePayloads[0])

        // ISO-TP multi-frame CAN reply for PID 0x6D (9 bytes total = 0x009: 41 6D + 7 payload bytes)
        val multiFrameRaw = "009\r0:416D0001F402\r1:584B0000000000\r>"
        val multi = ElmProtocolParser.parseMode01Response(0x6D, multiFrameRaw)
        assertTrue(multi is ElmParseOutcome.DataFrames)
        val multiPayload = (multi as ElmParseOutcome.DataFrames).payloads[0]
        assertEquals(7, multiPayload.size)
        assertArrayEquals(
            byteArrayOf(0x00, 0x01, 0xF4.toByte(), 0x02, 0x58, 0x4B, 0x00),
            multiPayload
        )
    }

    @Test
    fun parseMode01Response_detectsElmErrorsAndAtrv() {
        val noData = ElmProtocolParser.parseMode01Response(0x42, "NO DATA\r>")
        assertTrue(noData is ElmParseOutcome.ElmError)
        assertEquals("NO DATA", (noData as ElmParseOutcome.ElmError).errorToken)

        val busInitErr = ElmProtocolParser.parseMode01Response(0x00, "BUS INIT: ...ERROR\r>")
        assertTrue(busInitErr is ElmParseOutcome.ElmError)

        assertEquals(14.2, ElmProtocolParser.parseAtrvVoltage("14.2V\r>")!!, 0.001)
        assertEquals(12.58, ElmProtocolParser.parseAtrvVoltage("ATRV\r12.58v\r>")!!, 0.001)
    }
}
