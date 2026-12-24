package com.gcoffland.obdpublisher.config

import android.content.Context
import android.content.SharedPreferences
import com.gcoffland.obdpublisher.log.AppLogger
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.UUID

data class DaemonConfig(
    val obdAdapterMac: String = "",
    val obdAdapterName: String = "",
    val useImperialUnits: Boolean = true,
    val defaultNewMetricIntervalMs: Long = 0L,
    val optimizerMinObservationMinutes: Int = 20,
    val engineOffTimeoutSec: Int = 30,
    val triggerBtMacs: Set<String> = emptySet(),
    val carModeTriggerEnabled: Boolean = true,
    val rbeEnabled: Boolean = true,
    val rbeMaxSilenceSec: Int = 0,
    val uploadIntervalSec: Int = 10,
    val maxCacheRows: Int = 500_000,
    val mqttProtocol: String = DEFAULT_PROTOCOL,
    val mqttHost: String = "",
    val mqttPort: Int = DEFAULT_PORT,
    val mqttTopicPrefix: String = "",
    val mqttClientId: String = "",
    val mqttUsername: String = "",
    val mqttPassword: String = "",
    val mtlsEnabled: Boolean = false,
    val mtlsCertAlias: String = "",
    val verboseLogging: Boolean = false
) {
    val optimizerMinObservationMs: Long
        get() = optimizerMinObservationMinutes.coerceAtLeast(1) * 60_000L

    val rbeMaxSilenceMs: Long
        get() = rbeMaxSilenceSec.coerceAtLeast(0) * 1_000L

    fun buildBrokerUri(): String = Companion.buildBrokerUri(mqttProtocol, mqttHost, mqttPort)

    fun normalizedTopicPrefix(): String = mqttTopicPrefix.trim().trim('/')

    fun batchTopic(): String {
        val prefix = normalizedTopicPrefix()
        return if (prefix.isEmpty()) "batch" else "$prefix/batch"
    }

    fun testTopic(): String {
        val prefix = normalizedTopicPrefix()
        return if (prefix.isEmpty()) "test" else "$prefix/test"
    }

    fun isTlsScheme(): Boolean {
        val scheme = normalizedScheme(mqttProtocol, mqttHost)
        return scheme == "wss" || scheme == "ssl"
    }

    fun redactedSummary(): String = buildString {
        appendLine("obdAdapter=${if (obdAdapterMac.isBlank()) "unset" else "$obdAdapterName ($obdAdapterMac)"}")
        appendLine("units=${if (useImperialUnits) "IMPERIAL (°F, mph, psi, mi)" else "METRIC (°C, km/h, kPa, km)"}")
        appendLine("defaultNewMetricIntervalMs=$defaultNewMetricIntervalMs, optimizerMinObsMin=$optimizerMinObservationMinutes, engineOffTimeoutSec=$engineOffTimeoutSec")
        appendLine("triggerBtMacs=$triggerBtMacs, carModeTrigger=$carModeTriggerEnabled")
        appendLine("rbeEnabled=$rbeEnabled, rbeMaxSilenceSec=$rbeMaxSilenceSec, uploadIntervalSec=$uploadIntervalSec, maxCacheRows=$maxCacheRows")
        appendLine("brokerUri=${buildBrokerUri().ifEmpty { "(unset)" }}, topicPrefix=${normalizedTopicPrefix().ifEmpty { "(none)" }}, clientId=$mqttClientId")
        appendLine("mqttUsername=${if (mqttUsername.isBlank()) "(none)" else mqttUsername}, mqttPassword=${if (mqttPassword.isBlank()) "(empty)" else "***"}")
        appendLine("mtlsEnabled=$mtlsEnabled, mtlsCertAlias=${if (mtlsCertAlias.isBlank()) "(none)" else mtlsCertAlias}")
        append("verboseLogging=$verboseLogging")
    }

    companion object {
        const val DEFAULT_PROTOCOL = "tcp"
        const val DEFAULT_PORT = 1883

        val SUPPORTED_PROTOCOLS = listOf("tcp", "ssl", "ws", "wss")
        val STANDARD_PROTOCOL_PORTS = setOf(1883, 8883, 80, 443)

        val RBE_HEARTBEAT_OPTIONS: List<Pair<Int, String>> = listOf(
            0 to "Off (Pure RBE)",
            60 to "60s",
            300 to "300s"
        )

        fun labelForRbeHeartbeatSec(sec: Int): String {
            return RBE_HEARTBEAT_OPTIONS.firstOrNull { it.first == sec }?.second ?: "Off (Pure RBE)"
        }

        fun secForRbeHeartbeatLabel(label: String): Int {
            return RBE_HEARTBEAT_OPTIONS.firstOrNull {
                it.second.equals(label.trim(), ignoreCase = true)
            }?.first ?: 0
        }

        fun defaultPortForProtocol(protocol: String): Int = when (protocol.trim().lowercase()) {
            "ssl" -> 8883
            "ws" -> 80
            "wss" -> 443
            else -> 1883
        }

        fun normalizedScheme(protocolPref: String, hostPref: String = ""): String {
            var scheme = protocolPref.trim().lowercase().removeSuffix("://")
            if (scheme !in SUPPORTED_PROTOCOLS) {
                scheme = DEFAULT_PROTOCOL
            }
            val host = hostPref.trim()
            val schemeIdx = host.indexOf("://")
            if (schemeIdx >= 0) {
                val embedded = host.substring(0, schemeIdx).trim().lowercase()
                if (embedded in SUPPORTED_PROTOCOLS) {
                    scheme = embedded
                }
            }
            return scheme
        }

        /**
         * Normalizes protocol, host, and port into a clean Paho broker URI.
         * Returns "" if no broker host is configured.
         */
        fun buildBrokerUri(protocolPref: String, hostPref: String, portPref: Int): String {
            var scheme = protocolPref.trim().lowercase().removeSuffix("://")
            if (scheme !in SUPPORTED_PROTOCOLS) {
                scheme = DEFAULT_PROTOCOL
            }
            var host = hostPref.trim()
            val schemeIdx = host.indexOf("://")
            if (schemeIdx >= 0) {
                val embedded = host.substring(0, schemeIdx).trim().lowercase()
                if (embedded in SUPPORTED_PROTOCOLS) {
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
            var port = if (portPref in 1..65535) portPref else defaultPortForProtocol(scheme)
            val colonIdx = host.lastIndexOf(':')
            if (colonIdx > 0 && host.indexOf(':') == colonIdx) {
                host.substring(colonIdx + 1).trim().toIntOrNull()?.let { parsed ->
                    if (parsed in 1..65535) port = parsed
                }
                host = host.substring(0, colonIdx).trim()
            }
            if (host.isEmpty()) return ""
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

    private val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == KEY_ACTIVE_TRIGGER_SOURCES) return@OnSharedPreferenceChangeListener
        val updated = loadFromPrefs()
        AppLogger.setRedactedSecret(updated.mqttPassword)
        _configFlow.value = updated
    }

    init {
        if (prefs.getString(KEY_MQTT_CLIENT_ID, "").isNullOrBlank()) {
            val generated = "OBDPublisher-${UUID.randomUUID().toString().take(8)}"
            prefs.edit().putString(KEY_MQTT_CLIENT_ID, generated).apply()
        }
        val initial = loadFromPrefs()
        AppLogger.setRedactedSecret(initial.mqttPassword)
        _configFlow.value = initial
        prefs.registerOnSharedPreferenceChangeListener(listener)
    }

    private fun loadFromPrefs(): DaemonConfig {
        val clientId = prefs.getString(KEY_MQTT_CLIENT_ID, "")?.trim().orEmpty().ifEmpty {
            "OBDPublisher-${UUID.randomUUID().toString().take(8)}"
        }
        val protocolRaw = prefs.getString(KEY_MQTT_PROTOCOL, DaemonConfig.DEFAULT_PROTOCOL)
            ?.trim()?.lowercase().orEmpty()
        val protocol = if (protocolRaw in DaemonConfig.SUPPORTED_PROTOCOLS) {
            protocolRaw
        } else {
            DaemonConfig.DEFAULT_PROTOCOL
        }
        val defaultPort = DaemonConfig.defaultPortForProtocol(protocol)

        return DaemonConfig(
            obdAdapterMac = prefs.getString(KEY_OBD_MAC, "")?.trim().orEmpty(),
            obdAdapterName = prefs.getString(KEY_OBD_NAME, "")?.trim().orEmpty(),
            useImperialUnits = prefs.getBoolean(KEY_IMPERIAL_UNITS, true),
            defaultNewMetricIntervalMs = prefs.getLong(KEY_DEFAULT_NEW_METRIC_MS, 0L).coerceAtLeast(0L),
            optimizerMinObservationMinutes = prefs.getInt(KEY_OPTIMIZER_MIN_OBS_MIN, 20).coerceIn(1, 1440),
            engineOffTimeoutSec = prefs.getInt(KEY_ENGINE_OFF_SEC, 30).coerceAtLeast(5),
            triggerBtMacs = prefs.getStringSet(KEY_TRIGGER_MACS, emptySet())?.toSet() ?: emptySet(),
            carModeTriggerEnabled = prefs.getBoolean(KEY_CAR_MODE_TRIGGER, true),
            rbeEnabled = prefs.getBoolean(KEY_RBE_ENABLED, true),
            rbeMaxSilenceSec = prefs.getInt(KEY_RBE_MAX_SILENCE_SEC, 0).coerceAtLeast(0),
            uploadIntervalSec = prefs.getInt(KEY_UPLOAD_INTERVAL_SEC, 10).coerceAtLeast(0),
            maxCacheRows = prefs.getInt(KEY_MAX_CACHE_ROWS, 500_000).coerceAtLeast(1_000),
            mqttProtocol = protocol,
            mqttHost = prefs.getString(KEY_MQTT_HOST, "")?.trim().orEmpty(),
            mqttPort = prefs.getInt(KEY_MQTT_PORT, defaultPort).coerceIn(1, 65535),
            mqttTopicPrefix = prefs.getString(KEY_MQTT_PREFIX, "")?.trim().orEmpty(),
            mqttClientId = clientId,
            mqttUsername = prefs.getString(KEY_MQTT_USERNAME, "")?.trim().orEmpty(),
            mqttPassword = prefs.getString(KEY_MQTT_PASSWORD, "").orEmpty(),
            mtlsEnabled = prefs.getBoolean(KEY_MTLS_ENABLED, false),
            mtlsCertAlias = prefs.getString(KEY_MTLS_ALIAS, "")?.trim().orEmpty(),
            verboseLogging = prefs.getBoolean(KEY_VERBOSE_LOGGING, false)
        )
    }

    fun update(transform: (DaemonConfig) -> DaemonConfig) {
        val next = transform(current)
        val cleanProtocol = next.mqttProtocol.trim().lowercase().let {
            if (it in DaemonConfig.SUPPORTED_PROTOCOLS) it else DaemonConfig.DEFAULT_PROTOCOL
        }
        val normalized = next.copy(mqttProtocol = cleanProtocol)
        AppLogger.setRedactedSecret(normalized.mqttPassword)
        prefs.edit()
            .putString(KEY_OBD_MAC, normalized.obdAdapterMac.trim())
            .putString(KEY_OBD_NAME, normalized.obdAdapterName.trim())
            .putBoolean(KEY_IMPERIAL_UNITS, normalized.useImperialUnits)
            .putLong(KEY_DEFAULT_NEW_METRIC_MS, normalized.defaultNewMetricIntervalMs.coerceAtLeast(0L))
            .putInt(KEY_OPTIMIZER_MIN_OBS_MIN, normalized.optimizerMinObservationMinutes.coerceIn(1, 1440))
            .putInt(KEY_ENGINE_OFF_SEC, normalized.engineOffTimeoutSec.coerceAtLeast(5))
            .putStringSet(KEY_TRIGGER_MACS, normalized.triggerBtMacs)
            .putBoolean(KEY_CAR_MODE_TRIGGER, normalized.carModeTriggerEnabled)
            .putBoolean(KEY_RBE_ENABLED, normalized.rbeEnabled)
            .putInt(KEY_RBE_MAX_SILENCE_SEC, normalized.rbeMaxSilenceSec.coerceAtLeast(0))
            .putInt(KEY_UPLOAD_INTERVAL_SEC, normalized.uploadIntervalSec.coerceAtLeast(0))
            .putInt(KEY_MAX_CACHE_ROWS, normalized.maxCacheRows.coerceAtLeast(1_000))
            .putString(KEY_MQTT_PROTOCOL, normalized.mqttProtocol)
            .putString(KEY_MQTT_HOST, normalized.mqttHost.trim())
            .putInt(KEY_MQTT_PORT, normalized.mqttPort.coerceIn(1, 65535))
            .putString(KEY_MQTT_PREFIX, normalized.mqttTopicPrefix.trim())
            .putString(KEY_MQTT_CLIENT_ID, normalized.mqttClientId.trim())
            .putString(KEY_MQTT_USERNAME, normalized.mqttUsername.trim())
            .putString(KEY_MQTT_PASSWORD, normalized.mqttPassword)
            .putBoolean(KEY_MTLS_ENABLED, normalized.mtlsEnabled)
            .putString(KEY_MTLS_ALIAS, normalized.mtlsCertAlias.trim())
            .putBoolean(KEY_VERBOSE_LOGGING, normalized.verboseLogging)
            .apply()
        _configFlow.value = normalized
    }

    fun loadActiveTriggerSources(): Set<String> {
        return prefs.getStringSet(KEY_ACTIVE_TRIGGER_SOURCES, emptySet())?.toSet() ?: emptySet()
    }

    fun saveActiveTriggerSources(sources: Set<String>) {
        prefs.edit().putStringSet(KEY_ACTIVE_TRIGGER_SOURCES, sources).apply()
    }

    companion object {
        private const val PREFS_NAME = "obd_publisher_prefs"

        private const val KEY_OBD_MAC = "obd_adapter_mac"
        private const val KEY_OBD_NAME = "obd_adapter_name"
        private const val KEY_IMPERIAL_UNITS = "use_imperial_units"
        private const val KEY_DEFAULT_NEW_METRIC_MS = "default_new_metric_interval_ms"
        private const val KEY_OPTIMIZER_MIN_OBS_MIN = "optimizer_min_observation_minutes"
        private const val KEY_ENGINE_OFF_SEC = "engine_off_timeout_sec"
        private const val KEY_TRIGGER_MACS = "trigger_bt_macs"
        private const val KEY_CAR_MODE_TRIGGER = "car_mode_trigger_enabled"
        private const val KEY_RBE_ENABLED = "rbe_enabled"
        private const val KEY_RBE_MAX_SILENCE_SEC = "rbe_max_silence_sec"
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
        private const val KEY_ACTIVE_TRIGGER_SOURCES = "active_trigger_sources"

        @Volatile
        private var instance: DaemonPrefs? = null

        fun getInstance(context: Context): DaemonPrefs {
            return instance ?: synchronized(this) {
                instance ?: DaemonPrefs(context.applicationContext).also { instance = it }
            }
        }
    }
}
