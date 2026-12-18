package com.gcoffland.obdpublisher.db

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.PrimaryKey

@Entity(tableName = "metric_profiles")
data class MetricProfileEntity(
    @PrimaryKey
    @ColumnInfo(name = "metric_name")
    val metricName: String,

    @ColumnInfo(name = "pid_hex")
    val pidHex: Int,

    @ColumnInfo(name = "schedule_mode")
    val scheduleMode: String = MODE_INTERVAL,

    @ColumnInfo(name = "poll_interval_ms")
    val pollIntervalMs: Long = 0L,

    @ColumnInfo(name = "is_locked")
    val isLocked: Boolean = false,

    @ColumnInfo(name = "min_change_interval_ms")
    val minChangeIntervalMs: Long? = null,

    @ColumnInfo(name = "total_changes_ever")
    val totalChangesEver: Long = 0L,

    @ColumnInfo(name = "observed_at_current_interval_ms")
    val observedAtCurrentIntervalMs: Long = 0L,

    @ColumnInfo(name = "trips_at_current_interval")
    val tripsAtCurrentInterval: Int = 0,

    @ColumnInfo(name = "last_change_timestamp_ms")
    val lastChangeTimestampMs: Long? = null,

    @ColumnInfo(name = "last_value_num")
    val lastValueNum: Double? = null,

    @ColumnInfo(name = "last_value_str")
    val lastValueStr: String? = null,

    @ColumnInfo(name = "last_seen_ms")
    val lastSeenMs: Long = 0L
) {
    companion object {
        const val MODE_INTERVAL = "INTERVAL"
        const val MODE_STATIC = "STATIC"
        const val MODE_DISABLED = "DISABLED"
    }
}
