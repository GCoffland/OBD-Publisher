package games.nullpointer.obdtelemetry.log

import android.content.Context
import android.os.Build
import android.util.Log
import games.nullpointer.obdtelemetry.BuildConfig
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.nio.charset.StandardCharsets
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

enum class LogLevel {
    DEBUG, INFO, WARN, ERROR
}

enum class LogCategory {
    TRIGGER, SERVICE, BT, OBD, SQLITE, UPLOAD, MTLS, MQTT, UI
}

data class LogEntry(
    val id: Long,
    val timestampMs: Long,
    val level: LogLevel,
    val category: LogCategory,
    val formattedLine: String
)

/**
 * Pure Kotlin thread-safe rotating file log engine with secret redaction.
 * Extracted so unit tests can exercise rotation and redaction deterministically on JVM.
 */
class RotatingLogEngine(
    private val logDir: File,
    private val maxFileBytes: Long = DEFAULT_MAX_FILE_BYTES,
    private val maxMemoryEntries: Int = DEFAULT_MAX_MEMORY_ENTRIES
) {
    private val lock = Any()
    private var nextId = 1L
    private val ring = ArrayDeque<LogEntry>(maxMemoryEntries)

    @Volatile
    private var activeSecret: String = ""

    val currentLogFile: File = File(logDir, CURRENT_LOG_NAME)
    val rotatedLogFile: File = File(logDir, ROTATED_LOG_NAME)

    private val formatter: DateTimeFormatter =
        DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)
            .withZone(ZoneId.systemDefault())

    init {
        if (!logDir.exists()) {
            logDir.mkdirs()
        }
    }

    fun setSecret(secret: String?) {
        activeSecret = secret.orEmpty()
    }

    fun redact(raw: String): String {
        var text = raw
        val secret = activeSecret
        if (secret.isNotEmpty()) {
            text = text.replace(secret, "***")
        }
        text = PASSWORD_KV_REGEX.replace(text) { match ->
            "${match.groupValues[1]}***"
        }
        text = PASSWORD_JSON_REGEX.replace(text) { match ->
            "${match.groupValues[1]}***\""
        }
        return text
    }

    fun append(
        level: LogLevel,
        category: LogCategory,
        message: String,
        throwable: Throwable? = null,
        nowMs: Long = System.currentTimeMillis()
    ): LogEntry {
        val tsText = formatter.format(Instant.ofEpochMilli(nowMs))
        val safeMsg = redact(message)
        val fullBlock = buildString {
            append(tsText)
            append(" [").append(level.name).append("] ")
            append("[").append(category.name).append("] ")
            append(safeMsg)
            if (throwable != null) {
                append('\n')
                append(redact(throwable.stackTraceToString().trimEnd()))
            }
        }

        synchronized(lock) {
            if (!logDir.exists()) {
                logDir.mkdirs()
            }
            val bytesToWrite = (fullBlock + "\n").toByteArray(StandardCharsets.UTF_8)
            val existingLen = if (currentLogFile.exists()) currentLogFile.length() else 0L
            if (existingLen > 0L && existingLen + bytesToWrite.size > maxFileBytes) {
                rotateLocked()
            }
            try {
                FileOutputStream(currentLogFile, true).use { fos ->
                    fos.write(bytesToWrite)
                }
            } catch (_: Exception) {
                // Ignore disk write failure so caller never crashes
            }

            val entry = LogEntry(
                id = nextId++,
                timestampMs = nowMs,
                level = level,
                category = category,
                formattedLine = fullBlock
            )
            if (ring.size >= maxMemoryEntries) {
                ring.removeFirst()
            }
            ring.addLast(entry)
            return entry
        }
    }

    private fun rotateLocked() {
        try {
            if (rotatedLogFile.exists()) {
                rotatedLogFile.delete()
            }
            currentLogFile.renameTo(rotatedLogFile)
        } catch (_: Exception) {
        }
    }

    fun snapshotEntries(): List<LogEntry> = synchronized(lock) { ring.toList() }

    fun clearAll() {
        synchronized(lock) {
            ring.clear()
            try {
                if (currentLogFile.exists()) currentLogFile.delete()
                if (rotatedLogFile.exists()) rotatedLogFile.delete()
            } catch (_: Exception) {
            }
        }
    }

    fun writeCombinedExport(outputStream: OutputStream, headerSummary: String) {
        synchronized(lock) {
            val safeHeader = buildString {
                appendLine("============================================================")
                appendLine("OBDTelemetryDaemon Diagnostic Log Export")
                appendLine("Generated: ${formatter.format(Instant.now())}")
                appendLine(redact(headerSummary.trim()))
                appendLine("============================================================")
                appendLine()
            }
            outputStream.write(safeHeader.toByteArray(StandardCharsets.UTF_8))
            if (rotatedLogFile.exists()) {
                outputStream.write("--- BEGIN obd_daemon.log.1 (previous rotated log) ---\n".toByteArray(StandardCharsets.UTF_8))
                rotatedLogFile.inputStream().use { it.copyTo(outputStream) }
                outputStream.write("\n--- END obd_daemon.log.1 ---\n\n".toByteArray(StandardCharsets.UTF_8))
            }
            if (currentLogFile.exists()) {
                outputStream.write("--- BEGIN obd_daemon.log (active log) ---\n".toByteArray(StandardCharsets.UTF_8))
                currentLogFile.inputStream().use { it.copyTo(outputStream) }
                outputStream.write("\n--- END obd_daemon.log ---\n".toByteArray(StandardCharsets.UTF_8))
            }
            outputStream.flush()
        }
    }

    companion object {
        const val CURRENT_LOG_NAME = "obd_daemon.log"
        const val ROTATED_LOG_NAME = "obd_daemon.log.1"
        const val DEFAULT_MAX_FILE_BYTES = 5L * 1024L * 1024L // 5 MB
        const val DEFAULT_MAX_MEMORY_ENTRIES = 1500

        private val PASSWORD_KV_REGEX =
            Regex("(?i)((?:mqtt_password|password|passwd|pwd)\\s*[=:]\\s*)([^\\s,;]+)")
        private val PASSWORD_JSON_REGEX =
            Regex("(?i)(\"(?:mqtt_password|password|passwd|pwd)\"\\s*:\\s*\")([^\"]*)\"")
    }
}

object AppLogger {
    private const val LOGCAT_TAG = "OBDDaemon"

    @Volatile
    private var engine: RotatingLogEngine? = null

    @Volatile
    private var pendingSecret: String = ""

    private val _entriesFlow = MutableStateFlow<List<LogEntry>>(emptyList())
    val entriesFlow: StateFlow<List<LogEntry>> = _entriesFlow.asStateFlow()

    fun init(context: Context) {
        if (engine == null) {
            synchronized(this) {
                if (engine == null) {
                    val dir = File(context.applicationContext.filesDir, "logs")
                    val created = RotatingLogEngine(dir)
                    created.setSecret(pendingSecret)
                    loadTailIntoMemory(created)
                    engine = created
                    _entriesFlow.value = created.snapshotEntries()
                }
            }
        }
    }

    private fun loadTailIntoMemory(eng: RotatingLogEngine) {
        try {
            if (eng.currentLogFile.exists()) {
                val lines = eng.currentLogFile.readLines(StandardCharsets.UTF_8).takeLast(400)
                if (lines.isNotEmpty()) {
                    // Keep existing file untouched; only seed ring buffer via a quiet marker
                }
            }
        } catch (_: Exception) {
        }
    }

    fun setRedactedSecret(secret: String?) {
        pendingSecret = secret.orEmpty()
        engine?.setSecret(pendingSecret)
    }

    fun d(category: LogCategory, message: String) = log(LogLevel.DEBUG, category, message, null)
    fun i(category: LogCategory, message: String) = log(LogLevel.INFO, category, message, null)
    fun w(category: LogCategory, message: String, throwable: Throwable? = null) =
        log(LogLevel.WARN, category, message, throwable)
    fun e(category: LogCategory, message: String, throwable: Throwable? = null) =
        log(LogLevel.ERROR, category, message, throwable)

    fun log(level: LogLevel, category: LogCategory, message: String, throwable: Throwable? = null) {
        val eng = engine
        val redactedMsg = eng?.redact(message) ?: message
        try {
            val tag = "$LOGCAT_TAG:${category.name}"
            when (level) {
                LogLevel.DEBUG -> Log.d(tag, redactedMsg, throwable)
                LogLevel.INFO -> Log.i(tag, redactedMsg, throwable)
                LogLevel.WARN -> Log.w(tag, redactedMsg, throwable)
                LogLevel.ERROR -> Log.e(tag, redactedMsg, throwable)
            }
        } catch (_: Throwable) {
            // Safe when called in JVM unit tests
        }

        if (eng != null) {
            eng.append(level, category, message, throwable)
            _entriesFlow.value = eng.snapshotEntries()
        }
    }

    fun clear() {
        engine?.clearAll()
        _entriesFlow.value = emptyList()
        i(LogCategory.UI, "Logs cleared by user")
    }

    fun exportToStream(context: Context, outputStream: OutputStream, settingsSummary: String) {
        init(context)
        val header = buildString {
            appendLine("App: ${BuildConfig.APPLICATION_ID} v${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})")
            appendLine("Device: ${Build.MANUFACTURER} ${Build.MODEL} (${Build.PRODUCT})")
            appendLine("Android: Release ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT})")
            appendLine("--- Non-Secret Configuration ---")
            append(settingsSummary)
        }
        engine?.writeCombinedExport(outputStream, header)
    }

    fun createShareableExportFile(context: Context, settingsSummary: String): File {
        init(context)
        val exportDir = File(context.cacheDir, "exports").apply { mkdirs() }
        val outFile = File(exportDir, "obd_telemetry_daemon_${System.currentTimeMillis()}.log")
        FileOutputStream(outFile).use { fos ->
            exportToStream(context, fos, settingsSummary)
        }
        return outFile
    }
}
