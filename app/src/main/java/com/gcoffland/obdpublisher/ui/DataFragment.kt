package com.gcoffland.obdpublisher.ui

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.widget.doAfterTextChanged
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.gcoffland.obdpublisher.R
import com.gcoffland.obdpublisher.config.DaemonConfig
import com.gcoffland.obdpublisher.config.DaemonPrefs
import com.gcoffland.obdpublisher.databinding.FragmentDataBinding
import com.gcoffland.obdpublisher.databinding.ItemMetricProfileBinding
import com.gcoffland.obdpublisher.db.MetricProfileEntity
import com.gcoffland.obdpublisher.db.MetricProfileEntity.Companion.MODE_DISABLED
import com.gcoffland.obdpublisher.db.MetricProfileEntity.Companion.MODE_INTERVAL
import com.gcoffland.obdpublisher.db.MetricProfileEntity.Companion.MODE_STATIC
import com.gcoffland.obdpublisher.db.MetricProfileRepository
import com.gcoffland.obdpublisher.obd.DecodedReading
import com.gcoffland.obdpublisher.obd.DecodedValue
import com.gcoffland.obdpublisher.obd.MetricOptimizer
import com.gcoffland.obdpublisher.obd.ObdPidCatalog
import com.gcoffland.obdpublisher.obd.OptimizationSuggestion
import com.gcoffland.obdpublisher.obd.UnitSystem
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.snackbar.Snackbar
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import java.text.NumberFormat
import java.util.Locale

data class MetricRowItem(
    val profile: MetricProfileEntity,
    val description: String,
    val formattedValue: String,
    val rateBadge: String,
    val velocityStatText: String,
    val isProvenFast: Boolean,
    val suggestion: OptimizationSuggestion?
)

class DataFragment : Fragment() {

    private var _binding: FragmentDataBinding? = null
    private val binding get() = _binding!!

    private lateinit var prefs: DaemonPrefs
    private lateinit var repo: MetricProfileRepository

    private var searchQuery: String = ""
    private var activeFilter: DataFilter = DataFilter.ALL
    private var latestAllRows: List<MetricRowItem> = emptyList()

    private val numberFormat = NumberFormat.getNumberInstance(Locale.US).apply {
        maximumFractionDigits = 2
    }
    private val intFormat = NumberFormat.getIntegerInstance(Locale.US)

    private enum class DataFilter {
        ALL,
        SUGGESTIONS,
        PROVEN_FAST,
        MAX_SPEED,
        TIMED,
        STATIC,
        DISABLED,
        LOCKED
    }

    private val adapter = MetricProfileAdapter(
        onRowClicked = { row ->
            MetricConfigBottomSheet.newInstance(row.profile.metricName)
                .show(childFragmentManager, "metric_config_sheet")
        },
        onToggleEnabled = { row, enabled ->
            viewLifecycleOwner.lifecycleScope.launch {
                repo.toggleMetricEnabled(row.profile.metricName, enabled)
            }
        },
        onApplySuggestionClicked = { row, suggestion ->
            viewLifecycleOwner.lifecycleScope.launch {
                repo.applySuggestionForMetric(row.profile.metricName, suggestion)
                if (_binding != null) {
                    val targetBadge = MetricOptimizer.formatRateBadge(suggestion.targetMode, suggestion.targetIntervalMs)
                    Snackbar.make(
                        binding.root,
                        "Updated ${row.profile.metricName} → $targetBadge",
                        Snackbar.LENGTH_SHORT
                    ).show()
                }
            }
        }
    )

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentDataBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        prefs = DaemonPrefs.getInstance(requireContext())
        repo = MetricProfileRepository.getInstance(requireContext())

        binding.rvMetrics.layoutManager = LinearLayoutManager(requireContext())
        binding.rvMetrics.itemAnimator = null
        binding.rvMetrics.adapter = adapter

        binding.etSearchMetrics.doAfterTextChanged { editable ->
            searchQuery = editable?.toString()?.trim().orEmpty()
            renderFilteredRows()
        }

        binding.chipGroupDataFilter.setOnCheckedStateChangeListener { _, checkedIds ->
            activeFilter = when (checkedIds.firstOrNull()) {
                R.id.chipFilterSuggestions -> DataFilter.SUGGESTIONS
                R.id.chipFilterProvenFast -> DataFilter.PROVEN_FAST
                R.id.chipFilterMaxSpeed -> DataFilter.MAX_SPEED
                R.id.chipFilterTimed -> DataFilter.TIMED
                R.id.chipFilterStatic -> DataFilter.STATIC
                R.id.chipFilterDisabled -> DataFilter.DISABLED
                R.id.chipFilterLocked -> DataFilter.LOCKED
                else -> DataFilter.ALL
            }
            renderFilteredRows()
        }

        binding.btnApplyAllSuggestions.setOnClickListener {
            viewLifecycleOwner.lifecycleScope.launch {
                val minObsMs = prefs.current.optimizerMinObservationMs
                val count = repo.applyAllSuggestions(minObservationMs = minObsMs)
                if (_binding != null) {
                    Snackbar.make(
                        binding.root,
                        "Applied $count optimization suggestion${if (count == 1) "" else "s"}",
                        Snackbar.LENGTH_SHORT
                    ).show()
                }
            }
        }

        binding.btnResetAllStats.setOnClickListener {
            MaterialAlertDialogBuilder(requireContext())
                .setTitle("Reset All Change-Velocity Stats?")
                .setMessage(
                    "This clears measured fastest change intervals (minChangeIntervalMs), change counts, " +
                        "and observation timers for all metrics while keeping your current polling intervals."
                )
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Reset All") { _, _ ->
                    viewLifecycleOwner.lifecycleScope.launch {
                        repo.resetAllStats()
                        if (_binding != null) {
                            Snackbar.make(binding.root, "Reset change-velocity stats for all metrics", Snackbar.LENGTH_SHORT).show()
                        }
                    }
                }
                .show()
        }

        viewLifecycleOwner.lifecycleScope.launch {
            repo.ensureLoaded()
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                combine(
                    repo.scheduleSnapshotFlow,
                    repo.liveValuesFlow,
                    prefs.configFlow
                ) { snapshotMap, liveValues, cfg ->
                    buildUiSnapshot(snapshotMap.values.sortedWith(compareBy({ it.pidHex }, { it.metricName })), liveValues, cfg)
                }.collect { rows ->
                    latestAllRows = rows
                    renderSummaryHeader(rows)
                    renderFilteredRows()
                }
            }
        }
    }

    private fun buildUiSnapshot(
        profiles: List<MetricProfileEntity>,
        liveValues: Map<String, DecodedReading>,
        cfg: DaemonConfig
    ): List<MetricRowItem> {
        val unitSys = if (cfg.useImperialUnits) UnitSystem.IMPERIAL else UnitSystem.METRIC
        val minObsMs = cfg.optimizerMinObservationMs

        return profiles.map { p ->
            val live = liveValues[p.metricName]
            val formattedVal = formatMetricValue(p, live, unitSys)
            val badge = MetricOptimizer.formatRateBadge(p.scheduleMode, p.pollIntervalMs)
            val proven = MetricOptimizer.isProvenFast(p)
            val suggestion = MetricOptimizer.computeSuggestion(p, minObservationMs = minObsMs)
            val velocityText = formatVelocitySummary(p, proven)
            MetricRowItem(
                profile = p,
                description = ObdPidCatalog.labelForMetric(p.metricName),
                formattedValue = formattedVal,
                rateBadge = badge,
                velocityStatText = velocityText,
                isProvenFast = proven,
                suggestion = suggestion
            )
        }
    }

    private fun formatMetricValue(
        profile: MetricProfileEntity,
        live: DecodedReading?,
        unitSys: UnitSystem
    ): String {
        if (live != null) {
            return when (val v = live.value) {
                is DecodedValue.Numeric -> {
                    val unitSuffix = if (live.unit.isNotBlank()) " ${live.unit}" else ""
                    "${formatNumberSmart(v.value)}$unitSuffix"
                }
                is DecodedValue.Text -> v.value
            }
        }
        val num = profile.lastValueNum
        if (num != null) {
            val unit = ObdPidCatalog.unitForMetric(profile.metricName, unitSys)
            val unitSuffix = if (unit.isNotBlank()) " $unit" else ""
            return "${formatNumberSmart(num)}$unitSuffix"
        }
        val str = profile.lastValueStr
        if (!str.isNullOrBlank()) {
            return str
        }
        return "--"
    }

    private fun formatNumberSmart(v: Double): String {
        return if (v % 1.0 == 0.0 && kotlin.math.abs(v) >= 100.0) {
            intFormat.format(v.toLong())
        } else {
            numberFormat.format(v)
        }
    }

    private fun formatVelocitySummary(profile: MetricProfileEntity, provenFast: Boolean): String {
        val minDelta = profile.minChangeIntervalMs
        val obsText = MetricOptimizer.formatMinutes(profile.observedAtCurrentIntervalMs)
        return when {
            minDelta != null && provenFast ->
                "Fastest Δ: ${MetricOptimizer.formatDurationSeconds(minDelta)} • Proven Fast"
            minDelta != null ->
                "Fastest Δ: ${MetricOptimizer.formatDurationSeconds(minDelta)} • $obsText observed"
            profile.totalChangesEver == 0L ->
                "0 changes • $obsText (${profile.tripsAtCurrentInterval} trip${if (profile.tripsAtCurrentInterval == 1) "" else "s"})"
            else ->
                "${profile.totalChangesEver} change${if (profile.totalChangesEver == 1L) "" else "s"} • $obsText (${profile.tripsAtCurrentInterval} trip${if (profile.tripsAtCurrentInterval == 1) "" else "s"})"
        }
    }

    private fun renderSummaryHeader(rows: List<MetricRowItem>) {
        var maxCnt = 0
        var timedCnt = 0
        var staticCnt = 0
        var disabledCnt = 0
        var suggestionCnt = 0

        for (r in rows) {
            when (r.profile.scheduleMode) {
                MODE_DISABLED -> disabledCnt++
                MODE_STATIC -> staticCnt++
                MODE_INTERVAL -> if (r.profile.pollIntervalMs <= 0L) maxCnt++ else timedCnt++
            }
            if (r.suggestion != null) suggestionCnt++
        }

        binding.tvSummaryCounts.text =
            "${rows.size} Metrics • $maxCnt Max Speed • $timedCnt Timed • $staticCnt Static • $disabledCnt Disabled"

        binding.chipFilterSuggestions.text = "Suggestions ($suggestionCnt)"

        if (suggestionCnt > 0) {
            binding.layoutSuggestionBanner.visibility = View.VISIBLE
            binding.tvSuggestionBanner.text = if (suggestionCnt == 1) {
                "1 metric has an optimization suggestion ready"
            } else {
                "$suggestionCnt metrics can be slowed down to save storage"
            }
        } else {
            binding.layoutSuggestionBanner.visibility = View.GONE
        }
    }

    private fun renderFilteredRows() {
        val q = searchQuery.lowercase(Locale.US)
        val filtered = latestAllRows.filter { row ->
            val p = row.profile
            val matchesFilter = when (activeFilter) {
                DataFilter.ALL -> true
                DataFilter.SUGGESTIONS -> row.suggestion != null
                DataFilter.PROVEN_FAST -> row.isProvenFast
                DataFilter.MAX_SPEED -> p.scheduleMode == MODE_INTERVAL && p.pollIntervalMs <= 0L
                DataFilter.TIMED -> p.scheduleMode == MODE_INTERVAL && p.pollIntervalMs > 0L
                DataFilter.STATIC -> p.scheduleMode == MODE_STATIC
                DataFilter.DISABLED -> p.scheduleMode == MODE_DISABLED
                DataFilter.LOCKED -> p.isLocked
            }
            if (!matchesFilter) return@filter false
            if (q.isEmpty()) return@filter true

            val pidHex = String.format(Locale.US, "0x%02x", p.pidHex and 0xFF)
            val pidBare = String.format(Locale.US, "%02x", p.pidHex and 0xFF)
            p.metricName.lowercase(Locale.US).contains(q) ||
                row.description.lowercase(Locale.US).contains(q) ||
                pidHex.contains(q) ||
                pidBare == q
        }

        adapter.submitList(filtered)

        if (filtered.isEmpty()) {
            binding.tvEmptyMetrics.visibility = View.VISIBLE
            binding.tvEmptyMetrics.text = if (latestAllRows.isEmpty()) {
                "No ECU metrics discovered yet.\nConnect to your vehicle's OBD-II adapter to automatically discover and measure supported metrics."
            } else {
                "No metrics match the selected filter or search query."
            }
        } else {
            binding.tvEmptyMetrics.visibility = View.GONE
        }
    }

    override fun onDestroyView() {
        _binding = null
        super.onDestroyView()
    }

    private class MetricProfileAdapter(
        private val onRowClicked: (MetricRowItem) -> Unit,
        private val onToggleEnabled: (MetricRowItem, Boolean) -> Unit,
        private val onApplySuggestionClicked: (MetricRowItem, OptimizationSuggestion) -> Unit
    ) : ListAdapter<MetricRowItem, MetricProfileAdapter.VH>(DIFF) {

        inner class VH(val itemBinding: ItemMetricProfileBinding) : RecyclerView.ViewHolder(itemBinding.root) {
            fun bind(row: MetricRowItem) {
                val p = row.profile
                val pidHex = String.format(Locale.US, "0x%02X", p.pidHex and 0xFF)
                val lockPrefix = if (p.isLocked) "[Locked] " else ""
                itemBinding.tvMetricHeader.text = "$lockPrefix${p.metricName}  $pidHex"
                itemBinding.tvMetricDescription.text = row.description
                itemBinding.tvRateBadge.text = row.rateBadge
                itemBinding.tvLatestValue.text = row.formattedValue
                itemBinding.tvVelocityStat.text = row.velocityStatText

                // Guard switch listener from firing on RecyclerView re-bind
                itemBinding.switchMetricEnabled.setOnCheckedChangeListener(null)
                itemBinding.switchMetricEnabled.isChecked = p.scheduleMode != MODE_DISABLED
                itemBinding.switchMetricEnabled.setOnCheckedChangeListener { _, isChecked ->
                    onToggleEnabled(row, isChecked)
                }

                val suggestion = row.suggestion
                if (suggestion != null) {
                    itemBinding.layoutInlineSuggestion.visibility = View.VISIBLE
                    itemBinding.tvSuggestionReason.text = suggestion.reason
                    itemBinding.btnStepDownInline.text = suggestion.buttonLabel
                    itemBinding.btnStepDownInline.setOnClickListener {
                        onApplySuggestionClicked(row, suggestion)
                    }
                } else {
                    itemBinding.layoutInlineSuggestion.visibility = View.GONE
                    itemBinding.btnStepDownInline.setOnClickListener(null)
                }

                itemBinding.cardMetricRow.setOnClickListener {
                    onRowClicked(row)
                }
            }
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val b = ItemMetricProfileBinding.inflate(LayoutInflater.from(parent.context), parent, false)
            return VH(b)
        }

        override fun onBindViewHolder(holder: VH, position: Int) {
            holder.bind(getItem(position))
        }

        companion object {
            private val DIFF = object : DiffUtil.ItemCallback<MetricRowItem>() {
                override fun areItemsTheSame(oldItem: MetricRowItem, newItem: MetricRowItem): Boolean {
                    return oldItem.profile.metricName == newItem.profile.metricName
                }

                override fun areContentsTheSame(oldItem: MetricRowItem, newItem: MetricRowItem): Boolean {
                    return oldItem == newItem
                }
            }
        }
    }
}
