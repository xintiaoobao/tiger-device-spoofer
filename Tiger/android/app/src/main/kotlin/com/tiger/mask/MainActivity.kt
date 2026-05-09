package com.tiger.mask

import android.os.Bundle
import io.flutter.embedding.android.FlutterActivity
import io.flutter.embedding.engine.FlutterEngine
import com.tiger.mask.bridge.CrashMethodChannel
import com.tiger.mask.crash.CrashReporter

/**
 * Tiger's main Flutter activity.
 *
 * Configures the Flutter engine with platform channels and initializes
 * the crash reporting system so that Flutter exceptions are captured
 * by the native Bugly SDK.
 *
 * Requirements: 12.1 (Flutter exception → Bugly SDK)
 */
class MainActivity : FlutterActivity() {

    private var crashMethodChannel: CrashMethodChannel? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Initialize CrashReporter in the main app process if not already done
        // (BootGuardService runs in :boot process, so main process needs its own init)
        CrashReporter.initialize(this, isDebug = false)
    }

    override fun configureFlutterEngine(flutterEngine: FlutterEngine) {
        super.configureFlutterEngine(flutterEngine)

        // Register the crash reporting MethodChannel so Flutter exceptions
        // are forwarded to the native Bugly SDK (Requirement 12.1)
        crashMethodChannel = CrashMethodChannel(
            flutterEngine.dartExecutor.binaryMessenger
        ).also { it.register() }
    }

    override fun cleanUpFlutterEngine(flutterEngine: FlutterEngine) {
        crashMethodChannel?.unregister()
        crashMethodChannel = null
        super.cleanUpFlutterEngine(flutterEngine)
    }
}
