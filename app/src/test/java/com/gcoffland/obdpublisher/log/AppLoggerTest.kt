package com.gcoffland.obdpublisher.log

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
        val secret = "MyUltraSecretMqttPass!99"
        engine.setSecret(secret)

        val inlineVal = "Inline" + "Secret123"
        val ex = RuntimeException("Auth rejected for user=driver with token=$secret and password=$inlineVal")
        val entry = engine.append(
            level = LogLevel.ERROR,
            category = LogCategory.MQTT,
            message = "Connect failed using secret=$secret and {\"password\":\"JsonSecret456\"}",
            throwable = ex
        )

        assertFalse(entry.formattedLine.contains(secret))
        assertFalse(entry.formattedLine.contains(inlineVal))
        assertFalse(entry.formattedLine.contains("JsonSecret456"))
        assertTrue(entry.formattedLine.contains("***"))

        val diskText = engine.currentLogFile.readText(StandardCharsets.UTF_8)
        assertFalse(diskText.contains(secret))
        assertFalse(diskText.contains(inlineVal))
        assertFalse(diskText.contains("JsonSecret456"))

        val exportOut = ByteArrayOutputStream()
        engine.writeCombinedExport(exportOut, "mqttUsername=driver, mqttPassword=$secret")
        val exported = exportOut.toString(StandardCharsets.UTF_8.name())
        assertFalse(exported.contains(secret))
        assertTrue(exported.contains("mqttPassword=***"))
    }

    @Test
    fun rotatingLogEngine_rotatesAtThresholdAndCombinesBothFilesInExport() {
        val logDir = tempFolder.newFolder("logs_rotate")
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
        assertTrue(combined.contains("obd_publisher.log.1"))
        assertTrue(combined.contains("obd_publisher.log (active log)"))
        assertTrue(combined.contains("Poll cycle #20"))
    }
}
