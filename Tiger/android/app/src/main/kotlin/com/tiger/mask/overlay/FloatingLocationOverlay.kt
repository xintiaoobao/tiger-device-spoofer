package com.tiger.mask.overlay

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.ServiceInfo
import android.database.ContentObserver
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.abs

/**
 * Foreground service that displays a draggable floating overlay widget showing
 * the current spoofed location coordinates in real-time.
 *
 * Features:
 * - SYSTEM_ALERT_WINDOW overlay with draggable positioning
 * - Real-time coordinate updates (every 1s or on location change via ContentObserver)
 * - Compact mode: lat/lng only
 * - Expanded mode: lat/lng + speed + bearing
 * - Show/hide toggle from the main app via Intent actions
 * - Permission checks for SYSTEM_ALERT_WINDOW
 * - Integration with existing location spoofing system (tiger_location SharedPreferences)
 *
 * Requirements: 6.9
 */
class FloatingLocationOverlay : Service() {

    companion object {
        private const val TAG = "Tiger.FloatingOverlay"

        /** Notification channel for the overlay foreground service */
        private const val CHANNEL_ID = "tiger_overlay_channel"

        /** Foreground notification ID (distinct from BootNotifyService) */
        private const val NOTIFICATION_ID = 1002

        /** SharedPreferences name for location data (matches TigerMethodChannel) */
        private const val PREFS_LOCATION = "tiger_location"

        /** SharedPreferences name for overlay state persistence */
        private const val PREFS_OVERLAY = "tiger_overlay_state"

        /** ContentProvider URI for location updates */
        private const val LOCATION_URI = "content://com.tiger.mask.config/location"

        /** Periodic refresh interval in milliseconds */
        private const val REFRESH_INTERVAL_MS = 1000L

        // ─── Intent Actions ─────────────────────────────────────────────────

        /** Action to show the floating overlay */
        const val ACTION_SHOW = "com.tiger.mask.overlay.ACTION_SHOW"

        /** Action to hide the floating overlay */
        const val ACTION_HIDE = "com.tiger.mask.overlay.ACTION_HIDE"

        /** Action to toggle between compact and expanded mode */
        const val ACTION_TOGGLE_MODE = "com.tiger.mask.overlay.ACTION_TOGGLE_MODE"

        /** Action to dismiss (stop) the overlay service entirely */
        const val ACTION_DISMISS = "com.tiger.mask.overlay.ACTION_DISMISS"

        // ─── Static Helpers ─────────────────────────────────────────────────

        /**
         * Check if the app has SYSTEM_ALERT_WINDOW permission.
         * On Android 6.0+ this requires explicit user grant via Settings.
         */
        @JvmStatic
        fun hasOverlayPermission(context: Context): Boolean {
            return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                Settings.canDrawOverlays(context)
            } else {
                true // Pre-M: permission granted at install time
            }
        }

        /**
         * Launch the system settings page to grant SYSTEM_ALERT_WINDOW permission.
         */
        @JvmStatic
        fun requestOverlayPermission(context: Context) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                val intent = Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:${context.packageName}")
                ).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(intent)
            }
        }

        /**
         * Start the overlay service and show the floating widget.
         * Returns false if overlay permission is not granted.
         */
        @JvmStatic
        fun start(context: Context): Boolean {
            if (!hasOverlayPermission(context)) {
                Log.w(TAG, "SYSTEM_ALERT_WINDOW permission not granted")
                return false
            }
            val intent = Intent(context, FloatingLocationOverlay::class.java).apply {
                action = ACTION_SHOW
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
            return true
        }

        /**
         * Stop the overlay service entirely.
         */
        @JvmStatic
        fun stop(context: Context) {
            val intent = Intent(context, FloatingLocationOverlay::class.java).apply {
                action = ACTION_DISMISS
            }
            context.startService(intent)
        }

        /**
         * Toggle visibility of the floating widget without stopping the service.
         */
        @JvmStatic
        fun toggleVisibility(context: Context, visible: Boolean) {
            val intent = Intent(context, FloatingLocationOverlay::class.java).apply {
                action = if (visible) ACTION_SHOW else ACTION_HIDE
            }
            context.startService(intent)
        }

        /**
         * Toggle between compact and expanded display mode.
         */
        @JvmStatic
        fun toggleMode(context: Context) {
            val intent = Intent(context, FloatingLocationOverlay::class.java).apply {
                action = ACTION_TOGGLE_MODE
            }
            context.startService(intent)
        }
    }

    // ─── State ──────────────────────────────────────────────────────────────

    private lateinit var windowManager: WindowManager
    private lateinit var notificationManager: NotificationManager
    private lateinit var locationPrefs: SharedPreferences
    private lateinit var overlayPrefs: SharedPreferences
    private lateinit var mainHandler: Handler

    private var overlayView: View? = null
    private var layoutParams: WindowManager.LayoutParams? = null
    private var isOverlayVisible = false
    private var isExpanded = false

    // UI references within the overlay
    private var tvCoordinates: TextView? = null
    private var tvSpeed: TextView? = null
    private var tvBearing: TextView? = null
    private var expandedContainer: LinearLayout? = null
    private var rootContainer: FrameLayout? = null

    // Location data cache
    private var currentLat = 0.0
    private var currentLng = 0.0
    private var currentSpeed = 0f
    private var currentBearing = 0f
    private var currentAltitude = 0.0
    private var isMockEnabled = false

    // Periodic refresh runnable
    private val refreshRunnable = object : Runnable {
        override fun run() {
            if (isOverlayVisible) {
                readLocationData()
                updateOverlayText()
                mainHandler.postDelayed(this, REFRESH_INTERVAL_MS)
            }
        }
    }

    // ContentObserver for location changes pushed by TigerMethodChannel
    private val locationObserver = object : ContentObserver(Handler(Looper.getMainLooper())) {
        override fun onChange(selfChange: Boolean) {
            super.onChange(selfChange)
            readLocationData()
            updateOverlayText()
        }
    }

    // SharedPreferences listener for immediate updates from joystick/GPX
    private val prefsListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key in setOf("latitude", "longitude", "speed", "bearing", "altitude", "mock_enabled")) {
            mainHandler.post {
                readLocationData()
                updateOverlayText()
            }
        }
    }

    // ─── Service Lifecycle ──────────────────────────────────────────────────

    override fun onCreate() {
        super.onCreate()
        Log.i(TAG, "FloatingLocationOverlay created")

        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        notificationManager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        locationPrefs = getSharedPreferences(PREFS_LOCATION, Context.MODE_PRIVATE)
        overlayPrefs = getSharedPreferences(PREFS_OVERLAY, Context.MODE_PRIVATE)
        mainHandler = Handler(Looper.getMainLooper())

        createNotificationChannel()

        // Register ContentObserver for location URI changes
        contentResolver.registerContentObserver(
            Uri.parse(LOCATION_URI),
            true,
            locationObserver
        )

        // Register SharedPreferences listener for direct location updates
        locationPrefs.registerOnSharedPreferenceChangeListener(prefsListener)

        // Restore expanded/compact mode from persisted state
        isExpanded = overlayPrefs.getBoolean("is_expanded", false)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Promote to foreground immediately
        startForegroundWithNotification()

        when (intent?.action) {
            ACTION_SHOW -> showOverlay()
            ACTION_HIDE -> hideOverlay()
            ACTION_TOGGLE_MODE -> toggleDisplayMode()
            ACTION_DISMISS -> {
                hideOverlay()
                stopSelf()
            }
            else -> showOverlay() // Default: show
        }

        return START_STICKY
    }

    override fun onDestroy() {
        super.onDestroy()
        Log.i(TAG, "FloatingLocationOverlay destroyed")

        hideOverlay()
        mainHandler.removeCallbacks(refreshRunnable)
        contentResolver.unregisterContentObserver(locationObserver)
        locationPrefs.unregisterOnSharedPreferenceChangeListener(prefsListener)
    }

    override fun onBind(intent: Intent?): IBinder? = null

    // ─── Overlay Management ─────────────────────────────────────────────────

    /**
     * Create and display the floating overlay widget.
     * If already visible, this is a no-op.
     */
    private fun showOverlay() {
        if (isOverlayVisible) return

        if (!hasOverlayPermission(this)) {
            Log.e(TAG, "Cannot show overlay: SYSTEM_ALERT_WINDOW permission not granted")
            stopSelf()
            return
        }

        // Read current location data
        readLocationData()

        // Build the overlay view hierarchy
        overlayView = createOverlayView()

        // Configure window layout params for the overlay
        layoutParams = createLayoutParams()

        // Restore last position if available
        val savedX = overlayPrefs.getInt("pos_x", 0)
        val savedY = overlayPrefs.getInt("pos_y", 100)
        layoutParams?.x = savedX
        layoutParams?.y = savedY

        try {
            windowManager.addView(overlayView, layoutParams)
            isOverlayVisible = true
            updateOverlayText()

            // Start periodic refresh
            mainHandler.postDelayed(refreshRunnable, REFRESH_INTERVAL_MS)

            Log.i(TAG, "Overlay shown")
        } catch (e: Exception) {
            Log.e(TAG, "Failed to add overlay view", e)
            overlayView = null
            stopSelf()
        }
    }

    /**
     * Remove the floating overlay from the window manager.
     */
    private fun hideOverlay() {
        if (!isOverlayVisible) return

        mainHandler.removeCallbacks(refreshRunnable)

        try {
            overlayView?.let { windowManager.removeView(it) }
        } catch (e: Exception) {
            Log.w(TAG, "Error removing overlay view", e)
        }

        overlayView = null
        tvCoordinates = null
        tvSpeed = null
        tvBearing = null
        expandedContainer = null
        rootContainer = null
        isOverlayVisible = false

        Log.i(TAG, "Overlay hidden")
    }

    /**
     * Toggle between compact (coordinates only) and expanded (coordinates + speed + bearing) mode.
     */
    private fun toggleDisplayMode() {
        isExpanded = !isExpanded
        overlayPrefs.edit().putBoolean("is_expanded", isExpanded).apply()

        expandedContainer?.visibility = if (isExpanded) View.VISIBLE else View.GONE
        updateOverlayText()

        // Update layout params to accommodate size change
        overlayView?.let {
            try {
                windowManager.updateViewLayout(it, layoutParams)
            } catch (e: Exception) {
                Log.w(TAG, "Failed to update overlay layout", e)
            }
        }
    }

    // ─── View Construction ──────────────────────────────────────────────────

    /**
     * Programmatically create the overlay view hierarchy.
     * No XML layout dependency — fully self-contained.
     *
     * Structure:
     * FrameLayout (root, semi-transparent background, rounded)
     *   └─ LinearLayout (vertical)
     *       ├─ TextView (coordinates: "39.9042° N, 116.4074° E")
     *       └─ LinearLayout (expanded container, hidden in compact mode)
     *           ├─ TextView (speed: "⚡ 12.5 m/s")
     *           └─ TextView (bearing: "🧭 45.0°")
     */
    private fun createOverlayView(): View {
        val density = resources.displayMetrics.density

        // Root container with background and touch handling
        val root = FrameLayout(this).apply {
            setPadding(dp(8), dp(6), dp(8), dp(6))
            setBackgroundColor(0xDD1A1A2E.toInt()) // Dark semi-transparent
            // Rounded corners via GradientDrawable
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(0xDD1A1A2E.toInt())
                cornerRadius = dp(12).toFloat()
                setStroke(dp(1), 0xFF3D3D5C.toInt())
            }
            elevation = dp(4).toFloat()
        }
        rootContainer = root

        val contentLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }

        // Coordinates text (always visible)
        tvCoordinates = TextView(this).apply {
            setTextColor(0xFF00E676.toInt()) // Green accent
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.MONOSPACE
            text = formatCoordinates()
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        contentLayout.addView(tvCoordinates)

        // Expanded container (speed + bearing)
        expandedContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = if (isExpanded) View.VISIBLE else View.GONE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(2)
            }
        }

        tvSpeed = TextView(this).apply {
            setTextColor(0xFFFFD54F.toInt()) // Amber
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
            typeface = Typeface.MONOSPACE
            text = formatSpeed()
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        expandedContainer!!.addView(tvSpeed)

        tvBearing = TextView(this).apply {
            setTextColor(0xFF80DEEA.toInt()) // Cyan
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
            typeface = Typeface.MONOSPACE
            text = formatBearing()
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        expandedContainer!!.addView(tvBearing)

        contentLayout.addView(expandedContainer)
        root.addView(contentLayout)

        // Attach drag touch listener
        root.setOnTouchListener(DragTouchListener())

        // Double-tap to toggle mode
        root.setOnClickListener {
            toggleDisplayMode()
        }

        return root
    }

    /**
     * Create WindowManager.LayoutParams for the overlay.
     * Uses TYPE_APPLICATION_OVERLAY on Android O+ (API 26+).
     */
    private fun createLayoutParams(): WindowManager.LayoutParams {
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

        return WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 0
            y = 100
        }
    }

    // ─── Data Reading & Formatting ──────────────────────────────────────────

    /**
     * Read the current spoofed location data from SharedPreferences.
     * This is the same data written by TigerMethodChannel's handleSetMockLocation
     * and handleUpdateJoystickPosition.
     */
    private fun readLocationData() {
        currentLat = locationPrefs.getFloat("latitude", 0f).toDouble()
        currentLng = locationPrefs.getFloat("longitude", 0f).toDouble()
        currentSpeed = locationPrefs.getFloat("speed", 0f)
        currentBearing = locationPrefs.getFloat("bearing", 0f)
        currentAltitude = locationPrefs.getFloat("altitude", 0f).toDouble()
        isMockEnabled = locationPrefs.getBoolean("mock_enabled", false)
    }

    /**
     * Update all text views in the overlay with current location data.
     */
    private fun updateOverlayText() {
        if (!isOverlayVisible) return

        mainHandler.post {
            tvCoordinates?.text = formatCoordinates()
            if (isExpanded) {
                tvSpeed?.text = formatSpeed()
                tvBearing?.text = formatBearing()
            }

            // Dim the text if mock is disabled
            val alpha = if (isMockEnabled) 1.0f else 0.4f
            rootContainer?.alpha = alpha
        }
    }

    /**
     * Format coordinates for display.
     * Example: "39.9042° N, 116.4074° E"
     */
    private fun formatCoordinates(): String {
        if (!isMockEnabled) return "── OFF ──"

        val latDir = if (currentLat >= 0) "N" else "S"
        val lngDir = if (currentLng >= 0) "E" else "W"
        val latAbs = abs(currentLat)
        val lngAbs = abs(currentLng)

        return String.format("%.4f° %s, %.4f° %s", latAbs, latDir, lngAbs, lngDir)
    }

    /**
     * Format speed for expanded display.
     * Example: "⚡ 12.5 m/s (45.0 km/h)"
     */
    private fun formatSpeed(): String {
        val kmh = currentSpeed * 3.6f
        return String.format("⚡ %.1f m/s (%.1f km/h)", currentSpeed, kmh)
    }

    /**
     * Format bearing for expanded display.
     * Example: "🧭 45.0° NE"
     */
    private fun formatBearing(): String {
        val direction = bearingToCardinal(currentBearing)
        return String.format("🧭 %.1f° %s | Alt: %.0fm", currentBearing, direction, currentAltitude)
    }

    /**
     * Convert bearing degrees to cardinal direction string.
     */
    private fun bearingToCardinal(bearing: Float): String {
        val normalized = ((bearing % 360) + 360) % 360
        return when {
            normalized < 22.5f -> "N"
            normalized < 67.5f -> "NE"
            normalized < 112.5f -> "E"
            normalized < 157.5f -> "SE"
            normalized < 202.5f -> "S"
            normalized < 247.5f -> "SW"
            normalized < 292.5f -> "W"
            normalized < 337.5f -> "NW"
            else -> "N"
        }
    }

    // ─── Drag Touch Handling ────────────────────────────────────────────────

    /**
     * Touch listener that enables dragging the overlay widget around the screen.
     * Distinguishes between drag gestures and tap gestures (for mode toggle).
     */
    private inner class DragTouchListener : View.OnTouchListener {
        private var initialX = 0
        private var initialY = 0
        private var initialTouchX = 0f
        private var initialTouchY = 0f
        private var isDragging = false

        /** Minimum movement in pixels to consider it a drag vs a tap */
        private val dragThreshold = dp(8).toFloat()

        override fun onTouch(view: View, event: MotionEvent): Boolean {
            val params = layoutParams ?: return false

            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    initialX = params.x
                    initialY = params.y
                    initialTouchX = event.rawX
                    initialTouchY = event.rawY
                    isDragging = false
                    return true
                }

                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - initialTouchX
                    val dy = event.rawY - initialTouchY

                    if (!isDragging && (abs(dx) > dragThreshold || abs(dy) > dragThreshold)) {
                        isDragging = true
                    }

                    if (isDragging) {
                        params.x = initialX + dx.toInt()
                        params.y = initialY + dy.toInt()
                        try {
                            windowManager.updateViewLayout(view, params)
                        } catch (e: Exception) {
                            Log.w(TAG, "Failed to update view position", e)
                        }
                    }
                    return true
                }

                MotionEvent.ACTION_UP -> {
                    if (isDragging) {
                        // Persist position for next show
                        overlayPrefs.edit()
                            .putInt("pos_x", params.x)
                            .putInt("pos_y", params.y)
                            .apply()
                    } else {
                        // It was a tap — trigger click listener for mode toggle
                        view.performClick()
                    }
                    return true
                }
            }
            return false
        }
    }

    // ─── Notification ───────────────────────────────────────────────────────

    /**
     * Start as foreground service with a minimal notification.
     * Uses FOREGROUND_SERVICE_TYPE_SPECIAL_USE on Android 14+ since this is
     * a location display overlay (not data sync).
     */
    private fun startForegroundWithNotification() {
        val notification = buildNotification()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun buildNotification(): Notification {
        // PendingIntent to open the main app
        val launchIntent = packageManager.getLaunchIntentForPackage(packageName)
        val pendingIntent = if (launchIntent != null) {
            PendingIntent.getActivity(
                this, 0, launchIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        } else null

        // PendingIntent to dismiss the overlay
        val dismissIntent = Intent(this, FloatingLocationOverlay::class.java).apply {
            action = ACTION_DISMISS
        }
        val dismissPendingIntent = PendingIntent.getService(
            this, 1, dismissIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }

        return builder
            .setContentTitle("Tiger Location Overlay")
            .setContentText("Showing spoofed coordinates")
            .setSmallIcon(android.R.drawable.ic_menu_mylocation)
            .setOngoing(true)
            .setShowWhen(false)
            .apply {
                if (pendingIntent != null) setContentIntent(pendingIntent)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    addAction(
                        Notification.Action.Builder(
                            null, "Dismiss", dismissPendingIntent
                        ).build()
                    )
                }
            }
            .build()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Location Overlay",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Floating window showing spoofed location coordinates"
                setShowBadge(false)
            }
            notificationManager.createNotificationChannel(channel)
        }
    }

    // ─── Utility ────────────────────────────────────────────────────────────

    /**
     * Convert dp to pixels.
     */
    private fun dp(dp: Int): Int {
        return (dp * resources.displayMetrics.density + 0.5f).toInt()
    }
}
