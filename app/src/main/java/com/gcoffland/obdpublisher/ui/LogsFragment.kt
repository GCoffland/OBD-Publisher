package com.gcoffland.obdpublisher.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.FileProvider
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.gcoffland.obdpublisher.R
import com.gcoffland.obdpublisher.config.DaemonPrefs
import com.gcoffland.obdpublisher.databinding.FragmentLogsBinding
import com.gcoffland.obdpublisher.log.AppLogger
import com.gcoffland.obdpublisher.log.LogCategory
import com.gcoffland.obdpublisher.log.LogEntry
import com.gcoffland.obdpublisher.log.LogLevel
import com.google.android.material.snackbar.Snackbar
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class LogsFragment : Fragment() {

    private var _binding: FragmentLogsBinding? = null
    private val binding get() = _binding!!

    private val adapter = LogListAdapter()
    private var activeFilter: FilterMode = FilterMode.ALL
    private var latestVisibleEntries: List<LogEntry> = emptyList()

    private enum class FilterMode {
        ALL, ERROR, TRIGGER, OBD, OPTIMIZER, RBE, SQLITE, MQTT, MTLS
    }

    private val createDocumentLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("text/plain")
    ) { uri ->
        if (uri != null) {
            val ctx = requireContext()
            val summary = DaemonPrefs.getInstance(ctx).current.redactedSummary()
            viewLifecycleOwner.lifecycleScope.launch(Dispatchers.IO) {
                try {
                    ctx.contentResolver.openOutputStream(uri)?.use { os ->
                        AppLogger.exportToStream(ctx, os, summary)
                    }
                    withContext(Dispatchers.Main) {
                        _binding?.let {
                            Snackbar.make(it.root, "Saved diagnostic log file", Snackbar.LENGTH_LONG).show()
                        }
                    }
                } catch (t: Throwable) {
                    withContext(Dispatchers.Main) {
                        _binding?.let {
                            Snackbar.make(it.root, "Save failed: ${t.message}", Snackbar.LENGTH_LONG).show()
                        }
                    }
                }
            }
        }
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentLogsBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        val layoutManager = LinearLayoutManager(requireContext())
        binding.rvLogs.layoutManager = layoutManager
        binding.rvLogs.adapter = adapter

        binding.chipGroupFilter.setOnCheckedStateChangeListener { _, checkedIds ->
            activeFilter = when (checkedIds.firstOrNull()) {
                R.id.chipError -> FilterMode.ERROR
                R.id.chipTrigger -> FilterMode.TRIGGER
                R.id.chipObd -> FilterMode.OBD
                R.id.chipOptimizer -> FilterMode.OPTIMIZER
                R.id.chipRbe -> FilterMode.RBE
                R.id.chipSqlite -> FilterMode.SQLITE
                R.id.chipMqtt -> FilterMode.MQTT
                R.id.chipMtls -> FilterMode.MTLS
                else -> FilterMode.ALL
            }
            applyFilterAndSubmit(AppLogger.entriesFlow.value, scrollToBottom = true)
        }

        binding.btnShareLog.setOnClickListener {
            shareCombinedLogFile()
        }

        binding.btnSaveDownloads.setOnClickListener {
            saveLogToDownloads()
        }

        binding.btnCopyLogs.setOnClickListener {
            val text = latestVisibleEntries.joinToString("\n") { it.formattedLine }
            val cm = requireContext().getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("OBD Publisher Logs", text))
            Snackbar.make(
                binding.root,
                "Copied ${latestVisibleEntries.size} log lines to clipboard",
                Snackbar.LENGTH_SHORT
            ).show()
        }

        binding.btnClearLogs.setOnClickListener {
            AppLogger.clear()
        }

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                AppLogger.entriesFlow.collect { allEntries ->
                    val atBottom = !binding.rvLogs.canScrollVertically(1)
                    applyFilterAndSubmit(allEntries, scrollToBottom = atBottom)
                }
            }
        }
    }

    private fun applyFilterAndSubmit(allEntries: List<LogEntry>, scrollToBottom: Boolean) {
        val filtered = when (activeFilter) {
            FilterMode.ALL -> allEntries
            FilterMode.ERROR -> allEntries.filter { it.level == LogLevel.ERROR || it.level == LogLevel.WARN }
            FilterMode.TRIGGER -> allEntries.filter { it.category == LogCategory.TRIGGER || it.category == LogCategory.SERVICE }
            FilterMode.OBD -> allEntries.filter { it.category == LogCategory.OBD || it.category == LogCategory.BT }
            FilterMode.OPTIMIZER -> allEntries.filter { it.category == LogCategory.OPTIMIZER }
            FilterMode.RBE -> allEntries.filter { it.category == LogCategory.RBE }
            FilterMode.SQLITE -> allEntries.filter { it.category == LogCategory.SQLITE || it.category == LogCategory.UPLOAD }
            FilterMode.MQTT -> allEntries.filter { it.category == LogCategory.MQTT || it.category == LogCategory.UPLOAD }
            FilterMode.MTLS -> allEntries.filter { it.category == LogCategory.MTLS }
        }
        latestVisibleEntries = filtered
        adapter.submitList(filtered) {
            if (scrollToBottom && filtered.isNotEmpty() && _binding != null) {
                binding.rvLogs.scrollToPosition(filtered.size - 1)
            }
        }
    }

    private fun shareCombinedLogFile() {
        val ctx = requireContext()
        val summary = DaemonPrefs.getInstance(ctx).current.redactedSummary()
        viewLifecycleOwner.lifecycleScope.launch(Dispatchers.IO) {
            try {
                val exportFile = AppLogger.createShareableExportFile(ctx, summary)
                val uri = FileProvider.getUriForFile(
                    ctx,
                    "${ctx.packageName}.fileprovider",
                    exportFile
                )
                withContext(Dispatchers.Main) {
                    val shareIntent = Intent(Intent.ACTION_SEND).apply {
                        type = "text/plain"
                        putExtra(Intent.EXTRA_SUBJECT, "OBD Publisher Diagnostic Logs")
                        putExtra(Intent.EXTRA_STREAM, uri)
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    startActivity(Intent.createChooser(shareIntent, "Share OBD Publisher Diagnostic Logs"))
                }
            } catch (t: Throwable) {
                withContext(Dispatchers.Main) {
                    _binding?.let {
                        Snackbar.make(it.root, "Share failed: ${t.message}", Snackbar.LENGTH_LONG).show()
                    }
                }
            }
        }
    }

    private fun saveLogToDownloads() {
        val ctx = requireContext()
        val fileName = "obd_publisher_${System.currentTimeMillis()}.log"
        val summary = DaemonPrefs.getInstance(ctx).current.redactedSummary()

        viewLifecycleOwner.lifecycleScope.launch(Dispatchers.IO) {
            try {
                val values = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                    put(MediaStore.Downloads.MIME_TYPE, "text/plain")
                    put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                    put(MediaStore.Downloads.IS_PENDING, 1)
                }
                val resolver = ctx.contentResolver
                val itemUri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                    ?: throw IllegalStateException("MediaStore.Downloads returned null URI")

                resolver.openOutputStream(itemUri)?.use { os ->
                    AppLogger.exportToStream(ctx, os, summary)
                } ?: throw IllegalStateException("Could not open output stream to Downloads")

                values.clear()
                values.put(MediaStore.Downloads.IS_PENDING, 0)
                resolver.update(itemUri, values, null, null)

                withContext(Dispatchers.Main) {
                    _binding?.let {
                        Snackbar.make(
                            it.root,
                            "Saved to Downloads/$fileName",
                            Snackbar.LENGTH_LONG
                        ).show()
                    }
                }
            } catch (_: Throwable) {
                withContext(Dispatchers.Main) {
                    createDocumentLauncher.launch(fileName)
                }
            }
        }
    }

    private class LogListAdapter : ListAdapter<LogEntry, LogListAdapter.VH>(DIFF) {

        class VH(val tv: TextView) : RecyclerView.ViewHolder(tv)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val view = LayoutInflater.from(parent.context)
                .inflate(R.layout.item_log_entry, parent, false) as TextView
            return VH(view)
        }

        override fun onBindViewHolder(holder: VH, position: Int) {
            val item = getItem(position)
            holder.tv.text = item.formattedLine
            holder.tv.setTextColor(
                when (item.level) {
                    LogLevel.ERROR -> Color.parseColor("#FF7B72")
                    LogLevel.WARN -> Color.parseColor("#F2CC60")
                    LogLevel.DEBUG -> Color.parseColor("#8B949E")
                    LogLevel.INFO -> Color.parseColor("#E4E8EE")
                }
            )
        }

        companion object {
            private val DIFF = object : DiffUtil.ItemCallback<LogEntry>() {
                override fun areItemsTheSame(oldItem: LogEntry, newItem: LogEntry): Boolean =
                    oldItem.id == newItem.id

                override fun areContentsTheSame(oldItem: LogEntry, newItem: LogEntry): Boolean =
                    oldItem == newItem
            }
        }
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }
}
