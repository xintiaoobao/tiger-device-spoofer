package com.tiger.mask.data.db

import androidx.room.Dao
import androidx.room.Delete
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update

/**
 * Data Access Object for WASM plugin management.
 */
@Dao
interface PluginDao {

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(plugin: PluginEntity)

    @Update
    suspend fun update(plugin: PluginEntity)

    @Delete
    suspend fun delete(plugin: PluginEntity)

    @Query("DELETE FROM plugins WHERE id = :pluginId")
    suspend fun deleteById(pluginId: String)

    @Query("SELECT * FROM plugins WHERE id = :pluginId")
    suspend fun getById(pluginId: String): PluginEntity?

    @Query("SELECT * FROM plugins WHERE enabled = 1")
    suspend fun getEnabled(): List<PluginEntity>

    @Query("SELECT * FROM plugins ORDER BY installed_at DESC")
    suspend fun listAll(): List<PluginEntity>
}
