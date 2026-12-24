package com.gcoffland.obdpublisher.service

import android.Manifest
import android.app.ForegroundServiceStartNotAllowedException
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.gcoffland.obdpublisher.R
import com.gcoffland.obdpublisher.config.DaemonPrefs
import com.gcoffland.obdpublisher.db.TelemetryRepository
import com.gcoffland.obdpublisher.log.AppLogger
import com.gcoffland.obdpublisher.log.LogCategory
import com.gcoffland.obdpublisher.mqtt.MqttManager
import com.gcoffland.obdpublisher.mqtt.UploadScheduler
import com.gcoffland.obdpublisher.obd.ObdLiveStats
import com.gcoffland.obdpublisher.obd.ObdPoller
import com.gcoffland.obdpublisher.ui.MainActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.text.NumberFormat
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

class TelemetryService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val isShuttingDown = AtomicBoolean(false)
    private var isRunningSession = false

    private lateinit var prefs: DaemonPrefs
    private lateinit var repository: TelemetryRepository
    private lateinit var mqttManager: MqttManager
    private lateinit var uploadScheduler: UploadScheduler

    private var obdPoller: ObdPoller? = null
    private var heartbeatJob: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onCreate() {
        super.onCreate()
        AppLogger.init(this)
        prefs = DaemonPrefs.getInstance(this)
        repository = TelemetryRepository.getInstance(this)
        mqttManager = MqttManager.getInstance(this)
        uploadScheduler = UploadScheduler.getInstance(this)
        ensureNotificationChannel()
        logPermissionsAudit()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action ?: ACTION_START
        val reason = intent?.getStringExtra(EXTRA_TRIGGER_REASON) ?: "System Restart"

        when (action) {
            ACTION_START -> handleStartRequest(reason)
            ACTION_STOP_GRACEFUL -> handleGracefulStop(reason)
            ACTION_FLUSH_NOW -> {
                serviceScope.launch {
                    uploadScheduler.flushNow(15_000L)
                }
            }
        }
        return START_NOT_STICKY
    }

    private fun handleStartRequest(triggerReason: String) {
        if (isShuttingDown.get()) {
            AppLogger.w(LogCategory.SERVICE, "Ignoring start request ('$triggerReason') while shutting down")
            return
        }

        if (!promoteToForeground(triggerReason)) {
            stopSelf()
            return
        }

        if (isRunningSession) {
            AppLogger.i(LogCategory.SERVICE, "TelemetryService already active; updated trigger='$triggerReason'")
            DaemonStateStore.update { it.copy(activeTrigger = triggerReason) }
            updateForegroundNotification()
            return
        }

        isRunningSession = true
        AppLogger.i(LogCategory.SERVICE, "Starting OBD Publisher session (trigger='$triggerReason')")
        acquireWakeLock()

        DaemonStateStore.update {
            it.copy(
                phase = DaemonPhase.CONNECTING_OBD,
                activeTrigger = triggerReason,
                statusDetail = "Connecting to OBD adapter...",
                obdStats = ObdLiveStats()
            )
        }
        updateForegroundNotification()

        uploadScheduler.start()

        val poller = ObdPoller(
            context = applicationContext,
            configProvider = { prefs.current },
            onReadingsCaptured = { readings ->
                repository.enqueueReadings(readings, prefs.current.maxCacheRows)
            },
            onStatsUpdated = { stats ->
                DaemonStateStore.update { curr ->
                    val nextPhase = when {
                        curr.phase == DaemonPhase.FLUSHING -> DaemonPhase.FLUSHING
                        stats.connected -> DaemonPhase.STREAMING
                        else -> curr.phase
                    }
                    curr.copy(
                        phase = nextPhase,
                        statusDetail = if (stats.connected) {
                            "Streaming (${stats.supportedPidCount} PIDs @ ${String.format(Locale.US, "%.1f", stats.pollRateHz)} Hz)"
                        } else {
                            curr.statusDetail
                        },
                        obdStats = stats
                    )
                }
                updateForegroundNotification()
            },
            onEngineOffDetected = { offReason ->
                AppLogger.i(LogCategory.SERVICE, "Auto-stopping service: $offReason")
                serviceScope.launch {
                    performGracefulShutdown(offReason)
                }
            }
        )
        obdPoller = poller
        poller.start(serviceScope)
        startHeartbeatLoop()
    }

    private fun handleGracefulStop(stopReason: String) {
        AppLogger.i(LogCategory.SERVICE, "Received stop request: $stopReason")
        serviceScope.launch {
            performGracefulShutdown(stopReason)
        }
    }

    private suspend fun performGracefulShutdown(reason: String) {
        if (!isShuttingDown.compareAndSet(false, true)) return
        try {
            prefs.saveActiveTriggerSources(emptySet())
            DaemonStateStore.update {
                it.copy(
                    phase = DaemonPhase.FLUSHING,
                    statusDetail = "Flushing RBE corners & SQLite queue ($reason)..."
                )
            }
            updateForegroundNotification()

            heartbeatJob?.cancel()
            heartbeatJob = null

            // MUST finish flushing end-of-ride RBE plateau corners & Proven Bounds to SQLite before MQTT flush!
            val activePoller = obdPoller
            obdPoller = null
            activePoller?.stopAndAwaitFinalFlush()

            // Final 15-second grace flush of local SQLite queue
            try {
                uploadScheduler.flushNow(graceTimeoutMs = 15_000L)
            } catch (t: Throwable) {
                AppLogger.w(LogCategory.UPLOAD, "Final flush ended early: ${t.message}")
            }

            uploadScheduler.stop()
            mqttManager.disconnectCleanly()
        } finally {
            releaseWakeLock()
            isRunningSession = false
            isShuttingDown.set(false)
            DaemonStateStore.resetToIdle("Stopped ($reason)")
            try {
                stopForeground(STOP_FOREGROUND_REMOVE)
            } catch (_: Exception) {
            }
            AppLogger.i(LogCategory.SERVICE, "OBD Publisher stopped cleanly ($reason). Idle battery = 0%.")
            stopSelf()
        }
    }

    private fun startHeartbeatLoop() {
        heartbeatJob?.cancel()
        heartbeatJob = serviceScope.launch {
            while (isActive) {
                delay(10_000L)
                renewWakeLockIfNeeded()
                val runtime = DaemonStateStore.current
                val pending = runCatching { repository.getPendingCount() }.getOrDefault(-1L)
                val ackedRows = repository.totalRowsAckedFlow.value
                val ackedBatches = repository.totalBatchesAckedFlow.value
                val mqttState = mqttManager.stateFlow.value
                val stats = runtime.obdStats

                AppLogger.i(
                    LogCategory.SERVICE,
                    "HEARTBEAT | phase=${runtime.phase} | " +
                        "Poll(hz=${String.format(Locale.US, "%.1f", stats.pollRateHz)}, " +
                        "max=${stats.maxSpeedMetricsCount}, timed=${stats.timedMetricsCount}, " +
                        "static=${stats.staticMetricsCount}, off=${stats.disabledMetricsCount}, " +
                        "elmErrors=${stats.elmErrorCount}) | " +
                        "RBE(raw=${stats.rbeRawPolledCount}, queued=${stats.rbeQueuedCount}, " +
                        "suppressed=${stats.rbeSuppressedCount}, saved=${String.format(Locale.US, "%.1f%%", stats.rbeSavedPercent)}) | " +
                        "SQLite(pending=$pending) | " +
                        "MQTT(state=$mqttState, batchesAcked=$ackedBatches, rowsAcked=$ackedRows)"
                )
                updateForegroundNotification(cachedPendingOverride = pending)
            }
        }
    }

    private fun promoteToForeground(reason: String): Boolean {
        val notification = buildNotification(cachedPendingOverride = null)
        return try {
            ServiceCompat.startForeground(
                this,
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
            )
            true
        } catch (fgsEx: ForegroundServiceStartNotAllowedException) {
            AppLogger.e(
                LogCategory.SERVICE,
                "Android blocked foreground service start ('$reason'): ${fgsEx.message}",
                fgsEx
            )
            false
        } catch (secEx: SecurityException) {
            AppLogger.e(
                LogCategory.SERVICE,
                "Missing connectedDevice / BLUETOOTH_CONNECT permission for FGS ('$reason'): ${secEx.message}",
                secEx
            )
            false
        } catch (t: Throwable) {
            AppLogger.e(LogCategory.SERVICE, "Failed to enter foreground ('$reason')", t)
            false
        }
    }

    private fun updateForegroundNotification(cachedPendingOverride: Long? = null) {
        if (!isRunningSession && !isShuttingDown.get()) return
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        try {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.notify(NOTIFICATION_ID, buildNotification(cachedPendingOverride))
        } catch (_: Exception) {
        }
    }

    private fun buildNotification(cachedPendingOverride: Long?): Notification {
        val state = DaemonStateStore.current
        val stats = state.obdStats
        val nf = NumberFormat.getIntegerInstance(Locale.US)
        val sent = nf.format(repository.totalRowsAckedFlow.value)
        val cachedText = cachedPendingOverride?.let { nf.format(it) } ?: "..."

        val contentText = when (state.phase) {
            DaemonPhase.CONNECTING_OBD ->
                "Connecting to OBD (${prefs.current.obdAdapterName.ifBlank { prefs.current.obdAdapterMac.ifBlank { "unset" } }}) | Sent: $sent"
            DaemonPhase.FLUSHING ->
                "Flushing SQLite cache to MQTT... | Sent: $sent"
            DaemonPhase.STREAMING -> {
                val rpmStr = stats.latestRpm?.let { "${nf.format(it.toLong())} RPM" } ?: "-- RPM"
                val spdStr = stats.latestSpeed?.let { "${it.toInt()} ${stats.latestSpeedUnit}" } ?: "-- ${stats.latestSpeedUnit}"
                if (cachedPendingOverride != null) {
                    "Streaming: $rpmStr | $spdStr | Cached: $cachedText | Sent: $sent"
                } else {
                    "Streaming: $rpmStr | $spdStr | Sent: $sent"
                }
            }
            DaemonPhase.IDLE -> "Idle"
        }

        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val openPi = PendingIntent.getActivity(
            this,
            100,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopIntent = Intent(this, TelemetryService::class.java).apply {
            action = ACTION_STOP_GRACEFUL
            putExtra(EXTRA_TRIGGER_REASON, "Notification Stop Button")
        }
        val stopPi = PendingIntent.getService(
            this,
            101,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_obd)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(contentText)
            .setStyle(NotificationCompat.BigTextStyle().bigText(contentText))
            .setContentIntent(openPi)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .addAction(
                android.R.drawable.ic_media_pause,
                "Stop",
                stopPi
            )
            .build()
    }

    private fun ensureNotificationChannel() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channel = NotificationChannel(
            CHANNEL_ID,
            "OBD Publisher Streaming",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Persistent status while polling ECU telemetry and publishing to MQTT"
            setShowBadge(false)
        }
        nm.createNotificationChannel(channel)
    }

    private fun acquireWakeLock() {
        try {
            if (wakeLock?.isHeld == true) return
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            val wl = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "OBDPublisher::ObdPollingLock")
            wl.setReferenceCounted(false)
            wl.acquire(WAKELOCK_LEASE_MS)
            wakeLock = wl
            AppLogger.i(LogCategory.SERVICE, "Partial WakeLock acquired for headless pocket polling")
        } catch (t: Throwable) {
            AppLogger.w(LogCategory.SERVICE, "Could not acquire WakeLock: ${t.message}")
        }
    }

    private fun renewWakeLockIfNeeded() {
        try {
            val wl = wakeLock
            if (wl != null && !wl.isHeld) {
                wl.acquire(WAKELOCK_LEASE_MS)
                AppLogger.d(LogCategory.SERVICE, "Partial WakeLock renewed")
            }
        } catch (_: Throwable) {
        }
    }

    private fun releaseWakeLock() {
        try {
            val wl = wakeLock
            if (wl != null && wl.isHeld) {
                wl.release()
                AppLogger.i(LogCategory.SERVICE, "Partial WakeLock released")
            }
        } catch (_: Throwable) {
        } finally {
            wakeLock = null
        }
    }

    private fun logPermissionsAudit() {
        val btConnect = ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) ==
            PackageManager.PERMISSION_GRANTED
        val btScan = ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_SCAN) ==
            PackageManager.PERMISSION_GRANTED
        val postNotif = ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        val batteryUnrestricted = pm.isIgnoringBatteryOptimizations(packageName)

        AppLogger.i(
            LogCategory.SERVICE,
            "Permissions audit: BLUETOOTH_CONNECT=$btConnect, BLUETOOTH_SCAN=$btScan, " +
                "POST_NOTIFICATIONS=$postNotif, batteryUnrestricted=$batteryUnrestricted"
        )
    }

    override fun onDestroy() {
        heartbeatJob?.cancel()
        obdPoller?.stop()
        uploadScheduler.stop()
        releaseWakeLock()
        serviceScope.cancel()
        DaemonStateStore.resetToIdle("Service destroyed")
        super.onDestroy()
    }

    companion object {
        const val CHANNEL_ID = "obd_publisher_channel"
        const val NOTIFICATION_ID = 4101

        const val ACTION_START = "com.gcoffland.obdpublisher.action.START"
        const val ACTION_STOP_GRACEFUL = "com.gcoffland.obdpublisher.action.STOP_GRACEFUL"
        const val ACTION_FLUSH_NOW = "com.gcoffland.obdpublisher.action.FLUSH_NOW"
        const val EXTRA_TRIGGER_REASON = "extra_trigger_reason"

        private const val WAKELOCK_LEASE_MS = 4L * 60L * 60L * 1000L // 4 hours per lease

        fun startDaemon(context: Context, triggerReason: String) {
            AppLogger.init(context)
            val intent = Intent(context, TelemetryService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_TRIGGER_REASON, triggerReason)
            }
            try {
                ContextCompat.startForegroundService(context, intent)
            } catch (fgsEx: ForegroundServiceStartNotAllowedException) {
                AppLogger.e(
                    LogCategory.SERVICE,
                    "startForegroundService disallowed from background (trigger='$triggerReason'): ${fgsEx.message}",
                    fgsEx
                )
            } catch (t: Throwable) {
                AppLogger.e(
                    LogCategory.SERVICE,
                    "Failed to dispatch startForegroundService (trigger='$triggerReason')",
                    t
                )
            }
        }

        fun stopDaemon(context: Context, reason: String) {
            AppLogger.init(context)
            DaemonPrefs.getInstance(context).saveActiveTriggerSources(emptySet())
            if (DaemonStateStore.current.phase == DaemonPhase.IDLE) {
                AppLogger.d(LogCategory.SERVICE, "stopDaemon('$reason') ignored — already IDLE")
                return
            }
            val intent = Intent(context, TelemetryService::class.java).apply {
                action = ACTION_STOP_GRACEFUL
                putExtra(EXTRA_TRIGGER_REASON, reason)
            }
            try {
                context.startService(intent)
            } catch (t: Throwable) {
                AppLogger.w(LogCategory.SERVICE, "stopDaemon startService fallback: ${t.message}")
                runCatching { context.stopService(Intent(context, TelemetryService::class.java)) }
            }
        }
    }
}
