package com.gcoffland.obdpublisher.db

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

@Database(
    entities = [PendingReading::class, MetricProfileEntity::class],
    version = 2,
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
                    .addMigrations(MIGRATION_1_2)
                    .build()
                    .also { instance = it }
            }
        }
    }
}
