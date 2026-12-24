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

    @ColumnInfo(name = "proven_lower_bound_ms")
    val provenLowerBoundMs: Long? = null,

    @ColumnInfo(name = "proven_upper_bound_ms")
    val provenUpperBoundMs: Long? = null,

    @ColumnInfo(name = "interior_states_count")
    val interiorStatesCount: Long = 0L,

    @ColumnInfo(name = "total_changes_ever")
    val totalChangesEver: Long = 0L,

    @ColumnInfo(name = "zero_change_rides_count")
    val zeroChangeRidesCount: Int = 0,

    @ColumnInfo(name = "cumulative_unchanged_ms")
    val cumulativeUnchangedMs: Long = 0L,

    @ColumnInfo(name = "max_unbroken_hold_ms")
    val maxUnbrokenHoldMs: Long = 0L,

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

        const val DEFAULT_FAULT_MONITOR_INTERVAL_MS = 15_000L

        val DEFAULT_LOCKED_FAULT_MONITORS: Set<String> = setOf(
            "number_fault_codes",
            "status_mil"
        )

        fun createInitialProfile(
            metricName: String,
            pidHex: Int,
            defaultNewIntervalMs: Long = 0L,
            lastValueNum: Double? = null,
            lastValueStr: String? = null,
            nowMs: Long = 0L
        ): MetricProfileEntity {
            val isDefaultLockedMonitor = metricName in DEFAULT_LOCKED_FAULT_MONITORS
            return MetricProfileEntity(
                metricName = metricName,
                pidHex = pidHex,
                scheduleMode = MODE_INTERVAL,
                pollIntervalMs = if (isDefaultLockedMonitor) {
                    DEFAULT_FAULT_MONITOR_INTERVAL_MS
                } else {
                    defaultNewIntervalMs.coerceAtLeast(0L)
                },
                isLocked = isDefaultLockedMonitor,
                provenLowerBoundMs = null,
                provenUpperBoundMs = null,
                interiorStatesCount = 0L,
                totalChangesEver = 0L,
                zeroChangeRidesCount = 0,
                cumulativeUnchangedMs = 0L,
                maxUnbrokenHoldMs = 0L,
                lastValueNum = lastValueNum,
                lastValueStr = lastValueStr,
                lastSeenMs = nowMs
            )
        }
    }
}
