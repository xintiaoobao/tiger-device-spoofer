package com.tiger.mask.boot

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log

/**
 * Broadcast receiver for system boot and lifecycle events.
 *
 * Handles:
 * - BOOT_COMPLETED / LOCKED_BOOT_COMPLETED — device finished booting
 * - USER_PRESENT — user unlocked the device
 * - CONNECTIVITY_CHANGE — network state changed
 * - MY_PACKAGE_REPLACED — Tiger APK was updated
 * - POWER_CONNECTED / POWER_DISCONNECTED — charging state changed
 *
 * On each event, starts [BootGuardService] as a foreground service to ensure
 * tigerd daemon and OAID service are running with watchdog monitoring.
 *
 * Declared in AndroidManifest.xml with android:process=":boot"
 * and android:directBootAware="true" for LOCKED_BOOT_COMPLETED.
 *
 * Requirements: 5.1, 5.2, 5.6
 */
class BootReceiver : BroadcastReceiver() {

    companion object {
        private const val TAG = "Tiger.BootReceiver"

        @Suppress("DEPRECATION")
        private const val ACTION_CONNECTIVITY_CHANGE =
            "android.net.conn.CONNECTIVITY_CHANGE"
    }

    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        Log.i(TAG, "Received broadcast: $action")

        when (action) {
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_LOCKED_BOOT_COMPLETED,
            Intent.ACTION_MY_PACKAGE_REPLACED,
            Intent.ACTION_USER_PRESENT,
            ACTION_CONNECTIVITY_CHANGE,
            Intent.ACTION_POWER_CONNECTED,
            Intent.ACTION_POWER_DISCONNECTED -> {
                startBootGuardService(context, action)
            }
        }
    }

    /**
     * Start [BootGuardService] as a foreground service with the triggering event.
     * On Android O+ uses startForegroundService to comply with background execution limits.
     */
    private fun startBootGuardService(context: Context, triggerAction: String) {
        val serviceIntent = Intent(context, BootGuardService::class.java).apply {
            putExtra(BootGuardService.EXTRA_TRIGGER_ACTION, triggerAction)
        }

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(serviceIntent)
            } else {
                context.startService(serviceIntent)
            }
            Log.i(TAG, "BootGuardService start requested (trigger: $triggerAction)")
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start BootGuardService", e)
        }
    }
}
