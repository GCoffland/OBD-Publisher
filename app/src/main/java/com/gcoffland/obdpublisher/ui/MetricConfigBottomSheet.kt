package com.gcoffland.obdpublisher.ui

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.lifecycle.lifecycleScope
import com.gcoffland.obdpublisher.R
import com.gcoffland.obdpublisher.config.DaemonPrefs
import com.gcoffland.obdpublisher.databinding.BottomSheetMetricConfigBinding
import com.gcoffland.obdpublisher.db.MetricProfileEntity
import com.gcoffland.obdpublisher.db.MetricProfileEntity.Companion.MODE_DISABLED
import com.gcoffland.obdpublisher.db.MetricProfileEntity.Companion.MODE_INTERVAL
import com.gcoffland.obdpublisher.db.MetricProfileEntity.Companion.MODE_STATIC
import com.gcoffland.obdpublisher.db.MetricProfileRepository
import com.gcoffland.obdpublisher.obd.MetricOptimizer
import com.gcoffland.obdpublisher.obd.ObdPidCatalog
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import com.google.android.material.snackbar.Snackbar
import kotlinx.coroutines.launch
import java.text.NumberFormat
import java.util.Locale
import kotlin.math.roundToLong

class MetricConfigBottomSheet : BottomSheetDialogFragment() {

    private var _binding: BottomSheetMetricConfigBinding? = null
    private val binding get() = _binding!!

    private lateinit var prefs: DaemonPrefs
    private lateinit var repo: MetricProfileRepository
    private val numberFormat = NumberFormat.getIntegerInstance(Locale.US)

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = BottomSheetMetricConfigBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        prefs = DaemonPrefs.getInstance(requireContext())
        repo = MetricProfileRepository.getInstance(requireContext())

        val metricName = arguments?.getString(ARG_METRIC_NAME).orEmpty()
        if (metricName.isBlank()) {
            dismissAllowingStateLoss()
            return
        }

        val profile = repo.scheduleSnapshotFlow.value[metricName]
        if (profile == null) {
            dismissAllowingStateLoss()
            return
        }

        bindProfile(profile)
    }

    private fun bindProfile(profile: MetricProfileEntity) {
        val hexStr = String.format(Locale.US, "0x%02X", profile.pidHex and 0xFF)
        binding.tvSheetTitle.text = "${profile.metricName} ($hexStr)"
        binding.tvSheetSubtitle.text = ObdPidCatalog.labelForMetric(profile.metricName)

        when (profile.scheduleMode) {
            MODE_STATIC -> binding.rbModeStatic.isChecked = true
            MODE_DISABLED -> binding.rbModeDisabled.isChecked = true
            else -> binding.rbModeInterval.isChecked = true
        }
        updateIntervalControlsVisibility()

        binding.rgScheduleMode.setOnCheckedChangeListener { _, _ ->
            updateIntervalControlsVisibility()
        }

        binding.etCustomInterval.setText(formatEditableInterval(profile.pollIntervalMs))
        syncPresetChipForMs(profile.pollIntervalMs)

        val presetMap = mapOf(
            R.id.chipPresetMax to 0L,
            R.id.chipPreset500ms to 500L,
            R.id.chipPreset1s to 1_000L,
            R.id.chipPreset2s to 2_000L,
            R.id.chipPreset5s to 5_000L,
            R.id.chipPreset10s to 10_000L,
            R.id.chipPreset15s to 15_000L,
            R.id.chipPreset30s to 30_000L,
            R.id.chipPreset60s to 60_000L,
            R.id.chipPreset5m to 300_000L
        )
        for ((chipId, ms) in presetMap) {
            binding.root.findViewById<View>(chipId)?.setOnClickListener {
                binding.etCustomInterval.setText(formatEditableInterval(ms))
                binding.tilCustomInterval.error = null
            }
        }

        binding.switchLockRate.isChecked = profile.isLocked
        renderDetailedBoundsAndSafeButton(profile)

        binding.btnResetMetricBounds.setOnClickListener {
            viewLifecycleOwner.lifecycleScope.launch {
                repo.resetBoundsForMetric(profile.metricName)
                repo.scheduleSnapshotFlow.value[profile.metricName]?.let { refreshed ->
                    if (_binding != null) {
                        renderDetailedBoundsAndSafeButton(refreshed)
                        Snackbar.make(binding.root, "Bounds reset for ${profile.metricName}", Snackbar.LENGTH_SHORT).show()
                    }
                }
            }
        }

        binding.btnCancelSheet.setOnClickListener {
            dismiss()
        }

        binding.btnSaveSheet.setOnClickListener {
            val selectedMode = when (binding.rgScheduleMode.checkedRadioButtonId) {
                R.id.rbModeStatic -> MODE_STATIC
                R.id.rbModeDisabled -> MODE_DISABLED
                else -> MODE_INTERVAL
            }

            val parsedMs = if (selectedMode == MODE_INTERVAL) {
                val rawInput = binding.etCustomInterval.text?.toString().orEmpty()
                val ms = parseIntervalInputToMs(rawInput)
                if (ms == null) {
                    binding.tilCustomInterval.error = "Enter a valid interval (e.g. 0, 500ms, 4.6s, 45s, 5m)"
                    return@setOnClickListener
                }
                binding.tilCustomInterval.error = null
                ms
            } else {
                parseIntervalInputToMs(binding.etCustomInterval.text?.toString().orEmpty()) ?: profile.pollIntervalMs
            }

            val locked = binding.switchLockRate.isChecked
            viewLifecycleOwner.lifecycleScope.launch {
                repo.updateMetricConfig(
                    metricName = profile.metricName,
                    scheduleMode = selectedMode,
                    pollIntervalMs = parsedMs,
                    isLocked = locked
                )
                if (isAdded) {
                    dismissAllowingStateLoss()
                }
            }
        }
    }

    private fun updateIntervalControlsVisibility() {
        val isInterval = binding.rgScheduleMode.checkedRadioButtonId == R.id.rbModeInterval
        binding.layoutIntervalControls.visibility = if (isInterval) View.VISIBLE else View.GONE
    }

    private fun syncPresetChipForMs(ms: Long) {
        val chipId = when (ms) {
            0L -> R.id.chipPresetMax
            500L -> R.id.chipPreset500ms
            1_000L -> R.id.chipPreset1s
            2_000L -> R.id.chipPreset2s
            5_000L -> R.id.chipPreset5s
            10_000L -> R.id.chipPreset10s
            15_000L -> R.id.chipPreset15s
            30_000L -> R.id.chipPreset30s
            60_000L -> R.id.chipPreset60s
            300_000L -> R.id.chipPreset5m
            else -> View.NO_ID
        }
        if (chipId != View.NO_ID) {
            binding.chipGroupPresets.check(chipId)
        } else {
            binding.chipGroupPresets.clearCheck()
        }
    }

    private fun renderDetailedBoundsAndSafeButton(profile: MetricProfileEntity) {
        val minHoldText = profile.provenLowerBoundMs?.let { lower ->
            if (lower == 0L) "0 ms (single-sample fast change)"
            else "${numberFormat.format(lower)} ms (${MetricOptimizer.formatBoundDuration(lower)})"
        } ?: "Not yet bracketed (0 interior states)"

        val maxCeilingText = profile.provenUpperBoundMs?.let { upper ->
            "${numberFormat.format(upper)} ms (${MetricOptimizer.formatBoundDuration(upper)})"
        } ?: "Static (∞)"

        val cumUnchangedText = MetricOptimizer.formatBoundDuration(
            maxOf(profile.cumulativeUnchangedMs, profile.maxUnbrokenHoldMs)
        )

        binding.tvDetailedStats.text = buildString {
            appendLine("Min Proven Hold: $minHoldText")
            appendLine("Max Hold Ceiling: $maxCeilingText")
            appendLine("Interior States Observed: ${numberFormat.format(profile.interiorStatesCount)}")
            appendLine("Total Changes: ${numberFormat.format(profile.totalChangesEver)}")
            append("Zero-Change Rides: ${profile.zeroChangeRidesCount} (Unchanged: $cumUnchangedText)")
        }

        // Compute proven safe rate ignoring lock so user can inspect/apply it manually from the dialog
        val unlockedProbe = profile.copy(
            isLocked = false,
            scheduleMode = if (profile.scheduleMode == MODE_DISABLED) MODE_INTERVAL else profile.scheduleMode
        )
        val lowerMs = profile.provenLowerBoundMs
        val minStaticMs = prefs.current.optimizerMinObservationMs

        when {
            lowerMs != null -> {
                val safeMs = MetricOptimizer.computeSafePeriodMs(lowerMs)
                val safeLabel = MetricOptimizer.formatRateShort(MODE_INTERVAL, safeMs)
                binding.btnSetToProvenSafeRate.isEnabled = true
                binding.btnSetToProvenSafeRate.text = "Set to Proven Safe Rate ($safeLabel)"
                binding.btnSetToProvenSafeRate.setOnClickListener {
                    binding.rbModeInterval.isChecked = true
                    updateIntervalControlsVisibility()
                    binding.etCustomInterval.setText(formatEditableInterval(safeMs))
                    syncPresetChipForMs(safeMs)
                }
            }
            unlockedProbe.totalChangesEver == 0L &&
                unlockedProbe.zeroChangeRidesCount >= MetricOptimizer.DEFAULT_MIN_ZERO_CHANGE_RIDES &&
                unlockedProbe.cumulativeUnchangedMs >= minStaticMs -> {
                binding.btnSetToProvenSafeRate.isEnabled = true
                binding.btnSetToProvenSafeRate.text = "Set to Proven Safe Rate (Static)"
                binding.btnSetToProvenSafeRate.setOnClickListener {
                    binding.rbModeStatic.isChecked = true
                    updateIntervalControlsVisibility()
                }
            }
            else -> {
                binding.btnSetToProvenSafeRate.isEnabled = false
                binding.btnSetToProvenSafeRate.text = "Set to Proven Safe Rate (Collecting Bounds...)"
                binding.btnSetToProvenSafeRate.setOnClickListener(null)
            }
        }
    }

    override fun onDestroyView() {
        _binding = null
        super.onDestroyView()
    }

    companion object {
        private const val ARG_METRIC_NAME = "arg_metric_name"

        fun newInstance(metricName: String): MetricConfigBottomSheet {
            return MetricConfigBottomSheet().apply {
                arguments = Bundle().apply {
                    putString(ARG_METRIC_NAME, metricName)
                }
            }
        }

        fun formatEditableInterval(intervalMs: Long): String {
            return when {
                intervalMs <= 0L -> "0ms"
                intervalMs < 1_000L -> "${intervalMs}ms"
                intervalMs > 60_000L && intervalMs % 60_000L == 0L -> "${intervalMs / 60_000L}m"
                intervalMs % 1_000L == 0L -> "${intervalMs / 1_000L}s"
                else -> String.format(Locale.US, "%.2fs", intervalMs / 1000.0).trimEnd('0').trimEnd('.') + "s"
            }
        }

        /**
         * Parses user-entered interval strings like "0", "max", "500ms", "4.6 s", "45s", "5m", or plain ms ("2500").
         */
        fun parseIntervalInputToMs(raw: String): Long? {
            val cleaned = raw.trim().lowercase(Locale.US)
            if (cleaned.isEmpty()) return null
            if (cleaned == "max" || cleaned == "max (0ms)") return 0L

            val regex = Regex("""^([0-9]+(?:\.[0-9]+)?)\s*(ms|msec|milliseconds?|s|sec|seconds?|m|min|minutes?)?$""")
            val match = regex.matchEntire(cleaned) ?: return null
            val num = match.groupValues[1].toDoubleOrNull() ?: return null
            if (!num.isFinite() || num < 0.0) return null

            val unit = match.groupValues[2]
            val ms = when {
                unit.isEmpty() || unit.startsWith("ms") || unit.startsWith("millis") -> num.roundToLong()
                unit.startsWith("m") -> (num * 60_000.0).roundToLong()
                unit.startsWith("s") -> (num * 1_000.0).roundToLong()
                else -> return null
            }
            return ms.coerceAtLeast(0L)
        }
    }
}
