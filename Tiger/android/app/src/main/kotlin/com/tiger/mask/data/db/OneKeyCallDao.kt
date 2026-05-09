package com.tiger.mask.data.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query

/**
 * Data Access Object for OneKey API call logging.
 * Supports insert and recent retrieval.
 */
@Dao
interface OneKeyCallDao {

    @Insert
    suspend fun insert(call: OneKeyCallEntity)

    @Query("SELECT * FROM onekey_calls ORDER BY timestamp DESC LIMIT :limit")
    suspend fun getRecent(limit: Int): List<OneKeyCallEntity>

    @Query("SELECT COUNT(*) FROM onekey_calls")
    suspend fun count(): Int

    @Query("DELETE FROM onekey_calls WHERE id NOT IN (SELECT id FROM onekey_calls ORDER BY timestamp DESC LIMIT 1000)")
    suspend fun trimToLimit()
}
