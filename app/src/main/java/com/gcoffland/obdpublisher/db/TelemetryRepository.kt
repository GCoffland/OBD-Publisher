package com.gcoffland.obdpublisher.db

import android.content.Context
import com.gcoffland.obdpublisher.log.AppLogger
import com.gcoffland.obdpublisher.log.LogCategory
import com.gcoffland.obdpublisher.obd.DecodedReading
import com.gcoffland.obdpublisher.obd.DecodedValue
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.atomic.AtomicLong

class TelemetryRepository private constructor(context: Context) {

    private val dao: PendingReadingDao = TelemetryDatabase.getInstance(context).pendingReadingDao()

    val pendingCountFlow: Flow<Long> = dao.observePendingCount()

    private val _newDataSignal = MutableSharedFlow<Unit>(
        replay = 1,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )
    val newDataSignal: SharedFlow<Unit> = _newDataSignal.asSharedFlow()

    private val ackedRowsAtomic = AtomicLong(0L)
    private val ackedBatchesAtomic = AtomicLong(0L)

    private val _totalRowsAckedFlow = MutableStateFlow(0L)
    val totalRowsAckedFlow: StateFlow<Long> = _totalRowsAckedFlow.asStateFlow()

    private val _totalBatchesAckedFlow = MutableStateFlow(0L)
    val totalBatchesAckedFlow: StateFlow<Long> = _totalBatchesAckedFlow.asStateFlow()

    private var insertsSinceCapCheck = 0

    suspend fun enqueueReadings(readings: List<DecodedReading>, maxCacheRows: Int) {
        if (readings.isEmpty()) return
        val entities = readings.mapNotNull { r ->
            if (r.metric.isBlank()) return@mapNotNull null
            when (val v = r.value) {
                is DecodedValue.Numeric -> {
                    if (!v.value.isFinite()) null
                    else PendingReading(
                        tsMs = r.timestampMs,
                        metric = r.metric,
                        valNum = v.value,
                        valStr = null
                    )
                }
                is DecodedValue.Text -> {
                    val trimmed = v.value.trim()
                    if (trimmed.isEmpty() || trimmed.equals("N/A", ignoreCase = true)) null
                    else PendingReading(
                        tsMs = r.timestampMs,
                        metric = r.metric,
                        valNum = null,
                        valStr = trimmed
                    )
                }
            }
        }
        if (entities.isEmpty()) return
        dao.insertAll(entities)
        insertsSinceCapCheck += entities.size
        if (insertsSinceCapCheck >= 500) {
            insertsSinceCapCheck = 0
            val evicted = dao.enforceMaxRowsFifo(maxCacheRows)
            if (evicted > 0) {
                AppLogger.w(
                    LogCategory.SQLITE,
                    "Max cache cap ($maxCacheRows rows) exceeded; FIFO-evicted $evicted oldest rows"
                )
            }
        }
        _newDataSignal.tryEmit(Unit)
    }

    suspend fun getPendingCount(): Long = dao.getPendingCount()

    suspend fun peekBatch(limit: Int = MAX_BATCH_SIZE): List<PendingReading> =
        dao.peekOldestBatch(limit)

    suspend fun markBatchAcked(ids: List<Long>) {
        if (ids.isEmpty()) return
        val deleted = dao.deleteByIds(ids)
        val totalRows = ackedRowsAtomic.addAndGet(deleted.toLong())
        val totalBatches = ackedBatchesAtomic.incrementAndGet()
        _totalRowsAckedFlow.value = totalRows
        _totalBatchesAckedFlow.value = totalBatches
    }

    companion object {
        const val MAX_BATCH_SIZE = 200

        @Volatile
        private var instance: TelemetryRepository? = null

        fun getInstance(context: Context): TelemetryRepository {
            return instance ?: synchronized(this) {
                instance ?: TelemetryRepository(context.applicationContext).also { instance = it }
            }
        }
    }
}
