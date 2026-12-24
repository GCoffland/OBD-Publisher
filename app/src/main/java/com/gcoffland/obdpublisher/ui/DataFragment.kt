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
    val pollingBadge: String,
    val boundsReadoutText: String,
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
        maximumFractionDigits = 4
    }
    private val intFormat = NumberFormat.getIntegerInstance(Locale.US)

    private enum class DataFilter {
        ALL,
        ACTIONABLE,
        MAX_SPEED,
        TIMED,
        STATIC,
        LOCKED,
        DISABLED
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
                    val targetShort = MetricOptimizer.formatRateShort(suggestion.targetMode, suggestion.targetIntervalMs)
                    Snackbar.make(
                        binding.root,
                        "Set ${row.profile.metricName} → $targetShort",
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
                R.id.chipFilterActionable -> DataFilter.ACTIONABLE
                R.id.chipFilterMaxSpeed -> DataFilter.MAX_SPEED
                R.id.chipFilterTimed -> DataFilter.TIMED
                R.id.chipFilterStatic -> DataFilter.STATIC
                R.id.chipFilterLocked -> DataFilter.LOCKED
                R.id.chipFilterDisabled -> DataFilter.DISABLED
                else -> DataFilter.ALL
            }
            renderFilteredRows()
        }

        binding.btnApplyAllSafeBounds.setOnClickListener {
            viewLifecycleOwner.lifecycleScope.launch {
                val minStaticMs = prefs.current.optimizerMinObservationMs
                val count = repo.applyAllSafeBounds(minStaticCumulativeMs = minStaticMs)
                if (_binding != null) {
                    Snackbar.make(
                        binding.root,
                        "Applied safe bounds to $count metric${if (count == 1) "" else "s"}",
                        Snackbar.LENGTH_SHORT
                    ).show()
                }
            }
        }

        binding.btnResetAllBounds.setOnClickListener {
            MaterialAlertDialogBuilder(requireContext())
                .setTitle("Reset All Proven Bounds?")
                .setMessage(
                    "This clears measured Min Proven Hold times, Max Hold Ceilings, interior state counts, " +
                        "and zero-change ride totals for all metrics while keeping your current polling schedules."
                )
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Reset Bounds") { _, _ ->
                    viewLifecycleOwner.lifecycleScope.launch {
                        repo.resetAllBounds()
                        if (_binding != null) {
                            Snackbar.make(binding.root, "Reset Proven Bounds for all metrics", Snackbar.LENGTH_SHORT).show()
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
                    buildUiSnapshot(
                        profiles = snapshotMap.values.sortedWith(compareBy({ it.pidHex }, { it.metricName })),
                        liveValues = liveValues,
                        cfg = cfg
                    )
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
        val minStaticMs = cfg.optimizerMinObservationMs

        return profiles.map { p ->
            val live = liveValues[p.metricName]
            val formattedVal = formatMetricValue(p, live, unitSys)
            val pollingBadge = MetricOptimizer.formatPollingBadge(p.scheduleMode, p.pollIntervalMs)
            val suggestion = MetricOptimizer.computeSuggestion(p, minStaticCumulativeMs = minStaticMs)
            val boundsText = MetricOptimizer.formatBoundsReadout(p)
            MetricRowItem(
                profile = p,
                description = ObdPidCatalog.labelForMetric(p.metricName),
                formattedValue = formattedVal,
                pollingBadge = pollingBadge,
                boundsReadoutText = boundsText,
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

    private fun renderSummaryHeader(rows: List<MetricRowItem>) {
        var maxCnt = 0
        var timedCnt = 0
        var staticCnt = 0
        var disabledCnt = 0
        var actionableCnt = 0

        for (r in rows) {
            when (r.profile.scheduleMode) {
                MODE_DISABLED -> disabledCnt++
                MODE_STATIC -> staticCnt++
                MODE_INTERVAL -> if (r.profile.pollIntervalMs <= 0L) maxCnt++ else timedCnt++
            }
            if (r.suggestion != null) actionableCnt++
        }

        binding.tvSummaryCounts.text =
            "${rows.size} Metrics • $maxCnt Max Speed • $timedCnt Timed • $staticCnt Static • $disabledCnt Disabled"

        binding.chipFilterActionable.text = "Actionable ($actionableCnt)"
        binding.btnApplyAllSafeBounds.text = "Apply All Safe Bounds ($actionableCnt)"
        binding.btnApplyAllSafeBounds.isEnabled = actionableCnt > 0
    }

    private fun renderFilteredRows() {
        val q = searchQuery.lowercase(Locale.US)
        val filtered = latestAllRows.filter { row ->
            val p = row.profile
            val matchesFilter = when (activeFilter) {
                DataFilter.ALL -> true
                DataFilter.ACTIONABLE -> row.suggestion != null
                DataFilter.MAX_SPEED -> p.scheduleMode == MODE_INTERVAL && p.pollIntervalMs <= 0L
                DataFilter.TIMED -> p.scheduleMode == MODE_INTERVAL && p.pollIntervalMs > 0L
                DataFilter.STATIC -> p.scheduleMode == MODE_STATIC
                DataFilter.LOCKED -> p.isLocked
                DataFilter.DISABLED -> p.scheduleMode == MODE_DISABLED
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
                val lockIcon = if (p.isLocked) "🔒 " else ""
                itemBinding.tvMetricHeader.text = "$lockIcon${p.metricName}  $pidHex"
                itemBinding.tvMetricDescription.text = row.description
                itemBinding.tvRateBadge.text = row.pollingBadge
                itemBinding.tvLatestValue.text = row.formattedValue
                itemBinding.tvBoundsReadout.text = row.boundsReadoutText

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
                    itemBinding.btnApplySafeBoundInline.text = suggestion.buttonLabel
                    itemBinding.btnApplySafeBoundInline.setOnClickListener {
                        onApplySuggestionClicked(row, suggestion)
                    }
                } else {
                    itemBinding.layoutInlineSuggestion.visibility = View.GONE
                    itemBinding.btnApplySafeBoundInline.setOnClickListener(null)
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
