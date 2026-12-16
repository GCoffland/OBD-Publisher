package games.nullpointer.obdtelemetry.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import kotlinx.coroutines.flow.Flow

@Dao
interface PendingReadingDao {

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertAll(readings: List<PendingReading>)

    @Query("SELECT COUNT(*) FROM pending_readings")
    fun observePendingCount(): Flow<Long>

    @Query("SELECT COUNT(*) FROM pending_readings")
    suspend fun getPendingCount(): Long

    @Query("SELECT * FROM pending_readings ORDER BY id ASC LIMIT :limit")
    suspend fun peekOldestBatch(limit: Int = 200): List<PendingReading>

    @Query("DELETE FROM pending_readings WHERE id IN (:ids)")
    suspend fun deleteByIds(ids: List<Long>): Int

    @Query("SELECT id FROM pending_readings ORDER BY id DESC LIMIT 1 OFFSET :maxRows")
    suspend fun findOverflowCutoffId(maxRows: Int): Long?

    @Query("DELETE FROM pending_readings WHERE id <= :cutoffId")
    suspend fun deleteUpToId(cutoffId: Long): Int

    @Transaction
    suspend fun enforceMaxRowsFifo(maxRows: Int): Int {
        if (maxRows <= 0) return 0
        val cutoffId = findOverflowCutoffId(maxRows) ?: return 0
        return deleteUpToId(cutoffId)
    }
}
