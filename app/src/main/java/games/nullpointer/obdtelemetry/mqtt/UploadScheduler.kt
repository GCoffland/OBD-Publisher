package games.nullpointer.obdtelemetry.mqtt

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import games.nullpointer.obdtelemetry.config.DaemonConfig
import games.nullpointer.obdtelemetry.config.DaemonPrefs
import games.nullpointer.obdtelemetry.db.TelemetryRepository
import games.nullpointer.obdtelemetry.log.AppLogger
import games.nullpointer.obdtelemetry.log.LogCategory
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Decoupled upload & burst scheduler draining Room SQLite pending_readings to MQTT:
 * - uploadIntervalSec == 0 (Continuous / Real-Time): flushes as soon as readings arrive (~250ms micro-window).
 * - uploadIntervalSec > 0 (Burst Mode): accumulates locally in SQLite and drains every uploadIntervalSec seconds.
 * - Rows are deleted from Room ONLY after QoS 1 PUBACK succeeds.
 */
class UploadScheduler private constructor(private val appContext: Context) {

    private val prefs = DaemonPrefs.getInstance(appContext)
    private val repository = TelemetryRepository.getInstance(appContext)
    private val mqttManager = MqttManager.getInstance(appContext)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val drainMutex = Mutex()
    private var loopJob: Job? = null
    private var networkCallbackRegistered = false

    private val wakeSignal = MutableSharedFlow<Unit>(
        replay = 1,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )

    private val _isFlushingFlow = MutableStateFlow(false)
    val isFlushingFlow: StateFlow<Boolean> = _isFlushingFlow.asStateFlow()

    private val connectivityManager =
        appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager

    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            AppLogger.i(LogCategory.UPLOAD, "Network connectivity available — waking upload scheduler")
            wakeSignal.tryEmit(Unit)
        }
    }

    fun start() {
        synchronized(this) {
            if (loopJob?.isActive == true) return
            registerNetworkListener()
            loopJob = scope.launch {
                runSchedulerLoop()
            }
            scope.launch {
                repository.newDataSignal.collect {
                    if (prefs.current.uploadIntervalSec == 0) {
                        wakeSignal.tryEmit(Unit)
                    }
                }
            }
        }
    }

    fun stop() {
        synchronized(this) {
            loopJob?.cancel()
            loopJob = null
            unregisterNetworkListener()
        }
    }

    private suspend fun runSchedulerLoop() {
        AppLogger.i(LogCategory.UPLOAD, "UploadScheduler started (interval=${prefs.current.uploadIntervalSec}s)")
        while (kotlin.coroutines.coroutineContext.isActive) {
            val cfg = prefs.current
            val intervalSec = cfg.uploadIntervalSec
            if (intervalSec == 0) {
                // Continuous mode: wait for data/network wake or 1s fallback poll, then micro-batch 250ms
                withTimeoutOrNull(1_000L) {
                    wakeSignal.collect { return@collect }
                }
                delay(250L)
            } else {
                // Burst mode: wake every uploadIntervalSec (or earlier if manual flush / network return)
                withTimeoutOrNull(intervalSec * 1_000L) {
                    wakeSignal.collect { return@collect }
                }
            }

            try {
                drainQueueOnce(prefs.current)
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                AppLogger.w(LogCategory.UPLOAD, "Upload cycle paused due to error: ${t.message}")
                delay(3_000L)
            }
        }
    }

    /**
     * Drains all currently pending rows in SQLite in chunks of up to 200 readings per QoS 1 publish.
     * Used by both periodic background bursts, "Flush Cache Now", and final 15s shutdown grace flush.
     */
    suspend fun flushNow(graceTimeoutMs: Long = 15_000L): Int {
        val cfg = prefs.current
        AppLogger.i(LogCategory.UPLOAD, "Triggered immediate SQLite queue flush (timeout=${graceTimeoutMs}ms)")
        val flushed = withTimeoutOrNull(graceTimeoutMs) {
            drainQueueOnce(cfg)
        } ?: 0
        AppLogger.i(LogCategory.UPLOAD, "Immediate flush finished: $flushed rows delivered & acked")
        return flushed
    }

    private suspend fun drainQueueOnce(config: DaemonConfig): Int = drainMutex.withLock {
        val pendingInitial = repository.getPendingCount()
        if (pendingInitial <= 0L) return 0

        if (!isNetworkValidated()) {
            AppLogger.d(
                LogCategory.UPLOAD,
                "Offline ($pendingInitial rows safely buffered in SQLite); waiting for network"
            )
            return 0
        }

        _isFlushingFlow.value = true
        var rowsAckedThisDrain = 0
        try {
            while (kotlin.coroutines.coroutineContext.isActive) {
                val batch = repository.peekBatch(TelemetryRepository.MAX_BATCH_SIZE)
                if (batch.isEmpty()) break

                val payloadBytes = BatchPayloadSerializer.serializeToBytes(batch)
                mqttManager.publishBatchAwaitAck(config, payloadBytes, batch.size)

                // Guaranteed delivery: delete ONLY after QoS 1 PUBACK completed above
                val ids = batch.map { it.id }
                repository.markBatchAcked(ids)
                rowsAckedThisDrain += batch.size
            }
            if (rowsAckedThisDrain > 0) {
                val remaining = repository.getPendingCount()
                AppLogger.i(
                    LogCategory.UPLOAD,
                    "Flushed $rowsAckedThisDrain readings via QoS 1 to '${config.batchTopic()}' (remaining in SQLite: $remaining)"
                )
            }
            return rowsAckedThisDrain
        } finally {
            _isFlushingFlow.value = false
        }
    }

    private fun isNetworkValidated(): Boolean {
        val cm = connectivityManager ?: return true
        val active = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(active) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    private fun registerNetworkListener() {
        if (networkCallbackRegistered) return
        try {
            connectivityManager?.registerDefaultNetworkCallback(networkCallback)
            networkCallbackRegistered = true
        } catch (_: Exception) {
        }
    }

    private fun unregisterNetworkListener() {
        if (!networkCallbackRegistered) return
        try {
            connectivityManager?.unregisterNetworkCallback(networkCallback)
        } catch (_: Exception) {
        }
        networkCallbackRegistered = false
    }

    companion object {
        @Volatile
        private var instance: UploadScheduler? = null

        fun getInstance(context: Context): UploadScheduler {
            return instance ?: synchronized(this) {
                instance ?: UploadScheduler(context.applicationContext).also { instance = it }
            }
        }
    }
}
