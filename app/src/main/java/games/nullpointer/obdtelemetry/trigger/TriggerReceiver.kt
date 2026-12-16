package games.nullpointer.obdtelemetry.trigger

import android.annotation.SuppressLint
import android.app.UiModeManager
import android.bluetooth.BluetoothDevice
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import games.nullpointer.obdtelemetry.config.DaemonPrefs
import games.nullpointer.obdtelemetry.log.AppLogger
import games.nullpointer.obdtelemetry.log.LogCategory
import games.nullpointer.obdtelemetry.obd.ObdPoller
import games.nullpointer.obdtelemetry.service.DaemonPhase
import games.nullpointer.obdtelemetry.service.DaemonStateStore
import games.nullpointer.obdtelemetry.service.TelemetryService

/**
 * Manifest-registered BroadcastReceiver handling zero-Play-Services auto-start / auto-stop:
 * - BluetoothDevice.ACTION_ACL_CONNECTED / ACTION_ACL_DISCONNECTED
 * - UiModeManager.ACTION_ENTER_CAR_MODE / ACTION_EXIT_CAR_MODE
 * - Intent.ACTION_BOOT_COMPLETED / ACTION_LOCKED_BOOT_COMPLETED
 */
class TriggerReceiver : BroadcastReceiver() {

    @SuppressLint("MissingPermission")
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        AppLogger.init(context)
        val cfg = DaemonPrefs.getInstance(context).current

        when (action) {
            Intent.ACTION_BOOT_COMPLETED -> {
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
                val configuredTriggers = cfg.triggerBtMacs.map { it.uppercase() }.toSet()
                val matched = mac.isNotEmpty() && mac in configuredTriggers
                AppLogger.i(
                    LogCategory.TRIGGER,
                    "BT ACL_CONNECTED: name='$name' mac='$mac' -> ${if (matched) "MATCHED trigger list; starting daemon" else "IGNORED (not in trigger list $configuredTriggers)"}"
                )
                if (matched) {
                    TelemetryService.startDaemon(context, "BT Connected: $name ($mac)")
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
                val configuredTriggers = cfg.triggerBtMacs.map { it.uppercase() }.toSet()
                val obdMac = cfg.obdAdapterMac.uppercase()
                val matchedTrigger = mac.isNotEmpty() && mac in configuredTriggers
                val isObdAdapter = mac.isNotEmpty() && mac == obdMac

                AppLogger.i(
                    LogCategory.TRIGGER,
                    "BT ACL_DISCONNECTED: name='$name' mac='$mac' " +
                        "(matchedTrigger=$matchedTrigger, isObdAdapter=$isObdAdapter, daemonPhase=${DaemonStateStore.current.phase})"
                )

                if ((matchedTrigger || isObdAdapter) && DaemonStateStore.current.phase != DaemonPhase.IDLE) {
                    TelemetryService.stopDaemon(context, "BT Disconnected: $name ($mac)")
                }
            }

            UiModeManager.ACTION_ENTER_CAR_MODE -> {
                AppLogger.i(
                    LogCategory.TRIGGER,
                    "ACTION_ENTER_CAR_MODE received (carModeTriggerEnabled=${cfg.carModeTriggerEnabled})"
                )
                if (cfg.carModeTriggerEnabled) {
                    TelemetryService.startDaemon(context, "Android Auto / Car Mode Entered")
                }
            }

            UiModeManager.ACTION_EXIT_CAR_MODE -> {
                AppLogger.i(
                    LogCategory.TRIGGER,
                    "ACTION_EXIT_CAR_MODE received (carModeTriggerEnabled=${cfg.carModeTriggerEnabled}, phase=${DaemonStateStore.current.phase})"
                )
                if (cfg.carModeTriggerEnabled && DaemonStateStore.current.phase != DaemonPhase.IDLE) {
                    TelemetryService.stopDaemon(context, "Android Auto / Car Mode Exited")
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
