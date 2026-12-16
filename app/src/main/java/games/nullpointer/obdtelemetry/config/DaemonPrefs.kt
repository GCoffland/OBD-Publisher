package games.nullpointer.obdtelemetry.config

import android.content.Context
import android.content.SharedPreferences
import games.nullpointer.obdtelemetry.log.AppLogger
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.UUID

data class DaemonConfig(
    val obdAdapterMac: String = "",
    val obdAdapterName: String = "",
    val useImperialUnits: Boolean = true,
    val fastPollIntervalMs: Long = 0L,
    val slowPollIntervalMs: Long = 15_000L,
    val engineOffTimeoutSec: Int = 30,
    val triggerBtMacs: Set<String> = emptySet(),
    val carModeTriggerEnabled: Boolean = true,
    val uploadIntervalSec: Int = 10,
    val maxCacheRows: Int = 500_000,
    val mqttProtocol: String = "wss",
    val mqttHost: String = "mqtt.nullpointer.games",
    val mqttPort: Int = 443,
    val mqttTopicPrefix: String = "AndrOBD",
    val mqttClientId: String = "",
    val mqttUsername: String = "",
    val mqttPassword: String = "",
    val mtlsEnabled: Boolean = true,
    val mtlsCertAlias: String = "",
    val verboseLogging: Boolean = false
) {
    fun buildBrokerUri(): String = Companion.buildBrokerUri(mqttProtocol, mqttHost, mqttPort)

    fun normalizedTopicPrefix(): String {
        val trimmed = mqttTopicPrefix.trim().trimEnd('/')
        return if (trimmed.isEmpty()) "AndrOBD" else trimmed
    }

    fun batchTopic(): String = "${normalizedTopicPrefix()}/batch"
    fun testTopic(): String = "${normalizedTopicPrefix()}/test"

    fun isTlsScheme(): Boolean {
        val uri = buildBrokerUri().lowercase()
        return uri.startsWith("wss://") || uri.startsWith("ssl://")
    }

    fun redactedSummary(): String = buildString {
        appendLine("obdAdapter=${if (obdAdapterMac.isBlank()) "unset" else "$obdAdapterName ($obdAdapterMac)"}")
        appendLine("units=${if (useImperialUnits) "IMPERIAL (°F, mph, psi, mi)" else "METRIC (°C, km/h, kPa, km)"}")
        appendLine("fastPollMs=$fastPollIntervalMs, slowPollMs=$slowPollIntervalMs, engineOffTimeoutSec=$engineOffTimeoutSec")
        appendLine("triggerBtMacs=$triggerBtMacs, carModeTrigger=$carModeTriggerEnabled")
        appendLine("uploadIntervalSec=$uploadIntervalSec, maxCacheRows=$maxCacheRows")
        appendLine("brokerUri=${buildBrokerUri()}, topicPrefix=${normalizedTopicPrefix()}, clientId=$mqttClientId")
        appendLine("mqttUsername=${if (mqttUsername.isBlank()) "(none)" else mqttUsername}, mqttPassword=${if (mqttPassword.isBlank()) "(empty)" else "***"}")
        appendLine("mtlsEnabled=$mtlsEnabled, mtlsCertAlias=${if (mtlsCertAlias.isBlank()) "(none)" else mtlsCertAlias}")
        append("verboseLogging=$verboseLogging")
    }

    companion object {
        fun buildBrokerUri(protocolPref: String, hostPref: String, portPref: Int): String {
            var scheme = protocolPref.trim().lowercase().removeSuffix("://").ifEmpty { "wss" }
            var host = hostPref.trim()
            val schemeIdx = host.indexOf("://")
            if (schemeIdx >= 0) {
                val embedded = host.substring(0, schemeIdx).trim().lowercase()
                if (embedded in setOf("wss", "ws", "ssl", "tcp")) {
                    scheme = embedded
                }
                host = host.substring(schemeIdx + 3).trim()
            }
            var path = ""
            val slashIdx = host.indexOf('/')
            if (slashIdx >= 0) {
                val rawPath = host.substring(slashIdx).trim()
                if (rawPath != "/") path = rawPath
                host = host.substring(0, slashIdx).trim()
            }
            var port = if (portPref in 1..65535) portPref else 443
            val colonIdx = host.lastIndexOf(':')
            if (colonIdx > 0 && host.indexOf(':') == colonIdx) {
                host.substring(colonIdx + 1).trim().toIntOrNull()?.let { parsed ->
                    if (parsed in 1..65535) port = parsed
                }
                host = host.substring(0, colonIdx).trim()
            }
            if (host.isEmpty()) host = "mqtt.nullpointer.games"
            return "$scheme://$host:$port$path"
        }
    }
}

class DaemonPrefs private constructor(context: Context) {

    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private val _configFlow = MutableStateFlow(loadFromPrefs())
    val configFlow: StateFlow<DaemonConfig> = _configFlow.asStateFlow()

    val current: DaemonConfig
        get() = _configFlow.value

    private val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
        val updated = loadFromPrefs()
        AppLogger.setRedactedSecret(updated.mqttPassword)
        _configFlow.value = updated
    }

    init {
        if (prefs.getString(KEY_MQTT_CLIENT_ID, "").isNullOrBlank()) {
            val generated = "OBDDaemon-${UUID.randomUUID().toString().take(8)}"
            prefs.edit().putString(KEY_MQTT_CLIENT_ID, generated).apply()
        }
        val initial = loadFromPrefs()
        AppLogger.setRedactedSecret(initial.mqttPassword)
        _configFlow.value = initial
        prefs.registerOnSharedPreferenceChangeListener(listener)
    }

    private fun loadFromPrefs(): DaemonConfig {
        val clientId = prefs.getString(KEY_MQTT_CLIENT_ID, "")?.trim().orEmpty().ifEmpty {
            "OBDDaemon-${UUID.randomUUID().toString().take(8)}"
        }
        return DaemonConfig(
            obdAdapterMac = prefs.getString(KEY_OBD_MAC, "")?.trim().orEmpty(),
            obdAdapterName = prefs.getString(KEY_OBD_NAME, "")?.trim().orEmpty(),
            useImperialUnits = prefs.getBoolean(KEY_IMPERIAL_UNITS, true),
            fastPollIntervalMs = prefs.getLong(KEY_FAST_POLL_MS, 0L).coerceAtLeast(0L),
            slowPollIntervalMs = prefs.getLong(KEY_SLOW_POLL_MS, 15_000L).coerceAtLeast(500L),
            engineOffTimeoutSec = prefs.getInt(KEY_ENGINE_OFF_SEC, 30).coerceAtLeast(5),
            triggerBtMacs = prefs.getStringSet(KEY_TRIGGER_MACS, emptySet())?.toSet() ?: emptySet(),
            carModeTriggerEnabled = prefs.getBoolean(KEY_CAR_MODE_TRIGGER, true),
            uploadIntervalSec = prefs.getInt(KEY_UPLOAD_INTERVAL_SEC, 10).coerceAtLeast(0),
            maxCacheRows = prefs.getInt(KEY_MAX_CACHE_ROWS, 500_000).coerceAtLeast(1_000),
            mqttProtocol = prefs.getString(KEY_MQTT_PROTOCOL, "wss")?.trim().orEmpty().ifEmpty { "wss" },
            mqttHost = prefs.getString(KEY_MQTT_HOST, "mqtt.nullpointer.games")?.trim().orEmpty()
                .ifEmpty { "mqtt.nullpointer.games" },
            mqttPort = prefs.getInt(KEY_MQTT_PORT, 443).coerceIn(1, 65535),
            mqttTopicPrefix = prefs.getString(KEY_MQTT_PREFIX, "AndrOBD")?.trim().orEmpty()
                .ifEmpty { "AndrOBD" },
            mqttClientId = clientId,
            mqttUsername = prefs.getString(KEY_MQTT_USERNAME, "")?.trim().orEmpty(),
            mqttPassword = prefs.getString(KEY_MQTT_PASSWORD, "").orEmpty(),
            mtlsEnabled = prefs.getBoolean(KEY_MTLS_ENABLED, true),
            mtlsCertAlias = prefs.getString(KEY_MTLS_ALIAS, "")?.trim().orEmpty(),
            verboseLogging = prefs.getBoolean(KEY_VERBOSE_LOGGING, false)
        )
    }

    fun update(transform: (DaemonConfig) -> DaemonConfig) {
        val next = transform(current)
        AppLogger.setRedactedSecret(next.mqttPassword)
        prefs.edit()
            .putString(KEY_OBD_MAC, next.obdAdapterMac.trim())
            .putString(KEY_OBD_NAME, next.obdAdapterName.trim())
            .putBoolean(KEY_IMPERIAL_UNITS, next.useImperialUnits)
            .putLong(KEY_FAST_POLL_MS, next.fastPollIntervalMs.coerceAtLeast(0L))
            .putLong(KEY_SLOW_POLL_MS, next.slowPollIntervalMs.coerceAtLeast(500L))
            .putInt(KEY_ENGINE_OFF_SEC, next.engineOffTimeoutSec.coerceAtLeast(5))
            .putStringSet(KEY_TRIGGER_MACS, next.triggerBtMacs)
            .putBoolean(KEY_CAR_MODE_TRIGGER, next.carModeTriggerEnabled)
            .putInt(KEY_UPLOAD_INTERVAL_SEC, next.uploadIntervalSec.coerceAtLeast(0))
            .putInt(KEY_MAX_CACHE_ROWS, next.maxCacheRows.coerceAtLeast(1_000))
            .putString(KEY_MQTT_PROTOCOL, next.mqttProtocol.trim())
            .putString(KEY_MQTT_HOST, next.mqttHost.trim())
            .putInt(KEY_MQTT_PORT, next.mqttPort.coerceIn(1, 65535))
            .putString(KEY_MQTT_PREFIX, next.mqttTopicPrefix.trim())
            .putString(KEY_MQTT_CLIENT_ID, next.mqttClientId.trim())
            .putString(KEY_MQTT_USERNAME, next.mqttUsername.trim())
            .putString(KEY_MQTT_PASSWORD, next.mqttPassword)
            .putBoolean(KEY_MTLS_ENABLED, next.mtlsEnabled)
            .putString(KEY_MTLS_ALIAS, next.mtlsCertAlias.trim())
            .putBoolean(KEY_VERBOSE_LOGGING, next.verboseLogging)
            .apply()
        _configFlow.value = next
    }

    companion object {
        private const val PREFS_NAME = "obd_telemetry_daemon_prefs"

        private const val KEY_OBD_MAC = "obd_adapter_mac"
        private const val KEY_OBD_NAME = "obd_adapter_name"
        private const val KEY_IMPERIAL_UNITS = "use_imperial_units"
        private const val KEY_FAST_POLL_MS = "fast_poll_interval_ms"
        private const val KEY_SLOW_POLL_MS = "slow_poll_interval_ms"
        private const val KEY_ENGINE_OFF_SEC = "engine_off_timeout_sec"
        private const val KEY_TRIGGER_MACS = "trigger_bt_macs"
        private const val KEY_CAR_MODE_TRIGGER = "car_mode_trigger_enabled"
        private const val KEY_UPLOAD_INTERVAL_SEC = "upload_interval_sec"
        private const val KEY_MAX_CACHE_ROWS = "max_cache_rows"
        private const val KEY_MQTT_PROTOCOL = "mqtt_protocol"
        private const val KEY_MQTT_HOST = "mqtt_host"
        private const val KEY_MQTT_PORT = "mqtt_port"
        private const val KEY_MQTT_PREFIX = "mqtt_topic_prefix"
        private const val KEY_MQTT_CLIENT_ID = "mqtt_client_id"
        private const val KEY_MQTT_USERNAME = "mqtt_username"
        private const val KEY_MQTT_PASSWORD = "mqtt_password"
        private const val KEY_MTLS_ENABLED = "mtls_enabled"
        private const val KEY_MTLS_ALIAS = "mtls_cert_alias"
        private const val KEY_VERBOSE_LOGGING = "verbose_logging"

        @Volatile
        private var instance: DaemonPrefs? = null

        fun getInstance(context: Context): DaemonPrefs {
            return instance ?: synchronized(this) {
                instance ?: DaemonPrefs(context.applicationContext).also { instance = it }
            }
        }
    }
}
