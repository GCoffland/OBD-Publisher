package games.nullpointer.obdtelemetry.db

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(
    tableName = "pending_readings",
    indices = [Index(value = ["ts_ms"])]
)
data class PendingReading(
    @PrimaryKey(autoGenerate = true)
    @ColumnInfo(name = "id")
    val id: Long = 0L,

    @ColumnInfo(name = "ts_ms")
    val tsMs: Long,

    @ColumnInfo(name = "metric")
    val metric: String,

    @ColumnInfo(name = "val_num")
    val valNum: Double?,

    @ColumnInfo(name = "val_str")
    val valStr: String?
)
