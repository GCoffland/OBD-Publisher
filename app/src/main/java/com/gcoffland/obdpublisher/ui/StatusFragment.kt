package com.gcoffland.obdpublisher.ui

import android.Manifest
import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.snackbar.Snackbar
import com.gcoffland.obdpublisher.config.DaemonPrefs
import com.gcoffland.obdpublisher.databinding.FragmentStatusBinding
import com.gcoffland.obdpublisher.db.TelemetryRepository
import com.gcoffland.obdpublisher.log.AppLogger
import com.gcoffland.obdpublisher.log.LogCategory
import com.gcoffland.obdpublisher.mqtt.MqttConnectionState
import com.gcoffland.obdpublisher.mqtt.MqttManager
import com.gcoffland.obdpublisher.mqtt.UploadScheduler
import com.gcoffland.obdpublisher.obd.ObdPoller
import com.gcoffland.obdpublisher.service.DaemonPhase
import com.gcoffland.obdpublisher.service.DaemonRuntimeState
import com.gcoffland.obdpublisher.service.DaemonStateStore
import com.gcoffland.obdpublisher.service.TelemetryService
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import java.text.NumberFormat
import java.util.Locale

class StatusFragment : Fragment() {

    private var _binding: FragmentStatusBinding? = null
    private val binding get() = _binding!!

    private val numberFormat = NumberFormat.getIntegerInstance(Locale.US)

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        AppLogger.i(LogCategory.UI, "Runtime permission request results: $results")
        refreshPermissionsChecklist()
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentStatusBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val ctx = requireContext()
        val prefs = DaemonPrefs.getInstance(ctx)
        val repository = TelemetryRepository.getInstance(ctx)
        val mqttManager = MqttManager.getInstance(ctx)
        val uploadScheduler = UploadScheduler.getInstance(ctx)

        binding.btnGrantPermissions.setOnClickListener {
            requestRequiredPermissions()
        }

        binding.btnUnrestrictedBattery.setOnClickListener {
            requestBatteryExemption()
        }

        binding.btnStartStopDaemon.setOnClickListener {
            val currentPhase = DaemonStateStore.current.phase
            if (currentPhase == DaemonPhase.IDLE) {
                TelemetryService.startDaemon(ctx, "Manual Start (Status Tab)")
            } else {
                TelemetryService.stopDaemon(ctx, "Manual Stop (Status Tab)")
            }
        }

        binding.btnFlushCacheNow.setOnClickListener {
            binding.btnFlushCacheNow.isEnabled = false
            viewLifecycleOwner.lifecycleScope.launch {
                try {
                    val flushed = uploadScheduler.flushNow(15_000L)
                    val pendingLeft = repository.getPendingCount()
                    if (_binding != null) {
                        Snackbar.make(
                            binding.root,
                            "Flushed $flushed readings (Remaining in SQLite: $pendingLeft)",
                            Snackbar.LENGTH_LONG
                        ).show()
                    }
                } catch (t: Throwable) {
                    if (_binding != null) {
                        Snackbar.make(
                            binding.root,
                            "Flush error: ${t.message}",
                            Snackbar.LENGTH_LONG
                        ).show()
                    }
                } finally {
                    _binding?.btnFlushCacheNow?.isEnabled = true
                }
            }
        }

        binding.btnTestMqtt.setOnClickListener {
            binding.btnTestMqtt.isEnabled = false
            binding.btnTestMqtt.text = "Testing MQTT..."
            viewLifecycleOwner.lifecycleScope.launch {
                val result = mqttManager.runConnectionTest(prefs.current)
                if (_binding != null) {
                    binding.btnTestMqtt.isEnabled = true
                    binding.btnTestMqtt.text = "Test MQTT"
                    showDiagnosticDialog(result.title, result.message)
                }
            }
        }

        binding.btnTestObd.setOnClickListener {
            if (DaemonStateStore.current.phase != DaemonPhase.IDLE) {
                Snackbar.make(
                    binding.root,
                    "Stop the active publisher before running a standalone OBD test.",
                    Snackbar.LENGTH_LONG
                ).show()
                return@setOnClickListener
            }
            binding.btnTestObd.isEnabled = false
            binding.btnTestObd.text = "Testing OBD..."
            viewLifecycleOwner.lifecycleScope.launch {
                val result = ObdPoller.runObdDiagnosticTest(ctx, prefs.current.obdAdapterMac)
                if (_binding != null) {
                    binding.btnTestObd.isEnabled = true
                    binding.btnTestObd.text = "Test OBD"
                    showDiagnosticDialog(result.title, result.message)
                }
            }
        }

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                combine(
                    DaemonStateStore.stateFlow,
                    repository.pendingCountFlow,
                    repository.totalRowsAckedFlow,
                    repository.totalBatchesAckedFlow,
                    mqttManager.stateFlow
                ) { runtime, pendingRows, ackedRows, ackedBatches, mqttState ->
                    DashboardSnapshot(runtime, pendingRows, ackedRows, ackedBatches, mqttState)
                }.collect { snap ->
                    renderDashboard(snap)
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        refreshPermissionsChecklist()
    }

    private data class DashboardSnapshot(
        val runtime: DaemonRuntimeState,
        val pendingRows: Long,
        val ackedRows: Long,
        val ackedBatches: Long,
        val mqttState: MqttConnectionState
    )

    private fun renderDashboard(snap: DashboardSnapshot) {
        val state = snap.runtime
        val stats = state.obdStats

        binding.tvStateBadge.text = state.phase.name
        when (state.phase) {
            DaemonPhase.IDLE -> {
                binding.tvStateBadge.setBackgroundColor(Color.parseColor("#E0E0E0"))
                binding.tvStateBadge.setTextColor(Color.parseColor("#212121"))
                binding.btnStartStopDaemon.text = "Start Publisher"
            }
            DaemonPhase.CONNECTING_OBD -> {
                binding.tvStateBadge.setBackgroundColor(Color.parseColor("#FFF3CD"))
                binding.tvStateBadge.setTextColor(Color.parseColor("#664D03"))
                binding.btnStartStopDaemon.text = "Stop Publisher"
            }
            DaemonPhase.STREAMING -> {
                binding.tvStateBadge.setBackgroundColor(Color.parseColor("#D1E7DD"))
                binding.tvStateBadge.setTextColor(Color.parseColor("#0F5132"))
                binding.btnStartStopDaemon.text = "Stop Publisher"
            }
            DaemonPhase.FLUSHING -> {
                binding.tvStateBadge.setBackgroundColor(Color.parseColor("#CFE2FF"))
                binding.tvStateBadge.setTextColor(Color.parseColor("#084298"))
                binding.btnStartStopDaemon.text = "Flushing..."
            }
        }

        binding.tvActiveTrigger.text = "Active Trigger: ${state.activeTrigger}"
        binding.tvStatusDetail.text = state.statusDetail

        binding.tvPreviewRpm.text = stats.latestRpm?.let {
            "${numberFormat.format(it.toLong())} RPM"
        } ?: "-- RPM"

        binding.tvPreviewSpeed.text = stats.latestSpeed?.let {
            String.format(Locale.US, "%.1f %s", it, stats.latestSpeedUnit)
        } ?: "-- ${stats.latestSpeedUnit}"

        binding.tvPreviewCoolant.text = stats.latestCoolantTemp?.let {
            String.format(Locale.US, "%.1f %s", it, stats.latestCoolantUnit)
        } ?: "-- ${stats.latestCoolantUnit}"

        binding.tvPreviewVoltage.text = stats.latestVoltage?.let {
            String.format(Locale.US, "%.2f V", it)
        } ?: "-- V"

        binding.tvObdStatus.text = if (stats.connected) {
            "OBD Status: Connected (${stats.adapterFirmware})"
        } else {
            "OBD Status: Disconnected"
        }

        val lastErr = MqttManager.getInstance(requireContext()).lastErrorFlow.value
        binding.tvMqttStatus.text = if (snap.mqttState == MqttConnectionState.ERROR && !lastErr.isNullOrBlank()) {
            "MQTT Status: ERROR ($lastErr)"
        } else {
            "MQTT Status: ${snap.mqttState.name}"
        }

        binding.tvSupportedPids.text =
            "Supported PIDs: ${stats.supportedPidCount} (Max: ${stats.maxSpeedMetricsCount}, " +
                "Timed: ${stats.timedMetricsCount}, Static: ${stats.staticMetricsCount}, Off: ${stats.disabledMetricsCount})"

        binding.tvFastPollHz.text = String.format(
            Locale.US,
            "OBD Poll Rate: %.1f Hz (Polls: %d | ELM errors: %d)",
            stats.pollRateHz,
            stats.totalPollsCompleted,
            stats.elmErrorCount
        )

        binding.tvRbeEfficiency.text = String.format(
            Locale.US,
            "Raw Polled: %s • Queued (RBE): %s (%.1f%% saved)",
            numberFormat.format(stats.rbeRawPolledCount),
            numberFormat.format(stats.rbeQueuedCount),
            stats.rbeSavedPercent
        )

        binding.tvCachedRowsPending.text =
            "Cached Rows Pending in SQLite: ${numberFormat.format(snap.pendingRows)}"

        binding.tvTotalRowsAcked.text =
            "Total Rows Acked (QoS 1): ${numberFormat.format(snap.ackedRows)} (${numberFormat.format(snap.ackedBatches)} batches)"
    }

    private fun refreshPermissionsChecklist() {
        val ctx = context ?: return
        val btConnect = ContextCompat.checkSelfPermission(ctx, Manifest.permission.BLUETOOTH_CONNECT) ==
            PackageManager.PERMISSION_GRANTED
        val btScan = ContextCompat.checkSelfPermission(ctx, Manifest.permission.BLUETOOTH_SCAN) ==
            PackageManager.PERMISSION_GRANTED
        val notifOk = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS) ==
                PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
        val pm = ctx.getSystemService(Context.POWER_SERVICE) as PowerManager
        val batteryUnrestricted = pm.isIgnoringBatteryOptimizations(ctx.packageName)

        val allPermsOk = btConnect && btScan && notifOk
        val allReady = allPermsOk && batteryUnrestricted

        if (allReady) {
            binding.tvPermissionsTitle.text = "Pocket Operation Ready"
            binding.tvPermissionsSummary.text =
                "Bluetooth, Notifications, and Unrestricted Battery are all active."
            binding.layoutPermissionButtons.visibility = View.GONE
        } else {
            binding.tvPermissionsTitle.text = "Action Required for Headless Pocket Operation"
            binding.tvPermissionsSummary.text = buildString {
                appendLine("[${if (btConnect && btScan) "OK" else "MISSING"}] Nearby Devices (Bluetooth Connect & Scan)")
                appendLine("[${if (notifOk) "OK" else "MISSING"}] Foreground Notifications")
                append("[${if (batteryUnrestricted) "OK" else "MISSING"}] Unrestricted Battery Usage")
            }
            binding.layoutPermissionButtons.visibility = View.VISIBLE
            binding.btnGrantPermissions.isEnabled = !allPermsOk
            binding.btnUnrestrictedBattery.isEnabled = !batteryUnrestricted
        }
    }

    private fun requestRequiredPermissions() {
        val perms = mutableListOf(
            Manifest.permission.BLUETOOTH_CONNECT,
            Manifest.permission.BLUETOOTH_SCAN
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            perms.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        permissionLauncher.launch(perms.toTypedArray())
    }

    @SuppressLint("BatteryLife")
    private fun requestBatteryExemption() {
        val ctx = requireContext()
        try {
            val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                data = Uri.parse("package:${ctx.packageName}")
            }
            startActivity(intent)
        } catch (_: Exception) {
            runCatching {
                startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            }
        }
    }

    private fun showDiagnosticDialog(title: String, message: String) {
        val ctx = context ?: return
        MaterialAlertDialogBuilder(ctx)
            .setTitle(title)
            .setMessage(message)
            .setPositiveButton("OK", null)
            .setNeutralButton("Copy Report") { _, _ ->
                val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText(title, message))
                Snackbar.make(binding.root, "Diagnostic report copied to clipboard", Snackbar.LENGTH_SHORT).show()
            }
            .show()
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }
}
