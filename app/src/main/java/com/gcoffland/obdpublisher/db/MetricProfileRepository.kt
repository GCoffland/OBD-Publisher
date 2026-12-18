package com.gcoffland.obdpublisher.db

import android.content.Context
import com.gcoffland.obdpublisher.log.AppLogger
import com.gcoffland.obdpublisher.log.LogCategory
import com.gcoffland.obdpublisher.obd.DecodedReading
import com.gcoffland.obdpublisher.obd.MetricObservationSession
import com.gcoffland.obdpublisher.obd.MetricOptimizer
import com.gcoffland.obdpublisher.obd.OptimizationSuggestion
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

class MetricProfileRepository private constructor(context: Context) {

    private val dao: MetricProfileDao = TelemetryDatabase.getInstance(context).metricProfileDao()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutex = Mutex()

    /** Reactive Room query observed by DataFragment UI. */
    val profilesFlow: Flow<List<MetricProfileEntity>> = dao.observeAll()

    /** Fast in-memory map observed directly by ObdPoller's deadline scheduler with zero DB stall. */
    private val _scheduleSnapshotFlow = MutableStateFlow<Map<String, MetricProfileEntity>>(emptyMap())
    val scheduleSnapshotFlow: StateFlow<Map<String, MetricProfileEntity>> = _scheduleSnapshotFlow.asStateFlow()

    /** Live instantaneous display values (updated even within deadband for smooth UI display). */
    private val _liveValuesFlow = MutableStateFlow<Map<String, DecodedReading>>(emptyMap())
    val liveValuesFlow: StateFlow<Map<String, DecodedReading>> = _liveValuesFlow.asStateFlow()

    private var lastDbFlushMs: Long = 0L
    private val dirtyProfiles = LinkedHashMap<String, MetricProfileEntity>()

    init {
        scope.launch {
            mutex.withLock {
                val initial = dao.getAll().associateBy { it.metricName }
                _scheduleSnapshotFlow.value = initial
            }
        }
    }

    suspend fun ensureLoaded(): Map<String, MetricProfileEntity> = mutex.withLock {
        if (_scheduleSnapshotFlow.value.isEmpty()) {
            val loaded = dao.getAll().associateBy { it.metricName }
            _scheduleSnapshotFlow.value = loaded
        }
        _scheduleSnapshotFlow.value
    }

    /**
     * Records decoded readings into MetricObservationSession, updates in-memory map immediately,
     * and batches Room upserts (~1.5s throttle or on new metric discovery) to protect flash wear.
     */
    suspend fun recordSessionReadings(
        session: MetricObservationSession,
        readings: List<DecodedReading>,
        defaultNewIntervalMs: Long,
        forceFlushToDisk: Boolean = false
    ) {
        if (readings.isEmpty()) return
        // Update live display values immediately for Data tab
        val liveMap = HashMap(_liveValuesFlow.value)
        for (r in readings) {
            liveMap[r.metric] = r
        }
        _liveValuesFlow.value = liveMap

        var discoveredNewMetric = false
        val toFlushNow = ArrayList<MetricProfileEntity>()

        mutex.withLock {
            val currentMap = LinkedHashMap(_scheduleSnapshotFlow.value)
            for (r in readings) {
                val existing = currentMap[r.metric]
                if (existing == null) discoveredNewMetric = true

                val obs = session.observe(
                    existing = existing,
                    metricName = r.metric,
                    pidHex = r.pid,
                    value = r.value,
                    nowMs = r.timestampMs,
                    defaultNewIntervalMs = defaultNewIntervalMs
                )
                currentMap[r.metric] = obs.updatedProfile
                dirtyProfiles[r.metric] = obs.updatedProfile

                if (obs.staticMetricChangedAlert) {
                    AppLogger.i(
                        LogCategory.OPTIMIZER,
                        "Static metric ${r.metric} changed! Suggesting re-enabling interval polling"
                    )
                }
            }
            _scheduleSnapshotFlow.value = currentMap

            val now = System.currentTimeMillis()
            if (forceFlushToDisk || discoveredNewMetric || (now - lastDbFlushMs) >= 1_500L) {
                toFlushNow.addAll(dirtyProfiles.values)
                dirtyProfiles.clear()
                lastDbFlushMs = now
            }
        }

        if (toFlushNow.isNotEmpty()) {
            dao.upsertAll(toFlushNow)
        }
    }

    suspend fun flushDirtyProfilesToDisk() {
        val pending = mutex.withLock {
            if (dirtyProfiles.isEmpty()) emptyList()
            else ArrayList(dirtyProfiles.values).also {
                dirtyProfiles.clear()
                lastDbFlushMs = System.currentTimeMillis()
            }
        }
        if (pending.isNotEmpty()) {
            dao.upsertAll(pending)
        }
    }

    suspend fun updateMetricConfig(
        metricName: String,
        scheduleMode: String,
        pollIntervalMs: Long,
        isLocked: Boolean
    ) {
        val updated = mutex.withLock {
            val currentMap = LinkedHashMap(_scheduleSnapshotFlow.value)
            val existing = currentMap[metricName] ?: dao.getByName(metricName) ?: return
            val rateChanged = existing.scheduleMode != scheduleMode || existing.pollIntervalMs != pollIntervalMs
            val enteringStatic = existing.scheduleMode != MetricProfileEntity.MODE_STATIC &&
                scheduleMode == MetricProfileEntity.MODE_STATIC
            val next = existing.copy(
                scheduleMode = scheduleMode,
                pollIntervalMs = pollIntervalMs.coerceAtLeast(0L),
                isLocked = isLocked,
                observedAtCurrentIntervalMs = if (rateChanged) 0L else existing.observedAtCurrentIntervalMs,
                tripsAtCurrentInterval = if (rateChanged) 0 else existing.tripsAtCurrentInterval,
                lastChangeTimestampMs = if (enteringStatic) null else existing.lastChangeTimestampMs
            )
            currentMap[metricName] = next
            dirtyProfiles.remove(metricName)
            _scheduleSnapshotFlow.value = currentMap
            next
        }
        dao.upsert(updated)
        AppLogger.i(
            LogCategory.OPTIMIZER,
            "Updated metric config ${updated.metricName}: mode=${updated.scheduleMode}, " +
                "interval=${MetricOptimizer.formatRateBadge(updated.scheduleMode, updated.pollIntervalMs)}, locked=${updated.isLocked}"
        )
    }

    suspend fun toggleMetricEnabled(metricName: String, enabled: Boolean) {
        val updated = mutex.withLock {
            val currentMap = LinkedHashMap(_scheduleSnapshotFlow.value)
            val existing = currentMap[metricName] ?: dao.getByName(metricName) ?: return
            val targetMode = if (enabled) {
                if (existing.scheduleMode == MetricProfileEntity.MODE_DISABLED) {
                    MetricProfileEntity.MODE_INTERVAL
                } else {
                    existing.scheduleMode
                }
            } else {
                MetricProfileEntity.MODE_DISABLED
            }
            if (targetMode == existing.scheduleMode) return
            val next = existing.copy(scheduleMode = targetMode)
            currentMap[metricName] = next
            dirtyProfiles.remove(metricName)
            _scheduleSnapshotFlow.value = currentMap
            next
        }
        dao.upsert(updated)
        AppLogger.i(
            LogCategory.OPTIMIZER,
            "Metric ${updated.metricName} ${if (enabled) "ENABLED" else "DISABLED"} " +
                "(${MetricOptimizer.formatRateBadge(updated.scheduleMode, updated.pollIntervalMs)})"
        )
    }

    suspend fun applySuggestionForMetric(metricName: String, suggestion: OptimizationSuggestion) {
        val pair = mutex.withLock {
            val currentMap = LinkedHashMap(_scheduleSnapshotFlow.value)
            val existing = currentMap[metricName] ?: dao.getByName(metricName) ?: return
            val oldBadge = MetricOptimizer.formatRateBadge(existing.scheduleMode, existing.pollIntervalMs)
            val next = MetricOptimizer.applySuggestion(existing, suggestion)
            currentMap[metricName] = next
            dirtyProfiles.remove(metricName)
            _scheduleSnapshotFlow.value = currentMap
            oldBadge to next
        }
        val (oldBadge, next) = pair
        dao.upsert(next)
        val newBadge = MetricOptimizer.formatRateBadge(next.scheduleMode, next.pollIntervalMs)
        AppLogger.i(
            LogCategory.OPTIMIZER,
            "Stepped down ${next.metricName}: $oldBadge -> $newBadge (${suggestion.reason})"
        )
    }

    suspend fun applyAllSuggestions(minObservationMs: Long, minTrips: Int = MetricOptimizer.DEFAULT_MIN_TRIPS): Int {
        data class AppliedLog(val metricName: String, val oldBadge: String, val newBadge: String, val reason: String)
        val appliedLogs = ArrayList<AppliedLog>()
        val toPersist = ArrayList<MetricProfileEntity>()

        mutex.withLock {
            val currentMap = LinkedHashMap(_scheduleSnapshotFlow.value)
            for ((name, existing) in currentMap.entries.toList()) {
                val suggestion = MetricOptimizer.computeSuggestion(existing, minObservationMs, minTrips)
                    ?: continue
                val oldBadge = MetricOptimizer.formatRateBadge(existing.scheduleMode, existing.pollIntervalMs)
                val next = MetricOptimizer.applySuggestion(existing, suggestion)
                val newBadge = MetricOptimizer.formatRateBadge(next.scheduleMode, next.pollIntervalMs)
                currentMap[name] = next
                dirtyProfiles.remove(name)
                toPersist.add(next)
                appliedLogs.add(AppliedLog(name, oldBadge, newBadge, suggestion.reason))
            }
            if (toPersist.isNotEmpty()) {
                _scheduleSnapshotFlow.value = currentMap
            }
        }

        if (toPersist.isNotEmpty()) {
            dao.upsertAll(toPersist)
            for (item in appliedLogs) {
                AppLogger.i(
                    LogCategory.OPTIMIZER,
                    "Stepped down ${item.metricName}: ${item.oldBadge} -> ${item.newBadge} (${item.reason})"
                )
            }
        }
        return toPersist.size
    }

    suspend fun resetStatsForMetric(metricName: String) {
        mutex.withLock {
            val currentMap = LinkedHashMap(_scheduleSnapshotFlow.value)
            val existing = currentMap[metricName]
            if (existing != null) {
                currentMap[metricName] = existing.copy(
                    minChangeIntervalMs = null,
                    totalChangesEver = 0L,
                    observedAtCurrentIntervalMs = 0L,
                    tripsAtCurrentInterval = 0,
                    lastChangeTimestampMs = null
                )
                dirtyProfiles.remove(metricName)
                _scheduleSnapshotFlow.value = currentMap
            }
        }
        dao.resetStatsForMetric(metricName)
        AppLogger.i(LogCategory.OPTIMIZER, "Reset change-velocity stats for metric '$metricName'")
    }

    suspend fun resetAllStats() {
        mutex.withLock {
            val currentMap = LinkedHashMap(_scheduleSnapshotFlow.value)
            for ((k, v) in currentMap) {
                currentMap[k] = v.copy(
                    minChangeIntervalMs = null,
                    totalChangesEver = 0L,
                    observedAtCurrentIntervalMs = 0L,
                    tripsAtCurrentInterval = 0,
                    lastChangeTimestampMs = null
                )
            }
            dirtyProfiles.clear()
            _scheduleSnapshotFlow.value = currentMap
        }
        dao.resetAllStats()
        AppLogger.i(LogCategory.OPTIMIZER, "Reset change-velocity stats for ALL metrics")
    }

    companion object {
        @Volatile
        private var instance: MetricProfileRepository? = null

        fun getInstance(context: Context): MetricProfileRepository {
            return instance ?: synchronized(this) {
                instance ?: MetricProfileRepository(context.applicationContext).also { instance = it }
            }
        }
    }
}
