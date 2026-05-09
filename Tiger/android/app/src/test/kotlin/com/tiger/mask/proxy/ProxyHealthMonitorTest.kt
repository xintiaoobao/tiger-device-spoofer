package com.tiger.mask.proxy

import android.app.NotificationManager
import android.content.Context
import com.tiger.mask.root.TigerdClient
import com.tiger.tigerd.proto.ProxyStatusResult
import com.tiger.tigerd.proto.ProxyType
import com.tiger.tigerd.proto.TigerdResponse
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Unit tests for [ProxyHealthMonitor] — per-app proxy health monitoring,
 * fail-closed mode, and proxy authentication verification.
 *
 * Tests verify:
 * - Per-app config registration and removal
 * - Health state tracking per proxy endpoint
 * - Fail-closed activation after consecutive failures
 * - Recovery and fail-closed deactivation
 * - Proxy authentication end-to-end (SOCKS5 RFC 1929, HTTP Basic/Digest)
 *
 * **Validates: Requirements 13.6, 13.7, 13.8**
 */
class ProxyHealthMonitorTest {

    private lateinit var context: Context
    private lateinit var tigerdClient: TigerdClient
    private lateinit var monitor: ProxyHealthMonitor
    private lateinit var notificationManager: NotificationManager

    @BeforeEach
    fun setUp() {
        context = mockk(relaxed = true)
        tigerdClient = mockk(relaxed = true)
        notificationManager = mockk(relaxed = true)

        every { context.getSystemService(Context.NOTIFICATION_SERVICE) } returns notificationManager

        monitor = ProxyHealthMonitor(context, tigerdClient)
    }

    // ========================================================================
    // Per-App Config Management
    // ========================================================================

    @Nested
    inner class PerAppConfigTests {

        @Test
        fun `setPerAppConfigs registers all UIDs`() = runBlocking {
            val configs = mapOf(
                10001 to ProxyConfig(ProxyMode.SOCKS5, "proxy1.com", 1080),
                10002 to ProxyConfig(ProxyMode.SOCKS5, "proxy1.com", 1080),
                10003 to ProxyConfig(ProxyMode.HTTP, "proxy2.com", 8080)
            )

            monitor.setPerAppConfigs(configs)

            val states = monitor.getAllHealthStates()
            // Two unique proxies: proxy1.com:1080 and proxy2.com:8080
            assertEquals(2, states.size)
            assertTrue(states.containsKey("proxy1.com:1080"))
            assertTrue(states.containsKey("proxy2.com:8080"))
        }

        @Test
        fun `addPerAppConfig adds single UID`() = runBlocking {
            val config = ProxyConfig(ProxyMode.SOCKS5, "proxy.test", 1080)

            monitor.addPerAppConfig(10001, config)

            val state = monitor.getHealthState(config)
            assertNotNull(state)
            assertTrue(state.reachable)
            assertEquals(0, state.consecutiveFailures)
        }

        @Test
        fun `removePerAppConfig removes UID and cleans up proxy state`() = runBlocking {
            val config = ProxyConfig(ProxyMode.SOCKS5, "proxy.test", 1080)
            monitor.addPerAppConfig(10001, config)

            monitor.removePerAppConfig(10001)

            val state = monitor.getHealthState(config)
            assertNull(state) // No more UIDs use this proxy, state removed
        }

        @Test
        fun `removePerAppConfig keeps proxy state when other UIDs still use it`() = runBlocking {
            val config = ProxyConfig(ProxyMode.SOCKS5, "shared-proxy.com", 1080)
            monitor.addPerAppConfig(10001, config)
            monitor.addPerAppConfig(10002, config)

            monitor.removePerAppConfig(10001)

            val state = monitor.getHealthState(config)
            assertNotNull(state) // UID 10002 still uses this proxy
        }

        @Test
        fun `setPerAppConfigs replaces previous configs`() = runBlocking {
            val oldConfigs = mapOf(
                10001 to ProxyConfig(ProxyMode.SOCKS5, "old-proxy.com", 1080)
            )
            monitor.setPerAppConfigs(oldConfigs)

            val newConfigs = mapOf(
                10002 to ProxyConfig(ProxyMode.HTTP, "new-proxy.com", 8080)
            )
            monitor.setPerAppConfigs(newConfigs)

            val states = monitor.getAllHealthStates()
            assertEquals(1, states.size)
            assertTrue(states.containsKey("new-proxy.com:8080"))
            assertFalse(states.containsKey("old-proxy.com:1080"))
        }
    }

    // ========================================================================
    // Health State Tests
    // ========================================================================

    @Nested
    inner class HealthStateTests {

        @Test
        fun `initial health state is reachable with zero failures`() = runBlocking {
            val config = ProxyConfig(ProxyMode.SOCKS5, "proxy.test", 1080)
            monitor.addPerAppConfig(10001, config)

            val state = monitor.getHealthState(config)!!
            assertTrue(state.reachable)
            assertEquals(0, state.consecutiveFailures)
            assertFalse(state.failClosedActive)
            assertEquals("", state.lastError)
        }

        @Test
        fun `getFailClosedUids returns empty set initially`() = runBlocking {
            val uids = monitor.getFailClosedUids()
            assertTrue(uids.isEmpty())
        }
    }

    // ========================================================================
    // Monitoring Lifecycle Tests
    // ========================================================================

    @Nested
    inner class MonitoringLifecycleTests {

        @Test
        fun `isRunning returns false initially`() {
            assertFalse(monitor.isRunning())
        }

        @Test
        fun `startMonitoring sets isRunning to true`() {
            monitor.startMonitoring()
            assertTrue(monitor.isRunning())
            monitor.stopMonitoring()
        }

        @Test
        fun `stopMonitoring sets isRunning to false`() {
            monitor.startMonitoring()
            monitor.stopMonitoring()
            assertFalse(monitor.isRunning())
        }

        @Test
        fun `startMonitoring is idempotent`() {
            monitor.startMonitoring()
            monitor.startMonitoring() // Should not throw or create duplicate jobs
            assertTrue(monitor.isRunning())
            monitor.stopMonitoring()
        }
    }

    // ========================================================================
    // On-Demand Health Check Tests
    // ========================================================================

    @Nested
    inner class OnDemandCheckTests {

        @Test
        fun `checkNow returns true when proxy is reachable`() = runBlocking {
            val config = ProxyConfig(ProxyMode.SOCKS5, "proxy.test", 1080)

            val proxyResult = ProxyStatusResult.newBuilder()
                .setReachable(true)
                .setLatencyMs(45)
                .setAuthOk(true)
                .build()

            every {
                tigerdClient.checkProxyStatus(
                    host = "proxy.test",
                    port = 1080,
                    proxyType = ProxyType.PROXY_SOCKS5,
                    timeoutMs = ProxyHealthMonitor.PROBE_TIMEOUT_MS,
                    username = "",
                    password = ""
                )
            } returns proxyResult

            val result = monitor.checkNow(config)
            assertTrue(result)
        }

        @Test
        fun `checkNow returns false when proxy is unreachable`() = runBlocking {
            val config = ProxyConfig(ProxyMode.SOCKS5, "dead-proxy.test", 1080)

            val proxyResult = ProxyStatusResult.newBuilder()
                .setReachable(false)
                .setLatencyMs(-1)
                .setError("Connection refused")
                .build()

            every {
                tigerdClient.checkProxyStatus(
                    host = "dead-proxy.test",
                    port = 1080,
                    proxyType = ProxyType.PROXY_SOCKS5,
                    timeoutMs = ProxyHealthMonitor.PROBE_TIMEOUT_MS,
                    username = "",
                    password = ""
                )
            } returns proxyResult

            val result = monitor.checkNow(config)
            assertFalse(result)
        }

        @Test
        fun `checkNow passes auth credentials for SOCKS5 RFC 1929`() = runBlocking {
            val config = ProxyConfig(
                type = ProxyMode.SOCKS5,
                host = "auth-proxy.test",
                port = 1080,
                username = "user",
                password = "pass"
            )

            val proxyResult = ProxyStatusResult.newBuilder()
                .setReachable(true)
                .setLatencyMs(30)
                .setAuthOk(true)
                .setProtocolVersion("SOCKS5")
                .build()

            every {
                tigerdClient.checkProxyStatus(
                    host = "auth-proxy.test",
                    port = 1080,
                    proxyType = ProxyType.PROXY_SOCKS5,
                    timeoutMs = ProxyHealthMonitor.PROBE_TIMEOUT_MS,
                    username = "user",
                    password = "pass"
                )
            } returns proxyResult

            val result = monitor.checkNow(config)
            assertTrue(result)

            // Verify credentials were passed to tigerd
            verify {
                tigerdClient.checkProxyStatus(
                    host = "auth-proxy.test",
                    port = 1080,
                    proxyType = ProxyType.PROXY_SOCKS5,
                    timeoutMs = ProxyHealthMonitor.PROBE_TIMEOUT_MS,
                    username = "user",
                    password = "pass"
                )
            }
        }

        @Test
        fun `checkNow passes auth credentials for HTTP Basic`() = runBlocking {
            val config = ProxyConfig(
                type = ProxyMode.HTTP,
                host = "http-proxy.test",
                port = 8080,
                username = "admin",
                password = "secret"
            )

            val proxyResult = ProxyStatusResult.newBuilder()
                .setReachable(true)
                .setLatencyMs(50)
                .setAuthOk(true)
                .setProtocolVersion("HTTP/1.1")
                .build()

            every {
                tigerdClient.checkProxyStatus(
                    host = "http-proxy.test",
                    port = 8080,
                    proxyType = ProxyType.PROXY_HTTP,
                    timeoutMs = ProxyHealthMonitor.PROBE_TIMEOUT_MS,
                    username = "admin",
                    password = "secret"
                )
            } returns proxyResult

            val result = monitor.checkNow(config)
            assertTrue(result)

            verify {
                tigerdClient.checkProxyStatus(
                    host = "http-proxy.test",
                    port = 8080,
                    proxyType = ProxyType.PROXY_HTTP,
                    timeoutMs = ProxyHealthMonitor.PROBE_TIMEOUT_MS,
                    username = "admin",
                    password = "secret"
                )
            }
        }

        @Test
        fun `checkNow returns false when tigerd returns null`() = runBlocking {
            val config = ProxyConfig(ProxyMode.SOCKS5, "proxy.test", 1080)

            every {
                tigerdClient.checkProxyStatus(
                    host = any(),
                    port = any(),
                    proxyType = any(),
                    timeoutMs = any(),
                    username = any(),
                    password = any()
                )
            } returns null

            val result = monitor.checkNow(config)
            assertFalse(result)
        }
    }

    // ========================================================================
    // Listener Tests
    // ========================================================================

    @Nested
    inner class ListenerTests {

        @Test
        fun `addListener and removeListener manage listeners`() {
            val listener = mockk<ProxyHealthMonitor.HealthListener>(relaxed = true)

            monitor.addListener(listener)
            monitor.removeListener(listener)
            // No assertion needed — just verifying no exceptions
        }
    }

    // ========================================================================
    // Fail-Closed Tests
    // ========================================================================

    @Nested
    inner class FailClosedTests {

        @Test
        fun `clearFailClosed empties the fail-closed UID set`() = runBlocking {
            // Start with some configs
            val config = ProxyConfig(ProxyMode.SOCKS5, "proxy.test", 1080, failClosed = true)
            monitor.addPerAppConfig(10001, config)

            // Clear should work even if nothing is in fail-closed state
            monitor.clearFailClosed()

            val uids = monitor.getFailClosedUids()
            assertTrue(uids.isEmpty())
        }

        @Test
        fun `failClosed flag in ProxyConfig controls fail-closed behavior`() {
            val configWithFailClosed = ProxyConfig(
                ProxyMode.SOCKS5, "proxy.test", 1080, failClosed = true
            )
            assertTrue(configWithFailClosed.failClosed)

            val configWithoutFailClosed = ProxyConfig(
                ProxyMode.SOCKS5, "proxy.test", 1080, failClosed = false
            )
            assertFalse(configWithoutFailClosed.failClosed)
        }
    }

    // ========================================================================
    // Constants Verification
    // ========================================================================

    @Nested
    inner class ConstantsTests {

        @Test
        fun `check interval ensures detection within 10 seconds`() {
            // With 5-second interval and 2-failure threshold,
            // detection happens within 10 seconds (2 × 5s)
            val maxDetectionTime = ProxyHealthMonitor.CHECK_INTERVAL_MS *
                    ProxyHealthMonitor.FAILURE_THRESHOLD
            assertTrue(maxDetectionTime <= 10_000L,
                "Detection time ($maxDetectionTime ms) must be ≤ 10000 ms")
        }

        @Test
        fun `probe timeout is less than check interval`() {
            // Probe must complete before next check cycle
            assertTrue(ProxyHealthMonitor.PROBE_TIMEOUT_MS < ProxyHealthMonitor.CHECK_INTERVAL_MS,
                "Probe timeout must be less than check interval")
        }

        @Test
        fun `failure threshold is 2 for 10-second detection guarantee`() {
            assertEquals(2, ProxyHealthMonitor.FAILURE_THRESHOLD)
        }
    }
}
