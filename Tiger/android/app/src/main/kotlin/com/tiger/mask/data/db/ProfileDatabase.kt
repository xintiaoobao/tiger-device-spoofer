package com.tiger.mask.data.db

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase

/**
 * Room database for Tiger Device Spoofer.
 *
 * Contains all local persistence tables:
 * - profiles: Encrypted device spoofing profiles
 * - schedule_rules: Automation/scheduling rules
 * - plugins: Installed WASM plugins
 * - hook_traces_export: Hook call trace entries for debugging
 * - replay_templates: Network traffic replay templates
 * - boot_events: Boot and system event logs
 * - onekey_calls: OneKey external API call logs
 */
@Database(
    entities = [
        ProfileEntity::class,
        ScheduleRuleEntity::class,
        PluginEntity::class,
        HookTraceEntity::class,
        ReplayTemplateEntity::class,
        BootEventEntity::class,
        OneKeyCallEntity::class
    ],
    version = 1,
    exportSchema = true
)
abstract class ProfileDatabase : RoomDatabase() {

    abstract fun profileDao(): ProfileDao
    abstract fun scheduleDao(): ScheduleDao
    abstract fun pluginDao(): PluginDao
    abstract fun traceDao(): TraceDao
    abstract fun replayDao(): ReplayDao
    abstract fun bootEventDao(): BootEventDao
    abstract fun oneKeyCallDao(): OneKeyCallDao

    companion object {
        private const val DATABASE_NAME = "tiger_profiles.db"

        @Volatile
        private var INSTANCE: ProfileDatabase? = null

        fun getInstance(context: Context): ProfileDatabase {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: buildDatabase(context).also { INSTANCE = it }
            }
        }

        private fun buildDatabase(context: Context): ProfileDatabase {
            return Room.databaseBuilder(
                context.applicationContext,
                ProfileDatabase::class.java,
                DATABASE_NAME
            )
                .fallbackToDestructiveMigration()
                .build()
        }
    }
}
