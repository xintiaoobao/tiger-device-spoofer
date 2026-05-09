package com.tiger.mask.location

import android.content.ContentResolver
import android.content.Context
import android.content.SharedPreferences
import org.junit.Before
import org.junit.Test
import org.mockito.kotlin.*
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Unit tests for [GpxReplayEngine].
 *
 * Tests GPX parsing, haversine distance/bearing calculations,
 * interpolation, speed presets, and path loading.
 *
 * **Validates: Requirements 6.6**
 */
class GpxReplayEngineTest {

    private lateinit var context: Context
    private lateinit var prefs: SharedPreferences
    private lateinit var prefsEditor: SharedPreferences.Editor
    private lateinit var contentResolver: ContentResolver
    private lateinit var engine: GpxReplayEngine

    @Before
    fun setup() {
        context = mock()
        prefs = mock()
        prefsEditor = mock()
        contentResolver = mock()

        whenever(context.getSharedPreferences(eq("tiger_location"), any())).thenReturn(prefs)
        whenever(prefs.edit()).thenReturn(prefsEditor)
        whenever(prefsEditor.putFloat(any(), any())).thenReturn(prefsEditor)
        whenever(prefsEditor.putBoolean(any(), any())).thenReturn(prefsEditor)
        whenever(context.contentResolver).thenReturn(contentResolver)

        engine = GpxReplayEngine(context)
    }

    // ========================================================================
    // GPX Parsing Tests
    // ========================================================================

    @Test
    fun `parseGpx extracts waypoints correctly`() {
        val gpx = """
            <?xml version="1.0" encoding="UTF-8"?>
            <gpx version="1.1">
              <wpt lat="39.9042" lon="116.4074">
                <ele>50.0</ele>
                <time>2024-01-15T08:00:00Z</time>
              </wpt>
              <wpt lat="31.2304" lon="121.4737">
                <ele>4.0</ele>
              </wpt>
            </gpx>
        """.trimIndent()

        val data = engine.parseGpx(gpx)
        assertEquals(2, data.waypoints.size)
        assertEquals(39.9042, data.waypoints[0].latitude, 0.0001)
        assertEquals(116.4074, data.waypoints[0].longitude, 0.0001)
        assertEquals(50.0, data.waypoints[0].elevation, 0.01)
        assertTrue(data.waypoints[0].timestamp > 0)
        assertEquals(31.2304, data.waypoints[1].latitude, 0.0001)
        assertEquals(121.4737, data.waypoints[1].longitude, 0.0001)
    }

    @Test
    fun `parseGpx extracts track points from trk-trkseg-trkpt`() {
        val gpx = """
            <?xml version="1.0" encoding="UTF-8"?>
            <gpx version="1.1">
              <trk>
                <name>Test Track</name>
                <trkseg>
                  <trkpt lat="40.0" lon="116.0">
                    <ele>100.0</ele>
                    <time>2024-01-15T08:00:00Z</time>
                  </trkpt>
                  <trkpt lat="40.001" lon="116.001">
                    <ele>101.0</ele>
                    <time>2024-01-15T08:01:00Z</time>
                  </trkpt>
                  <trkpt lat="40.002" lon="116.002">
                    <ele>102.0</ele>
                    <time>2024-01-15T08:02:00Z</time>
                  </trkpt>
                </trkseg>
              </trk>
            </gpx>
        """.trimIndent()

        val data = engine.parseGpx(gpx)
        assertEquals(1, data.tracks.size)
        assertEquals(3, data.tracks[0].size)
        assertEquals(40.0, data.tracks[0][0].latitude, 0.0001)
        assertEquals(40.002, data.tracks[0][2].latitude, 0.0001)
        assertEquals(102.0, data.tracks[0][2].elevation, 0.01)
    }

    @Test
    fun `parseGpx extracts route points from rte-rtept`() {
        val gpx = """
            <?xml version="1.0" encoding="UTF-8"?>
            <gpx version="1.1">
              <rte>
                <name>Test Route</name>
                <rtept lat="30.0" lon="120.0">
                  <ele>5.0</ele>
                </rtept>
                <rtept lat="30.01" lon="120.01">
                  <ele>6.0</ele>
                </rtept>
              </rte>
            </gpx>
        """.trimIndent()

        val data = engine.parseGpx(gpx)
        assertEquals(1, data.routes.size)
        assertEquals(2, data.routes[0].size)
        assertEquals(30.0, data.routes[0][0].latitude, 0.0001)
        assertEquals(120.0, data.routes[0][0].longitude, 0.0001)
    }

    @Test
    fun `parseGpx handles multiple track segments`() {
        val gpx = """
            <?xml version="1.0" encoding="UTF-8"?>
            <gpx version="1.1">
              <trk>
                <trkseg>
                  <trkpt lat="40.0" lon="116.0"><ele>100</ele></trkpt>
                  <trkpt lat="40.001" lon="116.001"><ele>101</ele></trkpt>
                </trkseg>
                <trkseg>
                  <trkpt lat="40.01" lon="116.01"><ele>110</ele></trkpt>
                  <trkpt lat="40.011" lon="116.011"><ele>111</ele></trkpt>
                </trkseg>
              </trk>
            </gpx>
        """.trimIndent()

        val data = engine.parseGpx(gpx)
        assertEquals(1, data.tracks.size)
        // Segments are flattened into one track
        assertEquals(4, data.tracks[0].size)
    }

    @Test
    fun `parseGpx handles empty GPX`() {
        val gpx = """
            <?xml version="1.0" encoding="UTF-8"?>
            <gpx version="1.1">
            </gpx>
        """.trimIndent()

        val data = engine.parseGpx(gpx)
        assertTrue(data.waypoints.isEmpty())
        assertTrue(data.tracks.isEmpty())
        assertTrue(data.routes.isEmpty())
    }

    @Test
    fun `allPointsOrdered returns tracks first then routes then waypoints`() {
        val gpx = """
            <?xml version="1.0" encoding="UTF-8"?>
            <gpx version="1.1">
              <wpt lat="1.0" lon="1.0"></wpt>
              <rte>
                <rtept lat="3.0" lon="3.0"></rtept>
                <rtept lat="4.0" lon="4.0"></rtept>
              </rte>
              <trk>
                <trkseg>
                  <trkpt lat="5.0" lon="5.0"></trkpt>
                  <trkpt lat="6.0" lon="6.0"></trkpt>
                </trkseg>
              </trk>
            </gpx>
        """.trimIndent()

        val data = engine.parseGpx(gpx)
        val ordered = data.allPointsOrdered()
        // Tracks first
        assertEquals(5.0, ordered[0].latitude, 0.0001)
        assertEquals(6.0, ordered[1].latitude, 0.0001)
        // Then routes
        assertEquals(3.0, ordered[2].latitude, 0.0001)
        assertEquals(4.0, ordered[3].latitude, 0.0001)
        // Waypoints not included when tracks/routes exist
        assertEquals(4, ordered.size)
    }

    @Test
    fun `allPointsOrdered falls back to waypoints when no tracks or routes`() {
        val gpx = """
            <?xml version="1.0" encoding="UTF-8"?>
            <gpx version="1.1">
              <wpt lat="1.0" lon="1.0"></wpt>
              <wpt lat="2.0" lon="2.0"></wpt>
            </gpx>
        """.trimIndent()

        val data = engine.parseGpx(gpx)
        val ordered = data.allPointsOrdered()
        assertEquals(2, ordered.size)
        assertEquals(1.0, ordered[0].latitude, 0.0001)
        assertEquals(2.0, ordered[1].latitude, 0.0001)
    }

    // ========================================================================
    // Haversine Distance Tests
    // ========================================================================

    @Test
    fun `haversineDistance returns 0 for same point`() {
        val d = GpxReplayEngine.haversineDistance(40.0, 116.0, 40.0, 116.0)
        assertEquals(0.0, d, 0.001)
    }

    @Test
    fun `haversineDistance calculates known distance correctly`() {
        // Beijing (39.9042, 116.4074) to Shanghai (31.2304, 121.4737)
        // Known distance ~1068 km
        val d = GpxReplayEngine.haversineDistance(39.9042, 116.4074, 31.2304, 121.4737)
        assertTrue(d > 1_050_000 && d < 1_090_000, "Distance should be ~1068km, got ${d / 1000}km")
    }

    @Test
    fun `haversineDistance for short distance is accurate`() {
        // ~111m for 0.001 degree latitude at equator
        val d = GpxReplayEngine.haversineDistance(0.0, 0.0, 0.001, 0.0)
        assertTrue(d > 100 && d < 120, "Distance should be ~111m, got ${d}m")
    }

    // ========================================================================
    // Bearing Tests
    // ========================================================================

    @Test
    fun `calculateBearing north is approximately 0 degrees`() {
        val bearing = GpxReplayEngine.calculateBearing(40.0, 116.0, 41.0, 116.0)
        assertTrue(bearing < 1.0 || bearing > 359.0, "North bearing should be ~0, got $bearing")
    }

    @Test
    fun `calculateBearing east is approximately 90 degrees`() {
        val bearing = GpxReplayEngine.calculateBearing(0.0, 116.0, 0.0, 117.0)
        assertTrue(bearing > 89.0 && bearing < 91.0, "East bearing should be ~90, got $bearing")
    }

    @Test
    fun `calculateBearing south is approximately 180 degrees`() {
        val bearing = GpxReplayEngine.calculateBearing(41.0, 116.0, 40.0, 116.0)
        assertTrue(bearing > 179.0 && bearing < 181.0, "South bearing should be ~180, got $bearing")
    }

    @Test
    fun `calculateBearing west is approximately 270 degrees`() {
        val bearing = GpxReplayEngine.calculateBearing(0.0, 117.0, 0.0, 116.0)
        assertTrue(bearing > 269.0 && bearing < 271.0, "West bearing should be ~270, got $bearing")
    }

    // ========================================================================
    // Interpolation Tests
    // ========================================================================

    @Test
    fun `interpolate at fraction 0 returns first point`() {
        val p1 = GpxReplayEngine.GpxPoint(40.0, 116.0, 100.0, 1000L)
        val p2 = GpxReplayEngine.GpxPoint(41.0, 117.0, 200.0, 2000L)
        val result = GpxReplayEngine.interpolate(p1, p2, 0.0)
        assertEquals(40.0, result.latitude, 0.0001)
        assertEquals(116.0, result.longitude, 0.0001)
        assertEquals(100.0, result.elevation, 0.01)
        assertEquals(1000L, result.timestamp)
    }

    @Test
    fun `interpolate at fraction 1 returns second point`() {
        val p1 = GpxReplayEngine.GpxPoint(40.0, 116.0, 100.0, 1000L)
        val p2 = GpxReplayEngine.GpxPoint(41.0, 117.0, 200.0, 2000L)
        val result = GpxReplayEngine.interpolate(p1, p2, 1.0)
        assertEquals(41.0, result.latitude, 0.0001)
        assertEquals(117.0, result.longitude, 0.0001)
        assertEquals(200.0, result.elevation, 0.01)
        assertEquals(2000L, result.timestamp)
    }

    @Test
    fun `interpolate at fraction 0_5 returns midpoint`() {
        val p1 = GpxReplayEngine.GpxPoint(40.0, 116.0, 100.0, 1000L)
        val p2 = GpxReplayEngine.GpxPoint(42.0, 118.0, 200.0, 3000L)
        val result = GpxReplayEngine.interpolate(p1, p2, 0.5)
        assertEquals(41.0, result.latitude, 0.0001)
        assertEquals(117.0, result.longitude, 0.0001)
        assertEquals(150.0, result.elevation, 0.01)
        assertEquals(2000L, result.timestamp)
    }

    @Test
    fun `interpolate clamps fraction above 1`() {
        val p1 = GpxReplayEngine.GpxPoint(40.0, 116.0, 100.0, 1000L)
        val p2 = GpxReplayEngine.GpxPoint(41.0, 117.0, 200.0, 2000L)
        val result = GpxReplayEngine.interpolate(p1, p2, 1.5)
        assertEquals(41.0, result.latitude, 0.0001)
        assertEquals(117.0, result.longitude, 0.0001)
    }

    @Test
    fun `interpolate clamps fraction below 0`() {
        val p1 = GpxReplayEngine.GpxPoint(40.0, 116.0, 100.0, 1000L)
        val p2 = GpxReplayEngine.GpxPoint(41.0, 117.0, 200.0, 2000L)
        val result = GpxReplayEngine.interpolate(p1, p2, -0.5)
        assertEquals(40.0, result.latitude, 0.0001)
        assertEquals(116.0, result.longitude, 0.0001)
    }

    // ========================================================================
    // Speed Preset Tests
    // ========================================================================

    @Test
    fun `setSpeed with WALKING preset sets 1_4 mps`() {
        engine.setSpeed(GpxReplayEngine.SpeedPreset.WALKING)
        assertEquals(1.4, engine.speedMetersPerSecond, 0.001)
    }

    @Test
    fun `setSpeed with CYCLING preset sets 5_5 mps`() {
        engine.setSpeed(GpxReplayEngine.SpeedPreset.CYCLING)
        assertEquals(5.5, engine.speedMetersPerSecond, 0.001)
    }

    @Test
    fun `setSpeed with DRIVING preset sets 13_9 mps`() {
        engine.setSpeed(GpxReplayEngine.SpeedPreset.DRIVING)
        assertEquals(13.9, engine.speedMetersPerSecond, 0.001)
    }

    @Test
    fun `setSpeed custom clamps to valid range`() {
        engine.setSpeed(0.01)
        assertEquals(0.1, engine.speedMetersPerSecond, 0.001)

        engine.setSpeed(200.0)
        assertEquals(100.0, engine.speedMetersPerSecond, 0.001)

        engine.setSpeed(7.5)
        assertEquals(7.5, engine.speedMetersPerSecond, 0.001)
    }

    // ========================================================================
    // Load and State Tests
    // ========================================================================

    @Test
    fun `loadGpx returns null for single point`() {
        val gpx = """
            <?xml version="1.0" encoding="UTF-8"?>
            <gpx version="1.1">
              <wpt lat="40.0" lon="116.0"></wpt>
            </gpx>
        """.trimIndent()

        val result = engine.loadGpx(gpx)
        assertNull(result)
    }

    @Test
    fun `loadGpx returns data for valid track with 2+ points`() {
        val gpx = """
            <?xml version="1.0" encoding="UTF-8"?>
            <gpx version="1.1">
              <trk>
                <trkseg>
                  <trkpt lat="40.0" lon="116.0"></trkpt>
                  <trkpt lat="40.001" lon="116.001"></trkpt>
                </trkseg>
              </trk>
            </gpx>
        """.trimIndent()

        val result = engine.loadGpx(gpx)
        assertNotNull(result)
        assertEquals(GpxReplayEngine.ReplayState.IDLE, engine.currentState)
    }

    @Test
    fun `loadPoints returns false for less than 2 points`() {
        val result = engine.loadPoints(listOf(GpxReplayEngine.GpxPoint(40.0, 116.0)))
        assertEquals(false, result)
    }

    @Test
    fun `loadPoints returns true for 2+ points`() {
        val points = listOf(
            GpxReplayEngine.GpxPoint(40.0, 116.0),
            GpxReplayEngine.GpxPoint(40.001, 116.001)
        )
        val result = engine.loadPoints(points)
        assertEquals(true, result)
    }

    @Test
    fun `initial state is IDLE`() {
        assertEquals(GpxReplayEngine.ReplayState.IDLE, engine.currentState)
    }

    @Test
    fun `setUpdateInterval clamps to valid range`() {
        engine.setUpdateInterval(50)
        assertEquals(100L, engine.updateIntervalMs)

        engine.setUpdateInterval(20000)
        assertEquals(10000L, engine.updateIntervalMs)

        engine.setUpdateInterval(500)
        assertEquals(500L, engine.updateIntervalMs)
    }

    // ========================================================================
    // GPX with mixed content
    // ========================================================================

    @Test
    fun `parseGpx handles GPX with all element types`() {
        val gpx = """
            <?xml version="1.0" encoding="UTF-8"?>
            <gpx version="1.1" creator="Tiger">
              <metadata>
                <name>Test</name>
              </metadata>
              <wpt lat="39.0" lon="116.0">
                <ele>50</ele>
                <name>Start</name>
              </wpt>
              <trk>
                <name>Track 1</name>
                <trkseg>
                  <trkpt lat="40.0" lon="116.0">
                    <ele>100</ele>
                    <time>2024-01-15T08:00:00Z</time>
                  </trkpt>
                  <trkpt lat="40.001" lon="116.001">
                    <ele>101</ele>
                    <time>2024-01-15T08:01:00Z</time>
                  </trkpt>
                </trkseg>
              </trk>
              <rte>
                <name>Route 1</name>
                <rtept lat="30.0" lon="120.0">
                  <ele>5</ele>
                </rtept>
                <rtept lat="30.01" lon="120.01">
                  <ele>6</ele>
                </rtept>
              </rte>
            </gpx>
        """.trimIndent()

        val data = engine.parseGpx(gpx)
        assertEquals(1, data.waypoints.size)
        assertEquals(1, data.tracks.size)
        assertEquals(2, data.tracks[0].size)
        assertEquals(1, data.routes.size)
        assertEquals(2, data.routes[0].size)
    }
}
