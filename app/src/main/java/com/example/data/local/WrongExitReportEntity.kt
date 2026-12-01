package com.example.data.local

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

/**
 * A8: User-submitted "Wrong exit" report stored locally in Room.
 * Suppresses exit signpost/number display at this junction (within 40 m & 30° bearing)
 * until the installed map version changes.
 */
@Entity(tableName = "wrong_exit_reports")
data class WrongExitReportEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val timestampMs: Long = System.currentTimeMillis(),
    val lat: Double,
    val lon: Double,
    val bearingDegrees: Float,
    val mapVersion: String,
    val maneuverType: String,
    val street: String,
    val exitInfo: String,
    val exitInfoSource: String,
    val osmJunctionNodeId: Long,
    val signpostText: String
)

@Dao
interface WrongExitReportDao {
    @Query("SELECT * FROM wrong_exit_reports ORDER BY timestampMs DESC")
    fun observeAll(): Flow<List<WrongExitReportEntity>>

    @Query("SELECT * FROM wrong_exit_reports ORDER BY timestampMs DESC")
    suspend fun getAllOnce(): List<WrongExitReportEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(report: WrongExitReportEntity): Long

    @Query("DELETE FROM wrong_exit_reports")
    suspend fun clearAll()
}
