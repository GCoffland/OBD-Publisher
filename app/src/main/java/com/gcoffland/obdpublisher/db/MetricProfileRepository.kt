package com.gcoffland.obdpublisher.db

import android.content.Context
import com.gcoffland.obdpublisher.log.AppLogger
import com.gcoffland.obdpublisher.log.LogCategory
import com.gcoffland.obdpublisher.obd.DecodedReading
import com.gcoffland.obdpublisher.obd.MetricOptimizer
import com.gcoffland.obdpublisher.obd.OptimizationSuggestion
import com.gcoffland.obdpublisher.obd.ProvenBoundsTracker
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

    /** Live instantaneous display values (updated on every raw poll even when RBE suppresses queue writes). */
    private val _liveValuesFlow = MutableStateFlow<Map<String, DecodedReading>>(emptyMap())
    val liveValuesFlow: StateFlow<Map<String, DecodedReading>> = _liveValuesFlow.asStateFlow()

    /** Increments whenever all metric profiles are wiped to defaults so an active ObdPoller resets mid-ride state. */
    private val _resetEpochFlow = MutableStateFlow(0L)
    val resetEpochFlow: StateFlow<Long> = _resetEpochFlow.asStateFlow()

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
     * Feeds 100% of raw polled readings into ProvenBoundsTracker BEFORE RBE deduplication,
     * updates the live in-memory map immediately, and batches Room upserts (~1.5s throttle
     * or immediately on new metric discovery / interior state bound change).
     */
    suspend fun recordRawPolledReadings(
        tracker: ProvenBoundsTracker,
        readings: List<DecodedReading>,
        defaultNewIntervalMs: Long,
        forceFlushToDisk: Boolean = false
    ) {
        if (readings.isEmpty()) return

        val liveMap = HashMap(_liveValuesFlow.value)
        for (r in readings) {
            liveMap[r.metric] = r
        }
        _liveValuesFlow.value = liveMap

        var immediateFlushNeeded = false
        val toFlushNow = ArrayList<MetricProfileEntity>()

        mutex.withLock {
            val currentMap = LinkedHashMap(_scheduleSnapshotFlow.value)
            for (r in readings) {
                val existing = currentMap[r.metric]
                if (existing == null) immediateFlushNeeded = true

                val obs = tracker.observe(
                    existing = existing,
                    metricName = r.metric,
                    pidHex = r.pid,
                    value = r.value,
                    nowMs = r.timestampMs,
                    defaultNewIntervalMs = defaultNewIntervalMs
                )
                currentMap[r.metric] = obs.updatedProfile
                dirtyProfiles[r.metric] = obs.updatedProfile

                if (obs.completedInteriorState) {
                    immediateFlushNeeded = true
                }
                if (obs.staticMetricChangedAlert) {
                    immediateFlushNeeded = true
                    AppLogger.i(
                        LogCategory.OPTIMIZER,
                        "Static metric ${r.metric} changed value! Recommending interval re-probe"
                    )
                }
            }
            _scheduleSnapshotFlow.value = currentMap

            val now = System.currentTimeMillis()
            if (forceFlushToDisk || immediateFlushNeeded || (now - lastDbFlushMs) >= 1_500L) {
                toFlushNow.addAll(dirtyProfiles.values)
                dirtyProfiles.clear()
                lastDbFlushMs = now
            }
        }

        if (toFlushNow.isNotEmpty()) {
            dao.upsertAll(toFlushNow)
        }
    }

    /**
     * Commits end-of-ride zero-change statistics (without scoring unbracketed final states)
     * and flushes all dirty metric_profiles rows to Room.
     */
    suspend fun finalizeRideAndFlush(tracker: ProvenBoundsTracker) {
        val pending = mutex.withLock {
            val currentMap = LinkedHashMap(_scheduleSnapshotFlow.value)
            val finalizedUpdates = tracker.finalizeRide(currentMap)
            for ((name, updated) in finalizedUpdates) {
                currentMap[name] = updated
                dirtyProfiles[name] = updated
            }
            if (finalizedUpdates.isNotEmpty()) {
                _scheduleSnapshotFlow.value = currentMap
            }
            if (dirtyProfiles.isEmpty()) {
                emptyList()
            } else {
                ArrayList(dirtyProfiles.values).also {
                    dirtyProfiles.clear()
                    lastDbFlushMs = System.currentTimeMillis()
                }
            }
        }
        if (pending.isNotEmpty()) {
            dao.upsertAll(pending)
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
        val toPersist = ArrayList<MetricProfileEntity>()
        val updated = mutex.withLock {
            val currentMap = LinkedHashMap(_scheduleSnapshotFlow.value)
            val existing = currentMap[metricName] ?: dao.getByName(metricName) ?: return
            val isSlowdown = (scheduleMode == MetricProfileEntity.MODE_STATIC && existing.scheduleMode != MetricProfileEntity.MODE_STATIC) ||
                (scheduleMode == MetricProfileEntity.MODE_DISABLED && existing.scheduleMode != MetricProfileEntity.MODE_DISABLED) ||
                (scheduleMode == MetricProfileEntity.MODE_INTERVAL &&
                    existing.scheduleMode == MetricProfileEntity.MODE_INTERVAL &&
                    pollIntervalMs > existing.pollIntervalMs)

            val next = existing.copy(
                scheduleMode = scheduleMode,
                pollIntervalMs = pollIntervalMs.coerceAtLeast(0L),
                isLocked = isLocked
            )
            currentMap[metricName] = next
            dirtyProfiles.remove(metricName)
            toPersist.add(next)

            if (isSlowdown) {
                for (reprobed in MetricOptimizer.resetCensoredZeroLowerBoundsForReprobe(currentMap)) {
                    currentMap[reprobed.metricName] = reprobed
                    dirtyProfiles.remove(reprobed.metricName)
                    toPersist.add(reprobed)
                }
            }

            _scheduleSnapshotFlow.value = currentMap
            next
        }
        dao.upsertAll(toPersist)
        AppLogger.i(
            LogCategory.OPTIMIZER,
            "Updated metric config ${updated.metricName}: mode=${updated.scheduleMode}, " +
                "rate=${MetricOptimizer.formatRateShort(updated.scheduleMode, updated.pollIntervalMs)}, locked=${updated.isLocked}"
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
                "(${MetricOptimizer.formatRateShort(updated.scheduleMode, updated.pollIntervalMs)})"
        )
    }

    suspend fun applySuggestionForMetric(metricName: String, suggestion: OptimizationSuggestion) {
        val toPersist = ArrayList<MetricProfileEntity>()
        var reprobedCount = 0

        val (oldBadge, next) = mutex.withLock {
            val currentMap = LinkedHashMap(_scheduleSnapshotFlow.value)
            val existing = currentMap[metricName] ?: dao.getByName(metricName) ?: return
            val oldRate = MetricOptimizer.formatRateShort(existing.scheduleMode, existing.pollIntervalMs)
            val updated = MetricOptimizer.applySuggestion(existing, suggestion)
            currentMap[metricName] = updated
            dirtyProfiles.remove(metricName)
            toPersist.add(updated)

            if (suggestion.isSlowdown) {
                val reprobed = MetricOptimizer.resetCensoredZeroLowerBoundsForReprobe(currentMap)
                for (r in reprobed) {
                    currentMap[r.metricName] = r
                    dirtyProfiles.remove(r.metricName)
                    toPersist.add(r)
                }
                reprobedCount = reprobed.size
            }

            _scheduleSnapshotFlow.value = currentMap
            oldRate to updated
        }

        dao.upsertAll(toPersist)
        val newBadge = MetricOptimizer.formatRateShort(next.scheduleMode, next.pollIntervalMs)
        AppLogger.i(
            LogCategory.OPTIMIZER,
            "Applied safe bound ${next.metricName}: $oldBadge -> $newBadge (${suggestion.reason})" +
                if (reprobedCount > 0) " [re-probing $reprobedCount 0ms metrics]" else ""
        )
    }

    suspend fun applyAllSafeBounds(
        minStaticCumulativeMs: Long,
        minZeroChangeRides: Int = MetricOptimizer.DEFAULT_MIN_ZERO_CHANGE_RIDES
    ): Int {
        data class AppliedLog(val metricName: String, val oldBadge: String, val newBadge: String, val reason: String)
        val appliedLogs = ArrayList<AppliedLog>()
        val toPersist = LinkedHashMap<String, MetricProfileEntity>()
        var anySlowdownApplied = false
        var reprobedCount = 0

        mutex.withLock {
            val currentMap = LinkedHashMap(_scheduleSnapshotFlow.value)
            for ((name, existing) in currentMap.entries.toList()) {
                val suggestion = MetricOptimizer.computeSuggestion(
                    profile = existing,
                    minStaticCumulativeMs = minStaticCumulativeMs,
                    minZeroChangeRides = minZeroChangeRides
                ) ?: continue

                if (suggestion.isSlowdown) anySlowdownApplied = true
                val oldBadge = MetricOptimizer.formatRateShort(existing.scheduleMode, existing.pollIntervalMs)
                val next = MetricOptimizer.applySuggestion(existing, suggestion)
                val newBadge = MetricOptimizer.formatRateShort(next.scheduleMode, next.pollIntervalMs)
                currentMap[name] = next
                dirtyProfiles.remove(name)
                toPersist[name] = next
                appliedLogs.add(AppliedLog(name, oldBadge, newBadge, suggestion.reason))
            }

            if (anySlowdownApplied) {
                val reprobed = MetricOptimizer.resetCensoredZeroLowerBoundsForReprobe(currentMap)
                for (r in reprobed) {
                    currentMap[r.metricName] = r
                    dirtyProfiles.remove(r.metricName)
                    toPersist[r.metricName] = r
                }
                reprobedCount = reprobed.size
            }

            if (toPersist.isNotEmpty()) {
                _scheduleSnapshotFlow.value = currentMap
            }
        }

        if (toPersist.isNotEmpty()) {
            dao.upsertAll(toPersist.values.toList())
            for (item in appliedLogs) {
                AppLogger.i(
                    LogCategory.OPTIMIZER,
                    "Applied safe bound ${item.metricName}: ${item.oldBadge} -> ${item.newBadge} (${item.reason})"
                )
            }
            if (reprobedCount > 0) {
                AppLogger.i(
                    LogCategory.OPTIMIZER,
                    "Reset provenLowerBoundMs=null on $reprobedCount remaining Max-Speed (0ms) metrics to re-probe with faster bus loop"
                )
            }
        }
        return appliedLogs.size
    }

    suspend fun resetBoundsForMetric(metricName: String) {
        mutex.withLock {
            val currentMap = LinkedHashMap(_scheduleSnapshotFlow.value)
            val existing = currentMap[metricName]
            if (existing != null) {
                currentMap[metricName] = existing.copy(
                    provenLowerBoundMs = null,
                    provenUpperBoundMs = null,
                    interiorStatesCount = 0L,
                    totalChangesEver = 0L,
                    zeroChangeRidesCount = 0,
                    cumulativeUnchangedMs = 0L,
                    maxUnbrokenHoldMs = 0L
                )
                dirtyProfiles.remove(metricName)
                _scheduleSnapshotFlow.value = currentMap
            }
        }
        dao.resetBoundsForMetric(metricName)
        AppLogger.i(LogCategory.OPTIMIZER, "Reset Proven Bounds for metric '$metricName'")
    }

    suspend fun resetAllBounds() {
        mutex.withLock {
            val currentMap = LinkedHashMap(_scheduleSnapshotFlow.value)
            for ((k, v) in currentMap) {
                currentMap[k] = v.copy(
                    provenLowerBoundMs = null,
                    provenUpperBoundMs = null,
                    interiorStatesCount = 0L,
                    totalChangesEver = 0L,
                    zeroChangeRidesCount = 0,
                    cumulativeUnchangedMs = 0L,
                    maxUnbrokenHoldMs = 0L
                )
            }
            dirtyProfiles.clear()
            _scheduleSnapshotFlow.value = currentMap
        }
        dao.resetAllBounds()
        AppLogger.i(LogCategory.OPTIMIZER, "Reset Proven Bounds for ALL metrics")
    }

    /**
     * Completely clears all discovered Data tab items, custom intervals, locks, and Proven Bounds
     * so metrics re-discover from scratch at default polling speeds (0ms Max Speed; 15s locked for fault monitors).
     */
    suspend fun resetAllDataItemsToDefaults(): Int {
        val clearedCount = mutex.withLock {
            val count = _scheduleSnapshotFlow.value.size
            dirtyProfiles.clear()
            dao.deleteAll()
            _scheduleSnapshotFlow.value = emptyMap()
            _liveValuesFlow.value = emptyMap()
            _resetEpochFlow.value = _resetEpochFlow.value + 1L
            count
        }
        AppLogger.i(
            LogCategory.OPTIMIZER,
            "Reset all Data tab items to defaults (cleared $clearedCount metric profiles)"
        )
        return clearedCount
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
