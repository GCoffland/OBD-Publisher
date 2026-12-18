package com.gcoffland.obdpublisher.ui

import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.content.Context
import android.os.Bundle
import android.security.KeyChain
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.fragment.app.Fragment
import com.gcoffland.obdpublisher.config.DaemonConfig
import com.gcoffland.obdpublisher.config.DaemonPrefs
import com.gcoffland.obdpublisher.databinding.FragmentSettingsBinding
import com.gcoffland.obdpublisher.log.AppLogger
import com.gcoffland.obdpublisher.log.LogCategory
import com.gcoffland.obdpublisher.obd.ObdPoller
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.snackbar.Snackbar

class SettingsFragment : Fragment() {

    private var _binding: FragmentSettingsBinding? = null
    private val binding get() = _binding!!

    private lateinit var prefs: DaemonPrefs

    private data class PairedBtEntry(
        val name: String,
        val mac: String
    ) {
        val displayLabel: String get() = "$name ($mac)"
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentSettingsBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        prefs = DaemonPrefs.getInstance(requireContext())

        setupProtocolDropdown()
        populateFieldsFromConfig()

        binding.btnPickObdAdapter.setOnClickListener {
            showPairedObdAdapterPicker()
        }

        binding.btnPickTriggerDevices.setOnClickListener {
            showTriggerDevicesMultiPicker()
        }

        binding.btnSelectClientCert.setOnClickListener {
            launchKeyChainAliasPicker()
        }

        binding.btnSaveSettings.setOnClickListener {
            persistFormFields(showConfirmation = true)
        }
    }

    override fun onPause() {
        // Auto-save any edited fields whenever user switches tabs or leaves the screen
        if (_binding != null) {
            persistFormFields(showConfirmation = false)
        }
        super.onPause()
    }

    private fun setupProtocolDropdown() {
        val protocols = DaemonConfig.SUPPORTED_PROTOCOLS.toTypedArray()
        binding.actvMqttProtocol.setSimpleItems(protocols)
        binding.actvMqttProtocol.setOnItemClickListener { _, _, position, _ ->
            val selectedProto = protocols.getOrElse(position) { DaemonConfig.DEFAULT_PROTOCOL }
            val currentPort = binding.etMqttPort.text?.toString()?.trim()?.toIntOrNull()
            if (currentPort == null || currentPort in DaemonConfig.STANDARD_PROTOCOL_PORTS) {
                binding.etMqttPort.setText(DaemonConfig.defaultPortForProtocol(selectedProto).toString())
            }
            updateMtlsControlsState(selectedProto)
        }
    }

    private fun updateMtlsControlsState(protocol: String) {
        val isTls = protocol == "ssl" || protocol == "wss"
        binding.switchMtlsEnabled.isEnabled = isTls
        binding.btnSelectClientCert.isEnabled = isTls
    }

    private fun populateFieldsFromConfig() {
        val cfg = prefs.current
        updateObdAdapterSummary(cfg.obdAdapterName, cfg.obdAdapterMac)
        updateTriggerDevicesSummary(cfg.triggerBtMacs)
        updateCertAliasSummary(cfg.mtlsCertAlias)

        binding.switchImperialUnits.isChecked = cfg.useImperialUnits
        binding.etDefaultNewMetricIntervalMs.setText(cfg.defaultNewMetricIntervalMs.toString())
        binding.etOptimizerMinObsMinutes.setText(cfg.optimizerMinObservationMinutes.toString())
        binding.etEngineOffSec.setText(cfg.engineOffTimeoutSec.toString())

        binding.switchCarModeTrigger.isChecked = cfg.carModeTriggerEnabled

        binding.etUploadIntervalSec.setText(cfg.uploadIntervalSec.toString())
        binding.etMaxCacheRows.setText(cfg.maxCacheRows.toString())

        binding.actvMqttProtocol.setText(cfg.mqttProtocol, false)
        binding.etMqttPort.setText(cfg.mqttPort.toString())
        binding.etMqttHost.setText(cfg.mqttHost)
        binding.etMqttTopicPrefix.setText(cfg.mqttTopicPrefix)
        binding.etMqttUsername.setText(cfg.mqttUsername)
        binding.etMqttPassword.setText(cfg.mqttPassword)
        binding.switchMtlsEnabled.isChecked = cfg.mtlsEnabled
        updateMtlsControlsState(cfg.mqttProtocol)

        binding.switchVerboseLogging.isChecked = cfg.verboseLogging
    }

    private fun persistFormFields(showConfirmation: Boolean) {
        val defaultNewMs = binding.etDefaultNewMetricIntervalMs.text?.toString()?.trim()?.toLongOrNull() ?: 0L
        val optimizerMinObsMin = binding.etOptimizerMinObsMinutes.text?.toString()?.trim()?.toIntOrNull() ?: 15
        val engineOffSec = binding.etEngineOffSec.text?.toString()?.trim()?.toIntOrNull() ?: 30
        val uploadSec = binding.etUploadIntervalSec.text?.toString()?.trim()?.toIntOrNull() ?: 10
        val maxRows = binding.etMaxCacheRows.text?.toString()?.trim()?.toIntOrNull() ?: 500_000

        val rawProto = binding.actvMqttProtocol.text?.toString()?.trim()?.lowercase().orEmpty()
        val protocol = if (rawProto in DaemonConfig.SUPPORTED_PROTOCOLS) rawProto else DaemonConfig.DEFAULT_PROTOCOL
        val port = binding.etMqttPort.text?.toString()?.trim()?.toIntOrNull()
            ?: DaemonConfig.defaultPortForProtocol(protocol)
        val host = binding.etMqttHost.text?.toString()?.trim().orEmpty()
        val prefix = binding.etMqttTopicPrefix.text?.toString()?.trim().orEmpty()
        val username = binding.etMqttUsername.text?.toString()?.trim().orEmpty()
        val password = binding.etMqttPassword.text?.toString().orEmpty()

        prefs.update { curr ->
            curr.copy(
                useImperialUnits = binding.switchImperialUnits.isChecked,
                defaultNewMetricIntervalMs = defaultNewMs.coerceAtLeast(0L),
                optimizerMinObservationMinutes = optimizerMinObsMin.coerceIn(1, 240),
                engineOffTimeoutSec = engineOffSec.coerceAtLeast(5),
                carModeTriggerEnabled = binding.switchCarModeTrigger.isChecked,
                uploadIntervalSec = uploadSec.coerceAtLeast(0),
                maxCacheRows = maxRows.coerceAtLeast(1_000),
                mqttProtocol = protocol,
                mqttPort = port.coerceIn(1, 65535),
                mqttHost = host,
                mqttTopicPrefix = prefix,
                mqttUsername = username,
                mqttPassword = password,
                mtlsEnabled = binding.switchMtlsEnabled.isChecked,
                verboseLogging = binding.switchVerboseLogging.isChecked
            )
        }

        if (showConfirmation) {
            AppLogger.i(LogCategory.UI, "Settings saved:\n${prefs.current.redactedSummary()}")
            Snackbar.make(binding.root, "Settings saved", Snackbar.LENGTH_SHORT).show()
        }
    }

    @SuppressLint("MissingPermission")
    private fun loadPairedBluetoothDevices(): List<PairedBtEntry>? {
        val ctx = requireContext()
        if (!ObdPoller.hasBluetoothConnectPermission(ctx)) {
            Snackbar.make(
                binding.root,
                "Grant Bluetooth permission on the Status tab first to list paired devices.",
                Snackbar.LENGTH_LONG
            ).show()
            return null
        }
        val btMgr = ctx.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        val bonded = btMgr?.adapter?.bondedDevices.orEmpty()
        return bonded.map { dev ->
            PairedBtEntry(
                name = runCatching { dev.name }.getOrNull()?.ifBlank { "Bluetooth Device" } ?: "Bluetooth Device",
                mac = dev.address.uppercase()
            )
        }.sortedWith(
            compareByDescending<PairedBtEntry> {
                it.name.contains("OBD", ignoreCase = true) || it.name.contains("MX", ignoreCase = true)
            }.thenBy { it.name.lowercase() }
        )
    }

    private fun showPairedObdAdapterPicker() {
        val devices = loadPairedBluetoothDevices() ?: return
        if (devices.isEmpty()) {
            MaterialAlertDialogBuilder(requireContext())
                .setTitle("No Paired Bluetooth Devices")
                .setMessage("Pair your OBD-II Bluetooth adapter in Android System Bluetooth settings first, then select it here.")
                .setPositiveButton("OK", null)
                .show()
            return
        }

        val currentMac = prefs.current.obdAdapterMac.uppercase()
        val labels = devices.map { it.displayLabel }.toTypedArray()
        val checkedIdx = devices.indexOfFirst { it.mac == currentMac }

        MaterialAlertDialogBuilder(requireContext())
            .setTitle("Select Paired OBD-II Adapter")
            .setSingleChoiceItems(labels, checkedIdx) { dialog, which ->
                val chosen = devices[which]
                prefs.update { it.copy(obdAdapterMac = chosen.mac, obdAdapterName = chosen.name) }
                updateObdAdapterSummary(chosen.name, chosen.mac)
                AppLogger.i(LogCategory.UI, "Selected OBD adapter: ${chosen.displayLabel}")
                dialog.dismiss()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showTriggerDevicesMultiPicker() {
        val devices = loadPairedBluetoothDevices() ?: return
        if (devices.isEmpty()) {
            MaterialAlertDialogBuilder(requireContext())
                .setTitle("No Paired Bluetooth Devices")
                .setMessage("Pair your car stereo or Wireless Android Auto adapter in Android Bluetooth settings first.")
                .setPositiveButton("OK", null)
                .show()
            return
        }

        val currentSet = prefs.current.triggerBtMacs.map { it.uppercase() }.toMutableSet()
        val labels = devices.map { it.displayLabel }.toTypedArray()
        val checked = BooleanArray(devices.size) { idx -> devices[idx].mac in currentSet }

        MaterialAlertDialogBuilder(requireContext())
            .setTitle("Select Trigger Bluetooth Devices")
            .setMultiChoiceItems(labels, checked) { _, which, isChecked ->
                if (isChecked) {
                    currentSet.add(devices[which].mac)
                } else {
                    currentSet.remove(devices[which].mac)
                }
            }
            .setPositiveButton("Save") { _, _ ->
                val newSet = currentSet.toSet()
                prefs.update { it.copy(triggerBtMacs = newSet) }
                updateTriggerDevicesSummary(newSet)
                AppLogger.i(LogCategory.UI, "Updated auto-start trigger BT MACs: $newSet")
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun launchKeyChainAliasPicker() {
        val activity = activity ?: return
        val currentAlias = prefs.current.mtlsCertAlias.ifBlank { null }
        KeyChain.choosePrivateKeyAlias(
            activity,
            { chosenAlias ->
                val safeAlias = chosenAlias?.trim().orEmpty()
                prefs.update { it.copy(mtlsCertAlias = safeAlias) }
                AppLogger.i(LogCategory.MTLS, "Selected Android KeyChain certificate alias: '${safeAlias.ifEmpty { "(none)" }}'")
                activity.runOnUiThread {
                    if (_binding != null) {
                        updateCertAliasSummary(safeAlias)
                    }
                }
            },
            null,
            null,
            null,
            -1,
            currentAlias
        )
    }

    private fun updateObdAdapterSummary(name: String, mac: String) {
        binding.tvSelectedObdAdapter.text = if (mac.isBlank()) {
            "Selected Adapter: None"
        } else {
            "Selected Adapter: ${name.ifBlank { "OBD Adapter" }} ($mac)"
        }
    }

    private fun updateTriggerDevicesSummary(macs: Set<String>) {
        binding.tvSelectedTriggerDevices.text = if (macs.isEmpty()) {
            "Trigger BT Devices: None selected"
        } else {
            "Trigger BT Devices (${macs.size}): ${macs.joinToString(", ")}"
        }
    }

    private fun updateCertAliasSummary(alias: String) {
        binding.tvSelectedCertAlias.text = if (alias.isBlank()) {
            "Client Certificate Alias: None selected"
        } else {
            "Client Certificate Alias: $alias"
        }
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }
}
