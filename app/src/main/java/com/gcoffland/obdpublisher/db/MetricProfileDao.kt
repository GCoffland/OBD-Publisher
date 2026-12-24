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
            proven_lower_bound_ms = NULL,
            proven_upper_bound_ms = NULL,
            interior_states_count = 0,
            total_changes_ever = 0,
            zero_change_rides_count = 0,
            cumulative_unchanged_ms = 0,
            max_unbroken_hold_ms = 0
        WHERE metric_name = :metricName
        """
    )
    suspend fun resetBoundsForMetric(metricName: String)

    @Query(
        """
        UPDATE metric_profiles SET
            proven_lower_bound_ms = NULL,
            proven_upper_bound_ms = NULL,
            interior_states_count = 0,
            total_changes_ever = 0,
            zero_change_rides_count = 0,
            cumulative_unchanged_ms = 0,
            max_unbroken_hold_ms = 0
        """
    )
    suspend fun resetAllBounds()

    @Query("DELETE FROM metric_profiles")
    suspend fun deleteAll()
}
