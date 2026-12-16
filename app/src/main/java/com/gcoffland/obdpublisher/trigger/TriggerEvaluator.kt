package com.gcoffland.obdpublisher.trigger

sealed class TriggerDecision {
    data class Start(val reason: String, val activeSources: Set<String>) : TriggerDecision()
    data class KeepRunning(val reason: String, val remainingSources: Set<String>) : TriggerDecision()
    data class Stop(val reason: String) : TriggerDecision()
    data class Ignore(val reason: String) : TriggerDecision()
}

/**
 * Pure Kotlin state evaluator for multi-device auto-start / auto-stop triggers:
 * - Auto-Start uses ANY (logical OR) semantics: starts as soon as ANY selected trigger
 *   Bluetooth device connects (or Car Mode enters, when enabled).
 * - Auto-Stop uses ALL-disconnected semantics across triggers: if multiple selected trigger
 *   devices (or Car Mode) are simultaneously active and one disconnects, the daemon stays
 *   running until the last active trigger disconnects (or the OBD adapter itself disconnects).
 */
object TriggerEvaluator {

    const val SOURCE_CAR_MODE = "CAR_MODE"
    fun btSource(mac: String): String = "BT:${mac.trim().uppercase()}"

    fun onBluetoothConnected(
        mac: String,
        deviceName: String,
        configuredTriggerMacs: Set<String>,
        currentActiveSources: Set<String>
    ): Pair<TriggerDecision, Set<String>> {
        val cleanMac = mac.trim().uppercase()
        val normalizedTriggers = configuredTriggerMacs.map { it.trim().uppercase() }.toSet()
        if (cleanMac.isEmpty() || cleanMac !in normalizedTriggers) {
            return TriggerDecision.Ignore("Not in selected trigger list") to currentActiveSources
        }
        val nextSources = currentActiveSources + btSource(cleanMac)
        return TriggerDecision.Start(
            reason = "BT Connected: $deviceName ($cleanMac)",
            activeSources = nextSources
        ) to nextSources
    }

    fun onBluetoothDisconnected(
        mac: String,
        deviceName: String,
        configuredTriggerMacs: Set<String>,
        obdAdapterMac: String,
        currentActiveSources: Set<String>,
        isServiceRunning: Boolean
    ): Pair<TriggerDecision, Set<String>> {
        val cleanMac = mac.trim().uppercase()
        val cleanObdMac = obdAdapterMac.trim().uppercase()
        val normalizedTriggers = configuredTriggerMacs.map { it.trim().uppercase() }.toSet()

        if (cleanMac.isNotEmpty() && cleanMac == cleanObdMac) {
            return if (isServiceRunning) {
                TriggerDecision.Stop("OBD Adapter Disconnected: $deviceName ($cleanMac)") to emptySet()
            } else {
                TriggerDecision.Ignore("OBD adapter disconnected while already idle") to emptySet()
            }
        }

        if (cleanMac.isEmpty() || cleanMac !in normalizedTriggers) {
            return TriggerDecision.Ignore("Disconnected device is not a selected trigger") to currentActiveSources
        }

        val nextSources = currentActiveSources - btSource(cleanMac)
        if (!isServiceRunning) {
            return TriggerDecision.Ignore("Trigger disconnected while already idle") to nextSources
        }

        return if (nextSources.isEmpty()) {
            TriggerDecision.Stop("BT Disconnected: $deviceName ($cleanMac)") to emptySet()
        } else {
            TriggerDecision.KeepRunning(
                reason = "BT trigger $deviceName ($cleanMac) disconnected, keeping active for remaining triggers: $nextSources",
                remainingSources = nextSources
            ) to nextSources
        }
    }

    fun onCarModeEntered(
        carModeEnabled: Boolean,
        currentActiveSources: Set<String>
    ): Pair<TriggerDecision, Set<String>> {
        if (!carModeEnabled) {
            return TriggerDecision.Ignore("Car Mode trigger disabled") to currentActiveSources
        }
        val nextSources = currentActiveSources + SOURCE_CAR_MODE
        return TriggerDecision.Start(
            reason = "Android Auto / Car Mode Entered",
            activeSources = nextSources
        ) to nextSources
    }

    fun onCarModeExited(
        carModeEnabled: Boolean,
        currentActiveSources: Set<String>,
        isServiceRunning: Boolean
    ): Pair<TriggerDecision, Set<String>> {
        if (!carModeEnabled) {
            return TriggerDecision.Ignore("Car Mode trigger disabled") to currentActiveSources
        }
        val nextSources = currentActiveSources - SOURCE_CAR_MODE
        if (!isServiceRunning) {
            return TriggerDecision.Ignore("Car Mode exited while already idle") to nextSources
        }
        return if (nextSources.isEmpty()) {
            TriggerDecision.Stop("Android Auto / Car Mode Exited") to emptySet()
        } else {
            TriggerDecision.KeepRunning(
                reason = "Car Mode exited, keeping active for remaining triggers: $nextSources",
                remainingSources = nextSources
            ) to nextSources
        }
    }
}
