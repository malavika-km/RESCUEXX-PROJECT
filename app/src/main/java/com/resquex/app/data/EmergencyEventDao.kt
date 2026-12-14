package com.resquex.app.data

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

@Dao
interface EmergencyEventDao {

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertEvent(event: EmergencyEventEntity)

    @Query("SELECT * FROM emergency_events ORDER BY timestampMs DESC LIMIT :limit")
    fun observeRecentEvents(limit: Int = 50): Flow<List<EmergencyEventEntity>>

    @Query("SELECT * FROM emergency_events ORDER BY timestampMs DESC")
    suspend fun getAllEvents(): List<EmergencyEventEntity>

    @Query("SELECT * FROM emergency_events WHERE syncStatus IN ('PENDING_SYNC', 'SYNC_FAILED') ORDER BY timestampMs ASC")
    suspend fun getPendingSyncEvents(): List<EmergencyEventEntity>

    @Query("SELECT * FROM emergency_events WHERE eventId = :eventId LIMIT 1")
    suspend fun getEventById(eventId: String): EmergencyEventEntity?

    @Query("DELETE FROM emergency_events WHERE eventId NOT IN (SELECT eventId FROM emergency_events ORDER BY timestampMs DESC LIMIT :maxKeep)")
    suspend fun pruneOldEvents(maxKeep: Int = 200)

    @Query("DELETE FROM emergency_events")
    suspend fun clearAllEvents()
}
