package com.gcoffland.obdpublisher.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

@Dao
interface MetricProfileDao {

    @Query("SELECT * FROM metric_profiles ORDER BY pid_hex ASC, metric_name ASC")
    fun observeAll(): Flow<List<MetricProfileEntity>>

    @Query("SELECT * FROM metric_profiles ORDER BY pid_hex ASC, metric_name ASC")
    suspend fun getAll(): List<MetricProfileEntity>

    @Query("SELECT * FROM metric_profiles WHERE metric_name = :metricName LIMIT 1")
    suspend fun getByName(metricName: String): MetricProfileEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(profile: MetricProfileEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(profiles: List<MetricProfileEntity>)

    @Query(
        """
        UPDATE metric_profiles SET
            min_change_interval_ms = NULL,
            total_changes_ever = 0,
            observed_at_current_interval_ms = 0,
            trips_at_current_interval = 0,
            last_change_timestamp_ms = NULL
        WHERE metric_name = :metricName
        """
    )
    suspend fun resetStatsForMetric(metricName: String)

    @Query(
        """
        UPDATE metric_profiles SET
            min_change_interval_ms = NULL,
            total_changes_ever = 0,
            observed_at_current_interval_ms = 0,
            trips_at_current_interval = 0,
            last_change_timestamp_ms = NULL
        """
    )
    suspend fun resetAllStats()
}
