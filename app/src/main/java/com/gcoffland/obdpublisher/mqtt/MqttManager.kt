package com.gcoffland.obdpublisher.mqtt

import android.content.Context
import android.security.KeyChain
import com.gcoffland.obdpublisher.config.DaemonConfig
import com.gcoffland.obdpublisher.log.AppLogger
import com.gcoffland.obdpublisher.log.LogCategory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.eclipse.paho.client.mqttv3.IMqttDeliveryToken
import org.eclipse.paho.client.mqttv3.MqttAsyncClient
import org.eclipse.paho.client.mqttv3.MqttCallbackExtended
import org.eclipse.paho.client.mqttv3.MqttConnectOptions
import org.eclipse.paho.client.mqttv3.MqttMessage
import org.eclipse.paho.client.mqttv3.persist.MemoryPersistence
import java.net.Socket
import java.security.Principal
import java.security.PrivateKey
import java.security.cert.X509Certificate
import javax.net.ssl.KeyManager
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.X509ExtendedKeyManager

enum class MqttConnectionState {
    DISCONNECTED,
    CONNECTING,
    CONNECTED,
    ERROR
}

data class MtlsDiagnosticInfo(
    val brokerUri: String,
    val isTlsScheme: Boolean,
    val mtlsEnabled: Boolean,
    val alias: String,
    val keyChainLoaded: Boolean = false,
    val keyAlgorithm: String = "N/A",
    val chainLength: Int = 0,
    val subjectDn: String = "N/A",
    val issuerDn: String = "N/A",
    val keyChainError: String? = null,
    @Volatile var handshakeRequestedCert: Boolean = false
) {
    fun formatReport(): String = buildString {
        appendLine("--- TLS / mTLS Diagnostics ---")
        appendLine("Broker URI: ${brokerUri.ifBlank { "(not configured)" }}")
        appendLine("mTLS Enabled: $mtlsEnabled, Alias: ${alias.ifBlank { "(none)" }}")
        append("KeyChain Loaded: $keyChainLoaded")
        if (keyChainLoaded) {
            append(" (Key: $keyAlgorithm, Chain len: $chainLength, Subject: $subjectDn, Issuer: $issuerDn)")
        } else if (!keyChainError.isNullOrBlank()) {
            append(" (Reason: $keyChainError)")
        }
        appendLine()
        append("TLS Handshake Requested Client Cert (chooseClientAlias called): $handshakeRequestedCert")
    }
}

private data class PreparedMtlsBundle(
    val socketFactory: SSLSocketFactory?,
    val diagnostics: MtlsDiagnosticInfo
)

data class MqttTestResult(
    val success: Boolean,
    val title: String,
    val message: String
)

class MqttManager private constructor(private val appContext: Context) {

    private val mutex = Mutex()
    private var client: MqttAsyncClient? = null
    private var connectedSignature: String = ""
    private var activeMtlsDiagnostics: MtlsDiagnosticInfo? = null

    private val _stateFlow = MutableStateFlow(MqttConnectionState.DISCONNECTED)
    val stateFlow: StateFlow<MqttConnectionState> = _stateFlow.asStateFlow()

    private val _lastErrorFlow = MutableStateFlow<String?>(null)
    val lastErrorFlow: StateFlow<String?> = _lastErrorFlow.asStateFlow()

    private fun configSignature(cfg: DaemonConfig): String {
        return listOf(
            cfg.buildBrokerUri(),
            cfg.mqttClientId,
            cfg.mqttUsername,
            cfg.mqttPassword.hashCode().toString(),
            cfg.mtlsEnabled.toString(),
            cfg.mtlsCertAlias
        ).joinToString("|")
    }

    /**
     * Publishes a QoS 1, non-retained batch message to <prefix>/batch and blocks until PUBACK.
     * Throws on network/auth/TLS error so callers keep rows safely in Room SQLite.
     */
    suspend fun publishBatchAwaitAck(
        config: DaemonConfig,
        payloadBytes: ByteArray,
        rowCount: Int
    ) = withContext(Dispatchers.IO) {
        mutex.withLock {
            val activeClient = ensureConnectedLocked(config)
            val topic = config.batchTopic()
            if (config.verboseLogging) {
                AppLogger.d(
                    LogCategory.MQTT,
                    "Publishing batch ($rowCount rows, ${payloadBytes.size} bytes) to '$topic' " +
                        "payload=${String(payloadBytes, Charsets.UTF_8)}"
                )
            }
            val token = activeClient.publish(topic, payloadBytes, QOS_AT_LEAST_ONCE, RETAIN_FALSE)
            token.waitForCompletion(PUBLISH_ACK_TIMEOUT_MS)
        }
    }

    suspend fun disconnectCleanly() = withContext(Dispatchers.IO) {
        mutex.withLock {
            closeClientLocked()
            _stateFlow.value = MqttConnectionState.DISCONNECTED
        }
    }

    private fun ensureConnectedLocked(config: DaemonConfig): MqttAsyncClient {
        val brokerUri = config.buildBrokerUri()
        if (brokerUri.isBlank()) {
            val msg = "MQTT broker host is not configured. Enter a Broker Host in Settings."
            _stateFlow.value = MqttConnectionState.ERROR
            _lastErrorFlow.value = msg
            throw IllegalStateException(msg)
        }

        val desiredSig = configSignature(config)
        val existing = client
        if (existing != null && connectedSignature == desiredSig && existing.isConnected) {
            return existing
        }

        closeClientLocked()
        _stateFlow.value = MqttConnectionState.CONNECTING

        val (options, mtlsDiag) = buildConnectOptions(config)
        activeMtlsDiagnostics = mtlsDiag

        AppLogger.i(
            LogCategory.MQTT,
            "Connecting MQTT v3.1.1 client='${config.mqttClientId}' to '$brokerUri' " +
                "(user=${config.mqttUsername.ifBlank { "(none)" }}, mTLS=${config.mtlsEnabled}, alias=${config.mtlsCertAlias.ifBlank { "(none)" }})"
        )

        val created = MqttAsyncClient(brokerUri, config.mqttClientId, MemoryPersistence())
        created.setCallback(object : MqttCallbackExtended {
            override fun connectComplete(reconnect: Boolean, serverURI: String?) {
                _stateFlow.value = MqttConnectionState.CONNECTED
                _lastErrorFlow.value = null
                AppLogger.i(
                    LogCategory.MQTT,
                    "MQTT connected (reconnect=$reconnect, serverURI=$serverURI, " +
                        "certRequested=${activeMtlsDiagnostics?.handshakeRequestedCert})"
                )
            }

            override fun connectionLost(cause: Throwable?) {
                _stateFlow.value = MqttConnectionState.DISCONNECTED
                _lastErrorFlow.value = cause?.message
                AppLogger.w(
                    LogCategory.MQTT,
                    "MQTT connection lost: ${cause?.message ?: "EOF"}",
                    cause
                )
            }

            override fun messageArrived(topic: String?, message: MqttMessage?) = Unit

            override fun deliveryComplete(token: IMqttDeliveryToken?) = Unit
        })

        try {
            created.connect(options).waitForCompletion(CONNECT_TIMEOUT_MS)
            client = created
            connectedSignature = desiredSig
            _stateFlow.value = MqttConnectionState.CONNECTED
            _lastErrorFlow.value = null
            if (config.isTlsScheme()) {
                AppLogger.i(
                    LogCategory.MTLS,
                    "TLS handshake state after connect: handshakeRequestedCert=${mtlsDiag.handshakeRequestedCert}"
                )
            }
            return created
        } catch (t: Throwable) {
            _stateFlow.value = MqttConnectionState.ERROR
            _lastErrorFlow.value = t.message ?: t.toString()
            AppLogger.e(
                LogCategory.MQTT,
                "MQTT connect failed to '$brokerUri' (handshakeRequestedCert=${mtlsDiag.handshakeRequestedCert}): ${t.message}",
                t
            )
            runCatching { created.close() }
            throw t
        }
    }

    private fun closeClientLocked() {
        val old = client
        client = null
        connectedSignature = ""
        if (old != null) {
            try {
                if (old.isConnected) {
                    old.disconnectForcibly(2_000L, 2_000L)
                }
            } catch (_: Throwable) {
            }
            try {
                old.close()
            } catch (_: Throwable) {
            }
        }
    }

    private fun buildConnectOptions(config: DaemonConfig): Pair<MqttConnectOptions, MtlsDiagnosticInfo> {
        val options = MqttConnectOptions().apply {
            // Explicitly pin MQTT 3.1.1 to avoid Eclipse Paho Issue #481 on wss://
            mqttVersion = MqttConnectOptions.MQTT_VERSION_3_1_1
            isCleanSession = true
            isAutomaticReconnect = false
            connectionTimeout = 15
            keepAliveInterval = 45
            maxInflight = 20
        }

        if (config.mqttUsername.isNotBlank()) {
            options.userName = config.mqttUsername.trim()
            options.password = config.mqttPassword.toCharArray()
        }

        val bundle = prepareMtlsBundle(config)
        if (bundle.socketFactory != null) {
            options.socketFactory = bundle.socketFactory
        }
        return options to bundle.diagnostics
    }

    /**
     * Hardware-backed Android KeyChain mTLS setup using X509ExtendedKeyManager
     * overriding BOTH chooseClientAlias and chooseEngineClientAlias unconditionally
     * so Android Conscrypt always presents the selected client certificate during TLS handshakes.
     */
    private fun prepareMtlsBundle(config: DaemonConfig): PreparedMtlsBundle {
        val brokerUri = config.buildBrokerUri()
        val isTls = config.isTlsScheme()
        val alias = config.mtlsCertAlias.trim()

        if (!isTls) {
            return PreparedMtlsBundle(
                socketFactory = null,
                diagnostics = MtlsDiagnosticInfo(
                    brokerUri = brokerUri,
                    isTlsScheme = false,
                    mtlsEnabled = config.mtlsEnabled,
                    alias = alias,
                    keyChainError = "Non-TLS broker protocol (${config.mqttProtocol})"
                )
            )
        }

        if (!config.mtlsEnabled) {
            return PreparedMtlsBundle(
                socketFactory = null,
                diagnostics = MtlsDiagnosticInfo(
                    brokerUri = brokerUri,
                    isTlsScheme = true,
                    mtlsEnabled = false,
                    alias = alias,
                    keyChainError = "mTLS disabled in Settings"
                )
            )
        }

        if (alias.isEmpty()) {
            return PreparedMtlsBundle(
                socketFactory = null,
                diagnostics = MtlsDiagnosticInfo(
                    brokerUri = brokerUri,
                    isTlsScheme = true,
                    mtlsEnabled = true,
                    alias = "",
                    keyChainError = "No client certificate alias selected"
                )
            )
        }

        return try {
            val privateKey: PrivateKey? = KeyChain.getPrivateKey(appContext, alias)
            val certChain: Array<X509Certificate>? = KeyChain.getCertificateChain(appContext, alias)

            if (privateKey == null || certChain.isNullOrEmpty()) {
                val reason = "KeyChain returned null key or empty certificate chain for alias '$alias'"
                AppLogger.e(LogCategory.MTLS, reason)
                return PreparedMtlsBundle(
                    socketFactory = null,
                    diagnostics = MtlsDiagnosticInfo(
                        brokerUri = brokerUri,
                        isTlsScheme = true,
                        mtlsEnabled = true,
                        alias = alias,
                        keyChainError = reason
                    )
                )
            }

            val leaf = certChain[0]
            val diag = MtlsDiagnosticInfo(
                brokerUri = brokerUri,
                isTlsScheme = true,
                mtlsEnabled = true,
                alias = alias,
                keyChainLoaded = true,
                keyAlgorithm = privateKey.algorithm ?: "Unknown",
                chainLength = certChain.size,
                subjectDn = leaf.subjectX500Principal.name,
                issuerDn = leaf.issuerX500Principal.name
            )

            AppLogger.i(
                LogCategory.MTLS,
                "Loaded KeyChain identity alias='$alias' alg=${diag.keyAlgorithm} " +
                    "chainLen=${diag.chainLength} subject='${diag.subjectDn}' issuer='${diag.issuerDn}'"
            )

            val extendedKeyManager = object : X509ExtendedKeyManager() {
                override fun getClientAliases(keyType: String?, issuers: Array<out Principal>?): Array<String> =
                    arrayOf(alias)

                override fun chooseClientAlias(
                    keyType: Array<out String>?,
                    issuers: Array<out Principal>?,
                    socket: Socket?
                ): String {
                    diag.handshakeRequestedCert = true
                    return alias
                }

                override fun chooseEngineClientAlias(
                    keyType: Array<out String>?,
                    issuers: Array<out Principal>?,
                    engine: SSLEngine?
                ): String {
                    diag.handshakeRequestedCert = true
                    return alias
                }

                override fun getServerAliases(keyType: String?, issuers: Array<out Principal>?): Array<String>? =
                    null

                override fun chooseServerAlias(
                    keyType: String?,
                    issuers: Array<out Principal>?,
                    socket: Socket?
                ): String? = null

                override fun chooseEngineServerAlias(
                    keyType: String?,
                    issuers: Array<out Principal>?,
                    engine: SSLEngine?
                ): String? = null

                override fun getCertificateChain(requestedAlias: String?): Array<X509Certificate>? {
                    return if (requestedAlias == null || requestedAlias == alias) certChain else null
                }

                override fun getPrivateKey(requestedAlias: String?): PrivateKey? {
                    return if (requestedAlias == null || requestedAlias == alias) privateKey else null
                }
            }

            val sslContext = SSLContext.getInstance("TLS")
            // Pass null for TrustManager[] to preserve Android's default system CA trust store
            sslContext.init(arrayOf<KeyManager>(extendedKeyManager), null, null)

            PreparedMtlsBundle(
                socketFactory = sslContext.socketFactory,
                diagnostics = diag
            )
        } catch (t: Throwable) {
            AppLogger.e(LogCategory.MTLS, "Failed to initialize KeyChain mTLS for alias '$alias'", t)
            PreparedMtlsBundle(
                socketFactory = null,
                diagnostics = MtlsDiagnosticInfo(
                    brokerUri = brokerUri,
                    isTlsScheme = true,
                    mtlsEnabled = true,
                    alias = alias,
                    keyChainError = t.toString()
                )
            )
        }
    }

    /**
     * Standalone diagnostic connection test publishing {"ts": <now>, "val": "connection_test"}
     * to <topic_prefix>/test with full TLS/mTLS diagnostics report.
     */
    suspend fun runConnectionTest(config: DaemonConfig): MqttTestResult =
        withContext(Dispatchers.IO) {
            val brokerUri = config.buildBrokerUri()
            if (brokerUri.isBlank()) {
                return@withContext MqttTestResult(
                    success = false,
                    title = "MQTT Test Failed",
                    message = "No MQTT Broker Host configured. Enter a Broker Host in the Settings tab first."
                )
            }

            val testTopic = config.testTopic()
            val testClientId = "${config.mqttClientId}-test-${System.currentTimeMillis() % 10000}"

            val (options, mtlsDiag) = buildConnectOptions(config)
            var testClient: MqttAsyncClient? = null
            try {
                AppLogger.i(LogCategory.MQTT, "Starting Test MQTT Connection to '$brokerUri' topic='$testTopic'")
                testClient = MqttAsyncClient(brokerUri, testClientId, MemoryPersistence())
                testClient.connect(options).waitForCompletion(CONNECT_TIMEOUT_MS)

                val payload = BatchPayloadSerializer.buildConnectionTestPayload()
                testClient.publish(testTopic, payload, QOS_AT_LEAST_ONCE, RETAIN_FALSE)
                    .waitForCompletion(PUBLISH_ACK_TIMEOUT_MS)

                runCatching { testClient.disconnect().waitForCompletion(3_000L) }

                val msg = buildString {
                    appendLine("SUCCESS! Connected and published to $brokerUri")
                    appendLine("Topic: $testTopic (QoS 1 PUBACK verified)")
                    appendLine()
                    append(mtlsDiag.formatReport())
                }
                AppLogger.i(LogCategory.MQTT, "Test MQTT Connection SUCCEEDED to $brokerUri")
                MqttTestResult(success = true, title = "MQTT Connection Test", message = msg)
            } catch (t: Throwable) {
                AppLogger.e(LogCategory.MQTT, "Test MQTT Connection FAILED to $brokerUri", t)
                val errMsg = buildString {
                    appendLine("Broker: $brokerUri")
                    appendLine(t.toString())
                    var cause = t.cause
                    var depth = 0
                    while (cause != null && depth < 4) {
                        appendLine()
                        appendLine("Caused by:")
                        appendLine(cause.toString())
                        cause = cause.cause
                        depth++
                    }
                    appendLine()
                    append(mtlsDiag.formatReport())
                }
                MqttTestResult(success = false, title = "MQTT Test Failed", message = errMsg)
            } finally {
                runCatching {
                    if (testClient?.isConnected == true) {
                        testClient.disconnectForcibly(1_000L, 1_000L)
                    }
                }
                runCatching { testClient?.close() }
            }
        }

    companion object {
        private const val QOS_AT_LEAST_ONCE = 1
        private const val RETAIN_FALSE = false
        private const val CONNECT_TIMEOUT_MS = 15_000L
        private const val PUBLISH_ACK_TIMEOUT_MS = 15_000L

        @Volatile
        private var instance: MqttManager? = null

        fun getInstance(context: Context): MqttManager {
            return instance ?: synchronized(this) {
                instance ?: MqttManager(context.applicationContext).also { instance = it }
            }
        }
    }
}
