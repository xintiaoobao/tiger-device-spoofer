package com.tiger.mask.data.db

import androidx.room.Dao
import androidx.room.Delete
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update

/**
 * Data Access Object for network replay template management.
 *
 * Requirements: 29.1, 29.2, 29.3, 29.4, 29.5
 */
@Dao
interface ReplayDao {

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(template: ReplayTemplateEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertAll(templates: List<ReplayTemplateEntity>)

    @Update
    suspend fun update(template: ReplayTemplateEntity)

    @Delete
    suspend fun delete(template: ReplayTemplateEntity)

    @Query("DELETE FROM replay_templates WHERE id = :templateId")
    suspend fun deleteById(templateId: String)

    @Query("DELETE FROM replay_templates WHERE target_pkg = :packageName")
    suspend fun deleteByPkg(packageName: String)

    @Query("SELECT * FROM replay_templates WHERE id = :templateId")
    suspend fun getById(templateId: String): ReplayTemplateEntity?

    @Query("SELECT * FROM replay_templates WHERE target_pkg = :packageName ORDER BY recorded_at DESC")
    suspend fun getByPkg(packageName: String): List<ReplayTemplateEntity>

    @Query("SELECT * FROM replay_templates WHERE enabled = 1")
    suspend fun getEnabled(): List<ReplayTemplateEntity>

    @Query("SELECT * FROM replay_templates WHERE enabled = 1 AND target_pkg = :packageName")
    suspend fun getEnabledByPkg(packageName: String): List<ReplayTemplateEntity>

    /**
     * Find matching replay templates for a given URL and method.
     * Used by the Xposed replay interceptor to match incoming requests.
     */
    @Query("""
        SELECT * FROM replay_templates 
        WHERE enabled = 1 
        AND method = :method 
        AND url_pattern = :url
        LIMIT 1
    """)
    suspend fun findMatchingTemplate(url: String, method: String): ReplayTemplateEntity?

    /**
     * Find matching replay templates using LIKE pattern matching.
     * Supports wildcard URL patterns.
     */
    @Query("""
        SELECT * FROM replay_templates 
        WHERE enabled = 1 
        AND method = :method 
        AND :url LIKE url_pattern
        LIMIT 1
    """)
    suspend fun findMatchingTemplateByPattern(url: String, method: String): ReplayTemplateEntity?

    @Query("SELECT * FROM replay_templates ORDER BY recorded_at DESC")
    suspend fun listAll(): List<ReplayTemplateEntity>

    @Query("SELECT COUNT(*) FROM replay_templates")
    suspend fun count(): Int

    @Query("SELECT COUNT(*) FROM replay_templates WHERE enabled = 1")
    suspend fun countEnabled(): Int

    @Query("UPDATE replay_templates SET enabled = :enabled WHERE id = :templateId")
    suspend fun setEnabled(templateId: String, enabled: Boolean)

    @Query("UPDATE replay_templates SET enabled = 0")
    suspend fun disableAll()

    @Query("UPDATE replay_templates SET enabled = 1 WHERE target_pkg = :packageName")
    suspend fun enableAllForPkg(packageName: String)
}
