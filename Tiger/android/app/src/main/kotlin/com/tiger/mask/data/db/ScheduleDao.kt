package com.tiger.mask.data.db

import androidx.room.Dao
import androidx.room.Delete
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update

/**
 * Data Access Object for schedule rule operations.
 */
@Dao
interface ScheduleDao {

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(rule: ScheduleRuleEntity)

    @Update
    suspend fun update(rule: ScheduleRuleEntity)

    @Delete
    suspend fun delete(rule: ScheduleRuleEntity)

    @Query("DELETE FROM schedule_rules WHERE id = :ruleId")
    suspend fun deleteById(ruleId: String)

    @Query("SELECT * FROM schedule_rules WHERE id = :ruleId")
    suspend fun getById(ruleId: String): ScheduleRuleEntity?

    @Query("SELECT * FROM schedule_rules WHERE enabled = 1")
    suspend fun getEnabled(): List<ScheduleRuleEntity>

    @Query("SELECT * FROM schedule_rules ORDER BY name ASC")
    suspend fun listAll(): List<ScheduleRuleEntity>

    @Query("UPDATE schedule_rules SET last_fired_at = :timestamp, last_result = :result WHERE id = :ruleId")
    suspend fun updateLastFired(ruleId: String, timestamp: Long, result: String)
}
