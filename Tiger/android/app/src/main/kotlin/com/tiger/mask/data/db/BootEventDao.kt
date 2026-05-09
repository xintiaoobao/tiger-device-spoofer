package com.tiger.mask.data.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query

/**
 * Data Access Object for boot event logging.
 * Supports insert and recent retrieval for ring-buffer style usage.
 */
@Dao
interface BootEventDao {

    @Insert
    suspend fun insert(event: BootEventEntity)

    @Query("SELECT * FROM boot_events ORDER BY timestamp DESC LIMIT :limit")
    suspend fun getRecent(limit: Int): List<BootEventEntity>

    @Query("SELECT COUNT(*) FROM boot_events")
    suspend fun count(): Int

    @Query("DELETE FROM boot_events WHERE id NOT IN (SELECT id FROM boot_events ORDER BY timestamp DESC LIMIT 1000)")
    suspend fun trimToLimit()
}
