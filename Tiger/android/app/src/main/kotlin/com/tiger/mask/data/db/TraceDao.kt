package com.tiger.mask.data.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query

/**
 * Data Access Object for hook trace entries.
 * Supports insert, session-based retrieval, and time-based cleanup.
 */
@Dao
interface TraceDao {

    @Insert
    suspend fun insert(trace: HookTraceEntity)

    @Insert
    suspend fun insertAll(traces: List<HookTraceEntity>)

    @Query("SELECT * FROM hook_traces_export WHERE session_id = :sessionId ORDER BY timestamp ASC")
    suspend fun getBySession(sessionId: String): List<HookTraceEntity>

    @Query("DELETE FROM hook_traces_export WHERE timestamp < :cutoffTimestamp")
    suspend fun deleteOlderThan(cutoffTimestamp: Long)

    @Query("SELECT COUNT(*) FROM hook_traces_export")
    suspend fun count(): Int

    @Query("SELECT * FROM hook_traces_export ORDER BY timestamp DESC LIMIT :limit")
    suspend fun getRecent(limit: Int): List<HookTraceEntity>
}
