package com.resquex.app.data

import kotlinx.coroutines.flow.Flow

class EmergencyEventRepository(
    private val dao: EmergencyEventDao
) {
    fun observeRecentEvents(limit: Int = 50): Flow<List<EmergencyEventEntity>> {
        return dao.observeRecentEvents(limit)
    }

    suspend fun upsertEvent(event: EmergencyEventEntity) {
        dao.upsertEvent(event)
        // Enforce bounded local storage retention
        dao.pruneOldEvents(200)
    }

    suspend fun getPendingSyncEvents(): List<EmergencyEventEntity> {
        return dao.getPendingSyncEvents()
    }

    suspend fun getEventById(eventId: String): EmergencyEventEntity? {
        return dao.getEventById(eventId)
    }

    suspend fun clearAllEvents() {
        dao.clearAllEvents()
    }
}
