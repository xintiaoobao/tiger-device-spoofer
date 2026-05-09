package com.tiger.mask.location

import android.content.Context
import android.net.Uri
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory
import java.io.InputStream
import java.io.StringReader
import kotlin.math.*

/**
 * GPX path replay engine with configurable speed and realistic timing.
 *
 * Parses GPX XML files (waypoints, tracks, routes), interpolates positions
 * along the path at a configurable speed, and continuously updates the
 * spoofed location via SharedPreferences (tiger_location).
 *
 * Supports:
 * - GPX 1.0 and 1.1 format (wpt, trk/trkseg/trkpt, rte/rtept elements)
 * - Speed presets: walking (1.4 m/s), cycling (5.5 m/s), driving (13.9 m/s), custom
 * - Pause/resume/stop/restart controls
 * - Configurable update interval (default 1 second)
 * - Bearing calculation between consecutive points using haversine formula
 * - Elevation interpolation
 *
 * Requirements: 6.6
 */
class GpxReplayEngine(private val context: Context) {

    // ========================================================================
    // Public Types
    // ========================================================================

    /**
     * A single geographic point extracted from GPX data.
     */
    data class GpxPoint(
        val latitude: Double,
        val longitude: Double,
        val elevation: Double = 0.0,
        val timestamp: Long = 0L // epoch millis, 0 if not present in GPX
    )

    /**
     * Parsed GPX data containing waypoints, tracks, and routes.
     */
    data class GpxData(
        val waypoints: List<GpxPoint>,
        val tracks: List<List<GpxPoint>>,   // Each track is a list of segments flattened
        val routes: List<List<GpxPoint>>
    ) {
        /**
         * Returns all points in order: tracks first, then routes, then waypoints.
         * Tracks and routes maintain their internal ordering.
         */
        fun allPointsOrdered(): List<GpxPoint> {
            val result = mutableListOf<GpxPoint>()
            tracks.forEach { result.addAll(it) }
            routes.forEach { result.addAll(it) }
            if (result.isEmpty()) {
                result.addAll(waypoints)
            }
            return result
        }
    }

    /**
     * Speed presets for path replay.
     */
    enum class SpeedPreset(val metersPerSecond: Double) {
        WALKING(1.4),
        CYCLING(5.5),
        DRIVING(13.9);
    }

    /**
     * Current state of the replay engine.
     */
    enum class ReplayState {
        IDLE,
        PLAYING,
        PAUSED,
        COMPLETED
    }

    /**
     * Progress information emitted during replay.
     */
    data class ReplayProgress(
        val state: ReplayState = ReplayState.IDLE,
        val currentPoint: GpxPoint? = null,
        val bearing: Float = 0f,
        val currentSpeed: Float = 0f,
        val pointIndex: Int = 0,
        val totalPoints: Int = 0,
        val distanceCoveredMeters: Double = 0.0,
        val totalDistanceMeters: Double = 0.0,
        val elapsedTimeMs: Long = 0L,
        val estimatedTotalTimeMs: Long = 0L
    )

    // ========================================================================
    // Configuration
    // ========================================================================

    /** Speed in meters per second for path traversal */
    var speedMetersPerSecond: Double = SpeedPreset.WALKING.metersPerSecond
        private set

    /** Interval between location updates in milliseconds */
    var updateIntervalMs: Long = 1000L
        private set

    /** Whether to loop the path when completed */
    var loopEnabled: Boolean = false

    // ========================================================================
    // State
    // ========================================================================

    private val _progress = MutableStateFlow(ReplayProgress())
    val progress: StateFlow<ReplayProgress> = _progress.asStateFlow()

    private var replayJob: Job? = null
    private var replayScope: CoroutineScope? = null
    private var parsedPoints: List<GpxPoint> = emptyList()
    private var segmentDistances: List<Double> = emptyList()
    private var totalDistance: Double = 0.0
    private var distanceTraveled: Double = 0.0
    private var currentSegmentIndex: Int = 0
    private var distanceInCurrentSegment: Double = 0.0
    private var startTimeMs: Long = 0L
    private var pausedElapsedMs: Long = 0L

    val currentState: ReplayState
        get() = _progress.value.state

    // ========================================================================
    // Public API
    // ========================================================================

    /**
     * Set the replay speed using a preset.
     */
    fun setSpeed(preset: SpeedPreset) {
        speedMetersPerSecond = preset.metersPerSecond
    }

    /**
     * Set a custom replay speed in meters per second.
     * @param mps speed in m/s, clamped to [0.1, 100.0]
     */
    fun setSpeed(mps: Double) {
        speedMetersPerSecond = mps.coerceIn(0.1, 100.0)
    }

    /**
     * Set the update interval for location emissions.
     * @param intervalMs interval in milliseconds, clamped to [100, 10000]
     */
    fun setUpdateInterval(intervalMs: Long) {
        updateIntervalMs = intervalMs.coerceIn(100L, 10000L)
    }

    /**
     * Parse a GPX XML string and load the path for replay.
     * @return parsed GpxData, or null if parsing fails
     */
    fun loadGpx(gpxXml: String): GpxData? {
        return try {
            val data = parseGpx(gpxXml)
            val points = data.allPointsOrdered()
            if (points.size < 2) return null
            loadPoints(points)
            data
        } catch (e: Exception) {
            null
        }
    }

    /**
     * Parse a GPX file from an InputStream and load the path for replay.
     * @return parsed GpxData, or null if parsing fails
     */
    fun loadGpx(inputStream: InputStream): GpxData? {
        return try {
            val xml = inputStream.bufferedReader().readText()
            loadGpx(xml)
        } catch (e: Exception) {
            null
        }
    }

    /**
     * Load a pre-parsed list of points for replay.
     * @param points list of at least 2 GpxPoints
     * @return true if loaded successfully
     */
    fun loadPoints(points: List<GpxPoint>): Boolean {
        if (points.size < 2) return false
        stop()
        parsedPoints = points
        computeSegmentDistances()
        resetPosition()
        return true
    }

    /**
     * Start or resume path replay.
     * Updates tiger_location SharedPreferences at each interval.
     */
    fun start() {
        when (currentState) {
            ReplayState.IDLE, ReplayState.COMPLETED -> {
                resetPosition()
                startReplay()
            }
            ReplayState.PAUSED -> {
                resumeReplay()
            }
            ReplayState.PLAYING -> {
                // Already playing, no-op
            }
        }
    }

    /**
     * Pause the replay. Can be resumed with start().
     */
    fun pause() {
        if (currentState != ReplayState.PLAYING) return
        pausedElapsedMs += System.currentTimeMillis() - startTimeMs
        replayJob?.cancel()
        replayJob = null
        updateState(ReplayState.PAUSED)
    }

    /**
     * Stop the replay and reset to the beginning.
     */
    fun stop() {
        replayJob?.cancel()
        replayJob = null
        replayScope?.cancel()
        replayScope = null
        resetPosition()
        updateState(ReplayState.IDLE)
    }

    /**
     * Restart the replay from the beginning.
     */
    fun restart() {
        stop()
        start()
    }

    /**
     * Release all resources. Call when the engine is no longer needed.
     */
    fun release() {
        stop()
        parsedPoints = emptyList()
        segmentDistances = emptyList()
    }

    // ========================================================================
    // GPX Parsing
    // ========================================================================

    /**
     * Parse GPX XML content into structured GpxData.
     * Supports GPX 1.0 and 1.1 with wpt, trk/trkseg/trkpt, rte/rtept elements.
     */
    internal fun parseGpx(gpxXml: String): GpxData {
        val waypoints = mutableListOf<GpxPoint>()
        val tracks = mutableListOf<List<GpxPoint>>()
        val routes = mutableListOf<List<GpxPoint>>()

        val factory = XmlPullParserFactory.newInstance()
        factory.isNamespaceAware = false
        val parser = factory.newPullParser()
        parser.setInput(StringReader(gpxXml))

        var currentTrackSegment = mutableListOf<GpxPoint>()
        var currentRoute = mutableListOf<GpxPoint>()
        var currentTrackPoints = mutableListOf<List<GpxPoint>>()
        var inTrack = false
        var inTrackSeg = false
        var inRoute = false

        // Point parsing state
        var pointLat: Double? = null
        var pointLon: Double? = null
        var pointEle: Double = 0.0
        var pointTime: Long = 0L
        var inPoint = false // true when inside wpt, trkpt, or rtept
        var currentTag = ""
        var textBuffer = StringBuilder()

        var eventType = parser.eventType
        while (eventType != XmlPullParser.END_DOCUMENT) {
            when (eventType) {
                XmlPullParser.START_TAG -> {
                    val tag = parser.name.lowercase()
                    currentTag = tag
                    textBuffer.clear()

                    when (tag) {
                        "trk" -> {
                            inTrack = true
                            currentTrackPoints = mutableListOf()
                        }
                        "trkseg" -> {
                            inTrackSeg = true
                            currentTrackSegment = mutableListOf()
                        }
                        "rte" -> {
                            inRoute = true
                            currentRoute = mutableListOf()
                        }
                        "wpt", "trkpt", "rtept" -> {
                            inPoint = true
                            pointLat = parser.getAttributeValue(null, "lat")?.toDoubleOrNull()
                            pointLon = parser.getAttributeValue(null, "lon")?.toDoubleOrNull()
                            pointEle = 0.0
                            pointTime = 0L
                        }
                    }
                }

                XmlPullParser.TEXT -> {
                    textBuffer.append(parser.text)
                }

                XmlPullParser.END_TAG -> {
                    val tag = parser.name.lowercase()

                    when (tag) {
                        "ele" -> {
                            if (inPoint) {
                                pointEle = textBuffer.toString().trim().toDoubleOrNull() ?: 0.0
                            }
                        }
                        "time" -> {
                            if (inPoint) {
                                pointTime = parseIso8601(textBuffer.toString().trim())
                            }
                        }
                        "wpt" -> {
                            if (pointLat != null && pointLon != null) {
                                waypoints.add(GpxPoint(pointLat!!, pointLon!!, pointEle, pointTime))
                            }
                            inPoint = false
                        }
                        "trkpt" -> {
                            if (pointLat != null && pointLon != null) {
                                currentTrackSegment.add(GpxPoint(pointLat!!, pointLon!!, pointEle, pointTime))
                            }
                            inPoint = false
                        }
                        "rtept" -> {
                            if (pointLat != null && pointLon != null) {
                                currentRoute.add(GpxPoint(pointLat!!, pointLon!!, pointEle, pointTime))
                            }
                            inPoint = false
                        }
                        "trkseg" -> {
                            if (currentTrackSegment.isNotEmpty()) {
                                currentTrackPoints.add(currentTrackSegment.toList())
                            }
                            inTrackSeg = false
                        }
                        "trk" -> {
                            // Flatten all segments into one track
                            val allPoints = currentTrackPoints.flatten()
                            if (allPoints.isNotEmpty()) {
                                tracks.add(allPoints)
                            }
                            inTrack = false
                        }
                        "rte" -> {
                            if (currentRoute.isNotEmpty()) {
                                routes.add(currentRoute.toList())
                            }
                            inRoute = false
                        }
                    }
                    textBuffer.clear()
                    currentTag = ""
                }
            }
            eventType = parser.next()
        }

        return GpxData(waypoints, tracks, routes)
    }

    // ========================================================================
    // Geo Math (Haversine)
    // ========================================================================

    companion object {
        private const val EARTH_RADIUS_METERS = 6_371_000.0
        private const val PREFS_LOCATION = "tiger_location"
        private const val LOCATION_URI = "content://com.tiger.mask.config/location"

        /**
         * Calculate the great-circle distance between two points using the Haversine formula.
         * @return distance in meters
         */
        @JvmStatic
        fun haversineDistance(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
            val dLat = Math.toRadians(lat2 - lat1)
            val dLon = Math.toRadians(lon2 - lon1)
            val a = sin(dLat / 2).pow(2) +
                    cos(Math.toRadians(lat1)) * cos(Math.toRadians(lat2)) *
                    sin(dLon / 2).pow(2)
            val c = 2 * atan2(sqrt(a), sqrt(1 - a))
            return EARTH_RADIUS_METERS * c
        }

        /**
         * Calculate the initial bearing from point 1 to point 2.
         * @return bearing in degrees [0, 360)
         */
        @JvmStatic
        fun calculateBearing(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
            val lat1Rad = Math.toRadians(lat1)
            val lat2Rad = Math.toRadians(lat2)
            val dLonRad = Math.toRadians(lon2 - lon1)

            val x = sin(dLonRad) * cos(lat2Rad)
            val y = cos(lat1Rad) * sin(lat2Rad) -
                    sin(lat1Rad) * cos(lat2Rad) * cos(dLonRad)

            val bearing = Math.toDegrees(atan2(x, y))
            return (bearing + 360) % 360
        }

        /**
         * Linearly interpolate between two GpxPoints based on a fraction [0.0, 1.0].
         */
        @JvmStatic
        fun interpolate(p1: GpxPoint, p2: GpxPoint, fraction: Double): GpxPoint {
            val f = fraction.coerceIn(0.0, 1.0)
            return GpxPoint(
                latitude = p1.latitude + (p2.latitude - p1.latitude) * f,
                longitude = p1.longitude + (p2.longitude - p1.longitude) * f,
                elevation = p1.elevation + (p2.elevation - p1.elevation) * f,
                timestamp = if (p1.timestamp > 0 && p2.timestamp > 0) {
                    p1.timestamp + ((p2.timestamp - p1.timestamp) * f).toLong()
                } else 0L
            )
        }
    }

    // ========================================================================
    // Internal: Replay Logic
    // ========================================================================

    private fun computeSegmentDistances() {
        if (parsedPoints.size < 2) {
            segmentDistances = emptyList()
            totalDistance = 0.0
            return
        }
        val distances = mutableListOf<Double>()
        var total = 0.0
        for (i in 0 until parsedPoints.size - 1) {
            val d = haversineDistance(
                parsedPoints[i].latitude, parsedPoints[i].longitude,
                parsedPoints[i + 1].latitude, parsedPoints[i + 1].longitude
            )
            distances.add(d)
            total += d
        }
        segmentDistances = distances
        totalDistance = total
    }

    private fun resetPosition() {
        distanceTraveled = 0.0
        currentSegmentIndex = 0
        distanceInCurrentSegment = 0.0
        pausedElapsedMs = 0L
        startTimeMs = 0L
        _progress.value = ReplayProgress(
            state = ReplayState.IDLE,
            totalPoints = parsedPoints.size,
            totalDistanceMeters = totalDistance,
            estimatedTotalTimeMs = if (speedMetersPerSecond > 0) {
                (totalDistance / speedMetersPerSecond * 1000).toLong()
            } else 0L
        )
    }

    private fun startReplay() {
        if (parsedPoints.size < 2 || segmentDistances.isEmpty()) return

        replayScope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        startTimeMs = System.currentTimeMillis()
        updateState(ReplayState.PLAYING)

        replayJob = replayScope!!.launch {
            while (isActive) {
                // Calculate distance to advance this tick
                val advanceDistance = speedMetersPerSecond * (updateIntervalMs / 1000.0)
                advanceAlongPath(advanceDistance)

                // Get interpolated position
                val position = getCurrentInterpolatedPoint()
                val bearing = getCurrentBearing()

                // Write to SharedPreferences
                writeLocationToPrefs(position, bearing)

                // Update progress
                val elapsed = pausedElapsedMs + (System.currentTimeMillis() - startTimeMs)
                _progress.value = ReplayProgress(
                    state = ReplayState.PLAYING,
                    currentPoint = position,
                    bearing = bearing.toFloat(),
                    currentSpeed = speedMetersPerSecond.toFloat(),
                    pointIndex = currentSegmentIndex,
                    totalPoints = parsedPoints.size,
                    distanceCoveredMeters = distanceTraveled,
                    totalDistanceMeters = totalDistance,
                    elapsedTimeMs = elapsed,
                    estimatedTotalTimeMs = if (speedMetersPerSecond > 0) {
                        (totalDistance / speedMetersPerSecond * 1000).toLong()
                    } else 0L
                )

                // Check if we've reached the end
                if (currentSegmentIndex >= segmentDistances.size) {
                    if (loopEnabled) {
                        resetPosition()
                        startTimeMs = System.currentTimeMillis()
                        updateState(ReplayState.PLAYING)
                    } else {
                        updateState(ReplayState.COMPLETED)
                        break
                    }
                }

                delay(updateIntervalMs)
            }
        }
    }

    private fun resumeReplay() {
        if (parsedPoints.size < 2 || segmentDistances.isEmpty()) return

        replayScope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        startTimeMs = System.currentTimeMillis()
        updateState(ReplayState.PLAYING)

        replayJob = replayScope!!.launch {
            while (isActive) {
                val advanceDistance = speedMetersPerSecond * (updateIntervalMs / 1000.0)
                advanceAlongPath(advanceDistance)

                val position = getCurrentInterpolatedPoint()
                val bearing = getCurrentBearing()

                writeLocationToPrefs(position, bearing)

                val elapsed = pausedElapsedMs + (System.currentTimeMillis() - startTimeMs)
                _progress.value = ReplayProgress(
                    state = ReplayState.PLAYING,
                    currentPoint = position,
                    bearing = bearing.toFloat(),
                    currentSpeed = speedMetersPerSecond.toFloat(),
                    pointIndex = currentSegmentIndex,
                    totalPoints = parsedPoints.size,
                    distanceCoveredMeters = distanceTraveled,
                    totalDistanceMeters = totalDistance,
                    elapsedTimeMs = elapsed,
                    estimatedTotalTimeMs = if (speedMetersPerSecond > 0) {
                        (totalDistance / speedMetersPerSecond * 1000).toLong()
                    } else 0L
                )

                if (currentSegmentIndex >= segmentDistances.size) {
                    if (loopEnabled) {
                        resetPosition()
                        startTimeMs = System.currentTimeMillis()
                        updateState(ReplayState.PLAYING)
                    } else {
                        updateState(ReplayState.COMPLETED)
                        break
                    }
                }

                delay(updateIntervalMs)
            }
        }
    }

    /**
     * Advance the current position along the path by the given distance in meters.
     */
    private fun advanceAlongPath(distanceMeters: Double) {
        var remaining = distanceMeters
        while (remaining > 0 && currentSegmentIndex < segmentDistances.size) {
            val segmentLength = segmentDistances[currentSegmentIndex]
            val remainingInSegment = segmentLength - distanceInCurrentSegment

            if (remaining < remainingInSegment) {
                distanceInCurrentSegment += remaining
                distanceTraveled += remaining
                remaining = 0.0
            } else {
                // Move to next segment
                distanceTraveled += remainingInSegment
                remaining -= remainingInSegment
                currentSegmentIndex++
                distanceInCurrentSegment = 0.0
            }
        }
    }

    /**
     * Get the current interpolated point based on position within the current segment.
     */
    private fun getCurrentInterpolatedPoint(): GpxPoint {
        if (currentSegmentIndex >= segmentDistances.size) {
            // At the end
            return parsedPoints.last()
        }
        if (currentSegmentIndex >= parsedPoints.size - 1) {
            return parsedPoints.last()
        }

        val segmentLength = segmentDistances[currentSegmentIndex]
        val fraction = if (segmentLength > 0) {
            (distanceInCurrentSegment / segmentLength).coerceIn(0.0, 1.0)
        } else {
            0.0
        }

        return interpolate(
            parsedPoints[currentSegmentIndex],
            parsedPoints[currentSegmentIndex + 1],
            fraction
        )
    }

    /**
     * Get the current bearing based on the direction of the current segment.
     */
    private fun getCurrentBearing(): Double {
        if (parsedPoints.size < 2) return 0.0
        val idx = currentSegmentIndex.coerceAtMost(parsedPoints.size - 2)
        return calculateBearing(
            parsedPoints[idx].latitude, parsedPoints[idx].longitude,
            parsedPoints[idx + 1].latitude, parsedPoints[idx + 1].longitude
        )
    }

    /**
     * Write the current interpolated location to SharedPreferences for the Xposed module.
     */
    private fun writeLocationToPrefs(point: GpxPoint, bearing: Double) {
        val prefs = context.getSharedPreferences(PREFS_LOCATION, Context.MODE_PRIVATE)
        prefs.edit()
            .putFloat("latitude", point.latitude.toFloat())
            .putFloat("longitude", point.longitude.toFloat())
            .putFloat("altitude", point.elevation.toFloat())
            .putFloat("speed", speedMetersPerSecond.toFloat())
            .putFloat("bearing", bearing.toFloat())
            .putFloat("accuracy", 5f) // High accuracy for simulated GPS
            .putBoolean("mock_enabled", true)
            .putBoolean("gpx_replay_active", true)
            .apply()

        // Notify ConfigProvider to push update to Xposed modules
        try {
            context.contentResolver.notifyChange(Uri.parse(LOCATION_URI), null)
        } catch (_: Exception) {
            // ContentProvider may not be available in all contexts
        }
    }

    private fun updateState(state: ReplayState) {
        _progress.value = _progress.value.copy(state = state)
    }

    // ========================================================================
    // Internal: ISO 8601 Time Parsing
    // ========================================================================

    /**
     * Parse ISO 8601 timestamp string to epoch milliseconds.
     * Supports formats: 2024-01-15T08:30:00Z, 2024-01-15T08:30:00+08:00
     * Returns 0 if parsing fails.
     */
    private fun parseIso8601(timeStr: String): Long {
        if (timeStr.isBlank()) return 0L
        return try {
            // Use java.time on API 26+ (our minSdk is 29)
            val instant = java.time.Instant.parse(timeStr)
            instant.toEpochMilli()
        } catch (_: Exception) {
            try {
                // Fallback: try SimpleDateFormat for non-standard formats
                val sdf = java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", java.util.Locale.US)
                sdf.timeZone = java.util.TimeZone.getTimeZone("UTC")
                sdf.parse(timeStr)?.time ?: 0L
            } catch (_: Exception) {
                0L
            }
        }
    }
}
