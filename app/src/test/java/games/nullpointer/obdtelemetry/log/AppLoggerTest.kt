package games.nullpointer.obdtelemetry.log

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets

class AppLoggerTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun passwordRedaction_neverLeaksSecretInMessagesExceptionsOrExports() {
        val logDir = tempFolder.newFolder("logs_redact")
        val engine = RotatingLogEngine(logDir, maxFileBytes = 64 * 1024)
        val secret = "MyUltraSecretLdapPass!99"
        engine.setSecret(secret)

        val ex = RuntimeException("Auth rejected for user=greg with token=$secret and password=InlinePassword123")
        val entry = engine.append(
            level = LogLevel.ERROR,
            category = LogCategory.MQTT,
            message = "Connect failed using secret=$secret and {\"password\":\"JsonSecret456\"}",
            throwable = ex
        )

        assertFalse(entry.formattedLine.contains(secret))
        assertFalse(entry.formattedLine.contains("InlinePassword123"))
        assertFalse(entry.formattedLine.contains("JsonSecret456"))
        assertTrue(entry.formattedLine.contains("***"))

        val diskText = engine.currentLogFile.readText(StandardCharsets.UTF_8)
        assertFalse(diskText.contains(secret))
        assertFalse(diskText.contains("InlinePassword123"))
        assertFalse(diskText.contains("JsonSecret456"))

        val exportOut = ByteArrayOutputStream()
        engine.writeCombinedExport(exportOut, "mqttUsername=greg, mqttPassword=$secret")
        val exported = exportOut.toString(StandardCharsets.UTF_8.name())
        assertFalse(exported.contains(secret))
        assertTrue(exported.contains("mqttPassword=***"))
    }

    @Test
    fun rotatingLogEngine_rotatesAtThresholdAndCombinesBothFilesInExport() {
        val logDir = tempFolder.newFolder("logs_rotate")
        // Small 600-byte threshold so rotation triggers deterministically
        val engine = RotatingLogEngine(logDir, maxFileBytes = 600L)

        for (i in 1..20) {
            engine.append(
                level = LogLevel.INFO,
                category = LogCategory.OBD,
                message = "Poll cycle #$i speed=65.2 mph rpm=2100"
            )
        }

        assertTrue("Active log file should exist", engine.currentLogFile.exists())
        assertTrue("Rotated log.1 file should exist", engine.rotatedLogFile.exists())
        assertTrue(
            "Active log file must remain bounded by maxFileBytes",
            engine.currentLogFile.length() <= 600L
        )

        val exportOut = ByteArrayOutputStream()
        engine.writeCombinedExport(exportOut, "App v1.0.0")
        val combined = exportOut.toString(StandardCharsets.UTF_8.name())
        assertTrue(combined.contains("obd_daemon.log.1"))
        assertTrue(combined.contains("obd_daemon.log (active log)"))
        assertTrue(combined.contains("Poll cycle #20"))
    }
}
