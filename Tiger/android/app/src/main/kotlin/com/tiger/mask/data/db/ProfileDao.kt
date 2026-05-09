package com.tiger.mask.data.db

import androidx.room.Dao
import androidx.room.Delete
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import kotlinx.coroutines.flow.Flow

/**
 * Data Access Object for profile CRUD operations.
 */
@Dao
interface ProfileDao {

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(profile: ProfileEntity)

    @Update
    suspend fun update(profile: ProfileEntity)

    @Delete
    suspend fun delete(profile: ProfileEntity)

    @Query("DELETE FROM profiles WHERE id = :profileId")
    suspend fun deleteById(profileId: String)

    @Query("SELECT * FROM profiles WHERE id = :profileId")
    suspend fun getById(profileId: String): ProfileEntity?

    @Query("SELECT * FROM profiles WHERE is_active = 1 LIMIT 1")
    suspend fun getActive(): ProfileEntity?

    @Query("SELECT * FROM profiles ORDER BY updated_at DESC")
    suspend fun listAll(): List<ProfileEntity>

    @Query("SELECT * FROM profiles ORDER BY updated_at DESC")
    fun observeAll(): Flow<List<ProfileEntity>>

    @Query("SELECT COUNT(*) FROM profiles")
    suspend fun count(): Int

    @Query("UPDATE profiles SET is_active = 0 WHERE is_active = 1")
    suspend fun deactivateAll()

    @Query("UPDATE profiles SET is_active = 1, updated_at = :timestamp WHERE id = :profileId")
    suspend fun activate(profileId: String, timestamp: Long = System.currentTimeMillis())

    @Query("SELECT * FROM profiles WHERE name = :name LIMIT 1")
    suspend fun getByName(name: String): ProfileEntity?
}
