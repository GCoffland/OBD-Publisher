package com.gcoffland.obdpublisher.trigger

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TriggerEvaluatorTest {

    @Test
    fun multiSelectTriggers_startsOnAny_stopsOnlyWhenAllActiveTriggersDisconnect() {
        val selectedTriggers = setOf("AA:BB:CC:11:22:33", "AA:BB:CC:44:55:66")
        val obdMac = "00:04:3E:99:88:77"
        var active = emptySet<String>()

        // Unselected headphones should be ignored
        val (d0, s0) = TriggerEvaluator.onBluetoothConnected(
            mac = "FF:FF:FF:00:00:01",
            deviceName = "Headphones",
            configuredTriggerMacs = selectedTriggers,
            currentActiveSources = active
        )
        assertTrue(d0 is TriggerDecision.Ignore)
        active = s0

        // First selected device connects -> ANY match starts daemon
        val (d1, s1) = TriggerEvaluator.onBluetoothConnected(
            mac = "AA:BB:CC:11:22:33",
            deviceName = "Car Head Unit",
            configuredTriggerMacs = selectedTriggers,
            currentActiveSources = active
        )
        assertTrue(d1 is TriggerDecision.Start)
        active = s1
        assertEquals(setOf("BT:AA:BB:CC:11:22:33"), active)

        // Second selected device also connects (e.g. Wireless AA dongle)
        val (d2, s2) = TriggerEvaluator.onBluetoothConnected(
            mac = "AA:BB:CC:44:55:66",
            deviceName = "AA Wireless Dongle",
            configuredTriggerMacs = selectedTriggers,
            currentActiveSources = active
        )
        assertTrue(d2 is TriggerDecision.Start)
        active = s2
        assertEquals(setOf("BT:AA:BB:CC:11:22:33", "BT:AA:BB:CC:44:55:66"), active)

        // First device disconnects while second selected device is STILL connected -> keep running!
        val (d3, s3) = TriggerEvaluator.onBluetoothDisconnected(
            mac = "AA:BB:CC:11:22:33",
            deviceName = "Car Head Unit",
            configuredTriggerMacs = selectedTriggers,
            obdAdapterMac = obdMac,
            currentActiveSources = active,
            isServiceRunning = true
        )
        assertTrue(d3 is TriggerDecision.KeepRunning)
        active = s3
        assertEquals(setOf("BT:AA:BB:CC:44:55:66"), active)

        // Last remaining trigger device disconnects -> now stop!
        val (d4, s4) = TriggerEvaluator.onBluetoothDisconnected(
            mac = "AA:BB:CC:44:55:66",
            deviceName = "AA Wireless Dongle",
            configuredTriggerMacs = selectedTriggers,
            obdAdapterMac = obdMac,
            currentActiveSources = active,
            isServiceRunning = true
        )
        assertTrue(d4 is TriggerDecision.Stop)
        assertTrue(s4.isEmpty())
    }
}
