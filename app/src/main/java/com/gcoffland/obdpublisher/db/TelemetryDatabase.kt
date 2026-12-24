package com.gcoffland.obdpublisher.db

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

@Database(
    entities = [PendingReading::class, MetricProfileEntity::class],
    version = 3,
    exportSchema = false
)
abstract class TelemetryDatabase : RoomDatabase() {

    abstract fun pendingReadingDao(): PendingReadingDao
    abstract fun metricProfileDao(): MetricProfileDao

    companion object {
        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `metric_profiles` (
                        `metric_name` TEXT NOT NULL,
                        `pid_hex` INTEGER NOT NULL,
                        `schedule_mode` TEXT NOT NULL,
                        `poll_interval_ms` INTEGER NOT NULL,
                        `is_locked` INTEGER NOT NULL,
                        `min_change_interval_ms` INTEGER,
                        `total_changes_ever` INTEGER NOT NULL,
                        `observed_at_current_interval_ms` INTEGER NOT NULL,
                        `trips_at_current_interval` INTEGER NOT NULL,
                        `last_change_timestamp_ms` INTEGER,
                        `last_value_num` REAL,
                        `last_value_str` TEXT,
                        `last_seen_ms` INTEGER NOT NULL,
                        PRIMARY KEY(`metric_name`)
                    )
                    """.trimIndent()
                )
            }
        }

        val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `metric_profiles_v3` (
                        `metric_name` TEXT NOT NULL,
                        `pid_hex` INTEGER NOT NULL,
                        `schedule_mode` TEXT NOT NULL,
                        `poll_interval_ms` INTEGER NOT NULL,
                        `is_locked` INTEGER NOT NULL,
                        `proven_lower_bound_ms` INTEGER,
                        `proven_upper_bound_ms` INTEGER,
                        `interior_states_count` INTEGER NOT NULL,
                        `total_changes_ever` INTEGER NOT NULL,
                        `zero_change_rides_count` INTEGER NOT NULL,
                        `cumulative_unchanged_ms` INTEGER NOT NULL,
                        `max_unbroken_hold_ms` INTEGER NOT NULL,
                        `last_value_num` REAL,
                        `last_value_str` TEXT,
                        `last_seen_ms` INTEGER NOT NULL,
                        PRIMARY KEY(`metric_name`)
                    )
                    """.trimIndent()
                )
                db.execSQL(
                    """
                    INSERT INTO `metric_profiles_v3` (
                        `metric_name`,
                        `pid_hex`,
                        `schedule_mode`,
                        `poll_interval_ms`,
                        `is_locked`,
                        `proven_lower_bound_ms`,
                        `proven_upper_bound_ms`,
                        `interior_states_count`,
                        `total_changes_ever`,
                        `zero_change_rides_count`,
                        `cumulative_unchanged_ms`,
                        `max_unbroken_hold_ms`,
                        `last_value_num`,
                        `last_value_str`,
                        `last_seen_ms`
                    )
                    SELECT
                        `metric_name`,
                        `pid_hex`,
                        `schedule_mode`,
                        `poll_interval_ms`,
                        `is_locked`,
                        NULL,
                        NULL,
                        0,
                        `total_changes_ever`,
                        0,
                        0,
                        0,
                        `last_value_num`,
                        `last_value_str`,
                        `last_seen_ms`
                    FROM `metric_profiles`
                    """.trimIndent()
                )
                db.execSQL("DROP TABLE `metric_profiles`")
                db.execSQL("ALTER TABLE `metric_profiles_v3` RENAME TO `metric_profiles`")
            }
        }

        @Volatile
        private var instance: TelemetryDatabase? = null

        fun getInstance(context: Context): TelemetryDatabase {
            return instance ?: synchronized(this) {
                instance ?: Room.databaseBuilder(
                    context.applicationContext,
                    TelemetryDatabase::class.java,
                    "obd_telemetry_queue.db"
                )
                    .setJournalMode(JournalMode.WRITE_AHEAD_LOGGING)
                    .addMigrations(MIGRATION_1_2, MIGRATION_2_3)
                    .build()
                    .also { instance = it }
            }
        }
    }
}
