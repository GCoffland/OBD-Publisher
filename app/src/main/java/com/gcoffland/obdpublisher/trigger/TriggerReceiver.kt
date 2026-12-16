package com.gcoffland.obdpublisher.trigger

import android.annotation.SuppressLint
import android.app.UiModeManager
import android.bluetooth.BluetoothDevice
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import com.gcoffland.obdpublisher.config.DaemonPrefs
import com.gcoffland.obdpublisher.log.AppLogger
import com.gcoffland.obdpublisher.log.LogCategory
import com.gcoffland.obdpublisher.obd.ObdPoller
import com.gcoffland.obdpublisher.service.DaemonPhase
import com.gcoffland.obdpublisher.service.DaemonStateStore
import com.gcoffland.obdpublisher.service.TelemetryService

/**
 * Manifest-registered BroadcastReceiver handling zero-Play-Services auto-start / auto-stop:
 * - BluetoothDevice.ACTION_ACL_CONNECTED / ACTION_ACL_DISCONNECTED
 * - UiModeManager.ACTION_ENTER_CAR_MODE / ACTION_EXIT_CAR_MODE
 * - Intent.ACTION_BOOT_COMPLETED
 */
class TriggerReceiver : BroadcastReceiver() {

    @SuppressLint("MissingPermission")
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        AppLogger.init(context)
        val prefs = DaemonPrefs.getInstance(context)
        val cfg = prefs.current
        val isRunning = DaemonStateStore.current.phase != DaemonPhase.IDLE

        when (action) {
            Intent.ACTION_BOOT_COMPLETED -> {
                prefs.saveActiveTriggerSources(emptySet())
                AppLogger.i(
                    LogCategory.TRIGGER,
                    "Boot completed ($action) — triggers armed: " +
                        "btTriggers=${cfg.triggerBtMacs}, carMode=${cfg.carModeTriggerEnabled}, " +
                        "obdAdapter=${cfg.obdAdapterMac.ifBlank { "(unset)" }}"
                )
            }

            BluetoothDevice.ACTION_ACL_CONNECTED -> {
                val device = extractBluetoothDevice(intent)
                val mac = device?.address?.uppercase().orEmpty()
                val name = if (device != null && ObdPoller.hasBluetoothConnectPermission(context)) {
                    runCatching { device.name }.getOrNull() ?: "Unknown"
                } else {
                    "Unknown"
                }

                val (decision, nextSources) = TriggerEvaluator.onBluetoothConnected(
                    mac = mac,
                    deviceName = name,
                    configuredTriggerMacs = cfg.triggerBtMacs,
                    currentActiveSources = prefs.loadActiveTriggerSources()
                )
                prefs.saveActiveTriggerSources(nextSources)

                when (decision) {
                    is TriggerDecision.Start -> {
                        AppLogger.i(
                            LogCategory.TRIGGER,
                            "BT ACL_CONNECTED: name='$name' mac='$mac' -> MATCHED (activeTriggers=$nextSources); starting service"
                        )
                        TelemetryService.startDaemon(context, decision.reason)
                    }
                    else -> {
                        AppLogger.i(
                            LogCategory.TRIGGER,
                            "BT ACL_CONNECTED: name='$name' mac='$mac' -> IGNORED (configured=${cfg.triggerBtMacs})"
                        )
                    }
                }
            }

            BluetoothDevice.ACTION_ACL_DISCONNECTED -> {
                val device = extractBluetoothDevice(intent)
                val mac = device?.address?.uppercase().orEmpty()
                val name = if (device != null && ObdPoller.hasBluetoothConnectPermission(context)) {
                    runCatching { device.name }.getOrNull() ?: "Unknown"
                } else {
                    "Unknown"
                }

                val (decision, nextSources) = TriggerEvaluator.onBluetoothDisconnected(
                    mac = mac,
                    deviceName = name,
                    configuredTriggerMacs = cfg.triggerBtMacs,
                    obdAdapterMac = cfg.obdAdapterMac,
                    currentActiveSources = prefs.loadActiveTriggerSources(),
                    isServiceRunning = isRunning
                )
                prefs.saveActiveTriggerSources(nextSources)

                when (decision) {
                    is TriggerDecision.Stop -> {
                        AppLogger.i(LogCategory.TRIGGER, "BT ACL_DISCONNECTED -> stopping service (${decision.reason})")
                        TelemetryService.stopDaemon(context, decision.reason)
                    }
                    is TriggerDecision.KeepRunning -> {
                        AppLogger.i(LogCategory.TRIGGER, decision.reason)
                    }
                    else -> {
                        AppLogger.d(
                            LogCategory.TRIGGER,
                            "BT ACL_DISCONNECTED: name='$name' mac='$mac' -> ignored (${(decision as? TriggerDecision.Ignore)?.reason})"
                        )
                    }
                }
            }

            UiModeManager.ACTION_ENTER_CAR_MODE -> {
                val (decision, nextSources) = TriggerEvaluator.onCarModeEntered(
                    carModeEnabled = cfg.carModeTriggerEnabled,
                    currentActiveSources = prefs.loadActiveTriggerSources()
                )
                prefs.saveActiveTriggerSources(nextSources)

                if (decision is TriggerDecision.Start) {
                    AppLogger.i(LogCategory.TRIGGER, "ACTION_ENTER_CAR_MODE -> starting service (activeTriggers=$nextSources)")
                    TelemetryService.startDaemon(context, decision.reason)
                } else {
                    AppLogger.i(LogCategory.TRIGGER, "ACTION_ENTER_CAR_MODE ignored (carModeTriggerEnabled=false)")
                }
            }

            UiModeManager.ACTION_EXIT_CAR_MODE -> {
                val (decision, nextSources) = TriggerEvaluator.onCarModeExited(
                    carModeEnabled = cfg.carModeTriggerEnabled,
                    currentActiveSources = prefs.loadActiveTriggerSources(),
                    isServiceRunning = isRunning
                )
                prefs.saveActiveTriggerSources(nextSources)

                when (decision) {
                    is TriggerDecision.Stop -> {
                        AppLogger.i(LogCategory.TRIGGER, "ACTION_EXIT_CAR_MODE -> stopping service")
                        TelemetryService.stopDaemon(context, decision.reason)
                    }
                    is TriggerDecision.KeepRunning -> {
                        AppLogger.i(LogCategory.TRIGGER, decision.reason)
                    }
                    else -> {
                        AppLogger.d(LogCategory.TRIGGER, "ACTION_EXIT_CAR_MODE ignored")
                    }
                }
            }
        }
    }

    private fun extractBluetoothDevice(intent: Intent): BluetoothDevice? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
        }
    }
}
