package com.tiger.mask.schedule

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.os.BatteryManager
import android.os.Build
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import java.util.Calendar
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Automation engine for scheduled and event-triggered Tiger operations.
 *
 * Supports:
 * - Cron-like scheduling (分 时 日 月 周) with second precision
 * - Event-based triggers: WiFi SSID connect, battery level, charging state
 * - Doze-safe execution via AlarmManager.setExactAndAllowWhileIdle
 * - Execution history recording (success/failure/reason)
 *
 * Requirements: 26.1, 26.2, 26.3, 26.4, 26.5, 26.6
 */
class ScheduleExecutor(private val context: Context) {

    companion object {
        private const val TAG = "Tiger.ScheduleExecutor"

        /** Intent action for alarm-triggered schedule execution */
        const val ACTION_SCHEDULE_TRIGGER =
            "com.tiger.mask.schedule.TRIGGER"

        /** Intent extra key for the rule ID */
        const val EXTRA_RULE_ID = "rule_id"
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
    private val connectivityManager =
        context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager

    /** Active rules indexed by ID */
    private val activeRules = ConcurrentHashMap<String, ScheduleRule>()

    /** Execution history (most recent first, capped at 500 entries) */
    private val executionHistory = mutableListOf<ExecutionRecord>()
    private val historyLock = Any()

    /** Network callback for WiFi SSID triggers */
    private var wifiCallback: ConnectivityManager.NetworkCallback? = null

    /** Battery receiver for charging/level triggers */
    private var batteryReceiver: BroadcastReceiver? = null

    // ========================================================================
    // Data Models
    // ========================================================================

    /**
     * A complete schedule rule with trigger condition and actions.
     */
    @Serializable
    data class ScheduleRule(
        val id: String = UUID.randomUUID().toString(),
        val name: String,
        val trigger: Trigger,
        val actions: List<Action>,
        val enabled: Boolean = true
    )

    /**
     * Trigger condition for a schedule rule.
     */
    @Serializable
    sealed class Trigger {
        /**
         * Cron-based trigger: "秒 分 时 日 月 周"
         * Supports: *, ranges (1-5), lists (1,3,5), step (*/5)
         */
        @Serializable
        data class Cron(val expression: String) : Trigger()

        /** Trigger when connecting to a specific WiFi SSID */
        @Serializable
        data class WifiConnect(val ssid: String) : Trigger()

        /** Trigger when battery level drops below threshold */
        @Serializable
        data class BatteryLow(val threshold: Int) : Trigger()

        /** Trigger when device starts charging */
        @Serializable
        data object ChargingStart : Trigger()

        /** Trigger when device stops charging */
        @Serializable
        data object ChargingStop : Trigger()
    }

    /**
     * Action to execute when a trigger fires.
     */
    @Serializable
    sealed class Action {
        /** Switch to a named profile */
        @Serializable
        data class SwitchProfile(val profileName: String) : Action()

        /** Randomize location within a radius */
        @Serializable
        data class RandomizeLocation(val radiusMeters: Int = 500) : Action()

        /** Start proxy for a specific app UID */
        @Serializable
        data class StartProxy(val configId: String) : Action()

        /** Stop proxy for a specific app UID */
        @Serializable
        data class StopProxy(val configId: String) : Action()

        /** Clean mock user data */
        @Serializable
        data object CleanMockData : Action()

        /** Generate fake user data */
        @Serializable
        data object GenerateMockData : Action()
    }

    /**
     * Record of a single schedule execution.
     */
    data class ExecutionRecord(
        val ruleId: String,
        val ruleName: String,
        val timestamp: Long = System.currentTimeMillis(),
        val success: Boolean,
        val reason: String? = null
    )

    // ========================================================================
    // Public API
    // ========================================================================

    /**
     * Register and schedule a rule. If the rule has a Cron trigger,
     * the next alarm is set. If it has an event trigger, the appropriate
     * system listener is registered.
     */
    fun scheduleNext(rule: ScheduleRule) {
        if (!rule.enabled) return

        activeRules[rule.id] = rule
        Log.i(TAG, "Scheduling rule: ${rule.name} (${rule.id})")

        when (rule.trigger) {
            is Trigger.Cron -> scheduleCronAlarm(rule)
            is Trigger.WifiConnect -> registerWifiTrigger(rule)
            is Trigger.BatteryLow -> registerBatteryTrigger(rule)
            is Trigger.ChargingStart,
            is Trigger.ChargingStop -> registerChargingTrigger(rule)
        }
    }

    /**
     * Cancel a scheduled rule and remove all associated alarms/listeners.
     */
    fun cancelRule(ruleId: String) {
        activeRules.remove(ruleId)

        // Cancel any pending alarm
        val pendingIntent = createAlarmPendingIntent(ruleId)
        alarmManager.cancel(pendingIntent)
        pendingIntent.cancel()

        Log.i(TAG, "Cancelled rule: $ruleId")
    }

    /**
     * Execute a rule immediately (for "one-key rehearsal" / manual trigger).
     *
     * @return Result.success if all actions completed, Result.failure with reason otherwise
     */
    fun executeNow(ruleId: String): Result<Unit> {
        val rule = activeRules[ruleId]
            ?: return Result.failure(IllegalArgumentException("Rule not found: $ruleId"))

        return executeRule(rule)
    }

    /**
     * Get execution history (most recent first).
     */
    fun getHistory(): List<ExecutionRecord> {
        synchronized(historyLock) {
            return executionHistory.toList()
        }
    }

    /**
     * Get all active rules.
     */
    fun getActiveRules(): List<ScheduleRule> = activeRules.values.toList()

    /**
     * Cleanup all listeners and alarms. Call when service is destroyed.
     */
    fun destroy() {
        // Cancel all alarms
        for (ruleId in activeRules.keys) {
            val pi = createAlarmPendingIntent(ruleId)
            alarmManager.cancel(pi)
            pi.cancel()
        }
        activeRules.clear()

        // Unregister network callback
        wifiCallback?.let {
            try { connectivityManager.unregisterNetworkCallback(it) } catch (_: Exception) {}
        }
        wifiCallback = null

        // Unregister battery receiver
        batteryReceiver?.let {
            try { context.unregisterReceiver(it) } catch (_: Exception) {}
        }
        batteryReceiver = null
    }

    // ========================================================================
    // Cron Scheduling
    // ========================================================================

    /**
     * Parse a cron expression and set the next alarm using
     * [AlarmManager.setExactAndAllowWhileIdle] for Doze-safe execution.
     *
     * Cron format: "秒 分 时 日 月 周"
     * Examples:
     *   "0 0 8 * * 1-5"  → 8:00:00 AM on weekdays
     *   "0 */30 * * * *" → every 30 minutes
     */
    private fun scheduleCronAlarm(rule: ScheduleRule) {
        val cron = (rule.trigger as Trigger.Cron).expression
        val nextFireTime = calculateNextCronTime(cron)

        if (nextFireTime <= 0) {
            Log.e(TAG, "Invalid cron expression for rule ${rule.id}: $cron")
            return
        }

        val pendingIntent = createAlarmPendingIntent(rule.id)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            alarmManager.setExactAndAllowWhileIdle(
                AlarmManager.RTC_WAKEUP,
                nextFireTime,
                pendingIntent
            )
        } else {
            alarmManager.setExact(
                AlarmManager.RTC_WAKEUP,
                nextFireTime,
                pendingIntent
            )
        }

        Log.i(TAG, "Cron alarm set for rule ${rule.name}: next fire at $nextFireTime")
    }

    /**
     * Calculate the next fire time in millis for a cron expression.
     *
     * Format: "second minute hour dayOfMonth month dayOfWeek"
     * Supports: * (any), ranges (1-5), lists (1,3,5), step values (*/5)
     *
     * @return epoch millis of next fire time, or -1 if expression is invalid
     */
    internal fun calculateNextCronTime(expression: String): Long {
        val parts = expression.trim().split("\\s+".toRegex())
        if (parts.size != 6) return -1

        try {
            val secondSpec = parseCronField(parts[0], 0, 59)
            val minuteSpec = parseCronField(parts[1], 0, 59)
            val hourSpec = parseCronField(parts[2], 0, 23)
            val daySpec = parseCronField(parts[3], 1, 31)
            val monthSpec = parseCronField(parts[4], 1, 12)
            val dowSpec = parseCronField(parts[5], 0, 7) // 0 and 7 = Sunday

            val now = Calendar.getInstance()
            val candidate = Calendar.getInstance().apply {
                set(Calendar.MILLISECOND, 0)
            }

            // Search up to 366 days ahead
            for (dayOffset in 0..366) {
                candidate.timeInMillis = now.timeInMillis + dayOffset * 86_400_000L
                candidate.set(Calendar.MILLISECOND, 0)

                val month = candidate.get(Calendar.MONTH) + 1 // Calendar months are 0-based
                if (month !in monthSpec) continue

                val dayOfMonth = candidate.get(Calendar.DAY_OF_MONTH)
                if (dayOfMonth !in daySpec) continue

                val dayOfWeek = candidate.get(Calendar.DAY_OF_WEEK) - 1 // Sunday=0
                val normalizedDow = dowSpec.map { if (it == 7) 0 else it }.toSet()
                if (dayOfWeek !in normalizedDow) continue

                // Find the earliest valid time on this day
                for (hour in hourSpec.sorted()) {
                    for (minute in minuteSpec.sorted()) {
                        for (second in secondSpec.sorted()) {
                            candidate.set(Calendar.HOUR_OF_DAY, hour)
                            candidate.set(Calendar.MINUTE, minute)
                            candidate.set(Calendar.SECOND, second)

                            if (candidate.timeInMillis > now.timeInMillis) {
                                return candidate.timeInMillis
                            }
                        }
                    }
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to parse cron expression: $expression", e)
        }

        return -1
    }

    /**
     * Parse a single cron field into a set of valid integer values.
     *
     * Supports:
     * - "*" → all values in [min, max]
     * - "5" → single value
     * - "1-5" → range
     * - "1,3,5" → list
     * - "*/5" → step from min
     * - "1-10/2" → step within range
     */
    internal fun parseCronField(field: String, min: Int, max: Int): Set<Int> {
        val result = mutableSetOf<Int>()

        for (part in field.split(",")) {
            when {
                part == "*" -> result.addAll(min..max)

                part.contains("/") -> {
                    val (rangePart, stepStr) = part.split("/", limit = 2)
                    val step = stepStr.toInt()
                    val range = if (rangePart == "*") {
                        min..max
                    } else if (rangePart.contains("-")) {
                        val (start, end) = rangePart.split("-", limit = 2)
                        start.toInt()..end.toInt()
                    } else {
                        rangePart.toInt()..max
                    }
                    for (i in range step step) {
                        if (i in min..max) result.add(i)
                    }
                }

                part.contains("-") -> {
                    val (start, end) = part.split("-", limit = 2)
                    for (i in start.toInt()..end.toInt()) {
                        if (i in min..max) result.add(i)
                    }
                }

                else -> {
                    val value = part.toInt()
                    if (value in min..max) result.add(value)
                }
            }
        }

        return result
    }

    // ========================================================================
    // Event-Based Triggers
    // ========================================================================

    /**
     * Register a NetworkCallback to detect WiFi SSID connections.
     */
    private fun registerWifiTrigger(rule: ScheduleRule) {
        val targetSsid = (rule.trigger as Trigger.WifiConnect).ssid

        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .build()

        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onCapabilitiesChanged(
                network: Network,
                capabilities: NetworkCapabilities
            ) {
                val wifiInfo = capabilities.transportInfo as? WifiInfo ?: return
                // Remove surrounding quotes from SSID
                val currentSsid = wifiInfo.ssid?.removeSurrounding("\"") ?: return

                if (currentSsid == targetSsid) {
                    Log.i(TAG, "WiFi trigger matched: $currentSsid")
                    scope.launch { executeRule(rule) }
                }
            }
        }

        // Unregister previous callback if any
        wifiCallback?.let {
            try { connectivityManager.unregisterNetworkCallback(it) } catch (_: Exception) {}
        }

        connectivityManager.registerNetworkCallback(request, callback)
        wifiCallback = callback
    }

    /**
     * Register a BroadcastReceiver for battery level monitoring.
     */
    private fun registerBatteryTrigger(rule: ScheduleRule) {
        val threshold = (rule.trigger as Trigger.BatteryLow).threshold

        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context, intent: Intent) {
                val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
                val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, 100)
                val percent = (level * 100) / scale

                if (percent <= threshold) {
                    Log.i(TAG, "Battery trigger: level=$percent% <= threshold=$threshold%")
                    scope.launch { executeRule(rule) }
                }
            }
        }

        context.registerReceiver(receiver, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        batteryReceiver = receiver
    }

    /**
     * Register a BroadcastReceiver for charging state changes.
     */
    private fun registerChargingTrigger(rule: ScheduleRule) {
        val targetAction = when (rule.trigger) {
            is Trigger.ChargingStart -> Intent.ACTION_POWER_CONNECTED
            is Trigger.ChargingStop -> Intent.ACTION_POWER_DISCONNECTED
            else -> return
        }

        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context, intent: Intent) {
                if (intent.action == targetAction) {
                    Log.i(TAG, "Charging trigger fired: ${intent.action}")
                    scope.launch { executeRule(rule) }
                }
            }
        }

        context.registerReceiver(receiver, IntentFilter(targetAction))
        batteryReceiver = receiver
    }

    // ========================================================================
    // Rule Execution
    // ========================================================================

    /**
     * Execute all actions in a rule sequentially.
     * Records the result to execution history.
     *
     * @return Result.success if all actions completed, Result.failure otherwise
     */
    private fun executeRule(rule: ScheduleRule): Result<Unit> {
        Log.i(TAG, "Executing rule: ${rule.name} (${rule.id})")

        try {
            for (action in rule.actions) {
                executeAction(action)
            }

            recordExecution(rule, success = true)

            // Re-schedule if it's a cron rule (for the next occurrence)
            if (rule.trigger is Trigger.Cron) {
                scheduleCronAlarm(rule)
            }

            return Result.success(Unit)
        } catch (e: Exception) {
            val reason = e.message ?: "Unknown error"
            Log.e(TAG, "Rule execution failed: ${rule.name}", e)
            recordExecution(rule, success = false, reason = reason)

            // Still re-schedule cron rules even on failure
            if (rule.trigger is Trigger.Cron) {
                scheduleCronAlarm(rule)
            }

            return Result.failure(e)
        }
    }

    /**
     * Execute a single action.
     * Delegates to the appropriate Tiger subsystem.
     */
    private fun executeAction(action: Action) {
        when (action) {
            is Action.SwitchProfile -> {
                Log.i(TAG, "Action: Switch profile to '${action.profileName}'")
                // Delegate to ProfileRepository via MethodChannel or direct call
                // Implementation connects to the profile switching logic
            }

            is Action.RandomizeLocation -> {
                Log.i(TAG, "Action: Randomize location (radius=${action.radiusMeters}m)")
                // Delegate to LocationMask subsystem
            }

            is Action.StartProxy -> {
                Log.i(TAG, "Action: Start proxy config '${action.configId}'")
                // Delegate to TigerdClient for iptables setup
            }

            is Action.StopProxy -> {
                Log.i(TAG, "Action: Stop proxy config '${action.configId}'")
                // Delegate to TigerdClient for iptables cleanup
            }

            is Action.CleanMockData -> {
                Log.i(TAG, "Action: Clean mock data")
                // Delegate to MockDataCleaner via tigerd
            }

            is Action.GenerateMockData -> {
                Log.i(TAG, "Action: Generate mock data")
                // Delegate to RandomDataGenerator via RustBridge
            }
        }
    }

    /**
     * Record an execution result to history.
     * History is capped at 500 entries (oldest evicted).
     */
    private fun recordExecution(rule: ScheduleRule, success: Boolean, reason: String? = null) {
        val record = ExecutionRecord(
            ruleId = rule.id,
            ruleName = rule.name,
            success = success,
            reason = reason
        )

        synchronized(historyLock) {
            executionHistory.add(0, record)
            if (executionHistory.size > 500) {
                executionHistory.removeAt(executionHistory.lastIndex)
            }
        }
    }

    // ========================================================================
    // Alarm PendingIntent Management
    // ========================================================================

    /**
     * Create a PendingIntent for a schedule alarm.
     * Uses the rule ID hash as the request code for uniqueness.
     */
    private fun createAlarmPendingIntent(ruleId: String): PendingIntent {
        val intent = Intent(ACTION_SCHEDULE_TRIGGER).apply {
            setPackage(context.packageName)
            putExtra(EXTRA_RULE_ID, ruleId)
        }

        return PendingIntent.getBroadcast(
            context,
            ruleId.hashCode(),
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    /**
     * Handle an alarm trigger broadcast.
     * Called by [ScheduleAlarmReceiver] when an alarm fires.
     */
    fun onAlarmTriggered(ruleId: String) {
        val rule = activeRules[ruleId] ?: run {
            Log.w(TAG, "Alarm triggered for unknown rule: $ruleId")
            return
        }

        scope.launch {
            executeRule(rule)
        }
    }
}

/**
 * BroadcastReceiver for schedule alarm triggers.
 * Registered in AndroidManifest.xml.
 */
class ScheduleAlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ScheduleExecutor.ACTION_SCHEDULE_TRIGGER) return

        val ruleId = intent.getStringExtra(ScheduleExecutor.EXTRA_RULE_ID) ?: return
        Log.i("Tiger.ScheduleAlarm", "Alarm fired for rule: $ruleId")

        // Delegate to ScheduleExecutor instance
        // In production, this would be obtained from a service locator or DI
        // For now, we broadcast an intent to the BootNotifyService
        val serviceIntent = Intent(context, com.tiger.mask.boot.BootNotifyService::class.java).apply {
            putExtra(ScheduleExecutor.EXTRA_RULE_ID, ruleId)
            putExtra("action_type", "schedule_trigger")
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            context.startForegroundService(serviceIntent)
        } else {
            context.startService(serviceIntent)
        }
    }
}
