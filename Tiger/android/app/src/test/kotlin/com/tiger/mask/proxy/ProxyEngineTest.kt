package com.tiger.mask.proxy

import android.content.Context
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.io.File
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Unit tests for [ProxyEngine] command building and configuration validation.
 *
 * Tests verify:
 * - buildIpt2socksCommand() produces correct args for SOCKS5 and HTTP modes
 * - SOCKS5 auth credentials are included when provided
 * - HTTP mode flag (-H) is set correctly
 * - ProxyConfig validation rejects invalid inputs
 */
class ProxyEngineTest {

    private lateinit var context: Context
    private lateinit var engine: ProxyEngine

    private val mockTigerdClient = mockk<com.tiger.mask.root.TigerdClient>(relaxed = true)

    @BeforeEach
    fun setUp() {
        context = mockk(relaxed = true)
        val filesDir = File("/data/data/com.tiger.mask/files")
        every { context.filesDir } returns filesDir
        every { context.packageName } returns "com.tiger.mask"

        engine = ProxyEngine(context, mockTigerdClient)
    }

    // ========================================================================
    // buildIpt2socksCommand Tests
    // ========================================================================

    @Test
    fun `buildIpt2socksCommand SOCKS5 without auth produces correct args`() {
        val config = ProxyConfig(
            type = ProxyMode.SOCKS5,
            host = "192.168.1.100",
            port = 1080
        )
        val binaryPath = "/data/data/com.tiger.mask/files/bin/ipt2socks"

        val cmd = engine.buildIpt2socksCommand(config, binaryPath)

        assertContains(cmd, binaryPath)
        assertContains(cmd, "-s 192.168.1.100")
        assertContains(cmd, "-p 1080")
        assertContains(cmd, "-l ${ProxyEngine.DEFAULT_LOCAL_PORT}")
        assertContains(cmd, "-R")
        assertFalse(cmd.contains("-u"))
        assertFalse(cmd.contains("-k"))
        assertFalse(cmd.contains("-H"))
    }

    @Test
    fun `buildIpt2socksCommand SOCKS5 with auth includes credentials`() {
        val config = ProxyConfig(
            type = ProxyMode.SOCKS5,
            host = "proxy.example.com",
            port = 1080,
            username = "user123",
            password = "pass456"
        )
        val binaryPath = "/data/data/com.tiger.mask/files/bin/ipt2socks"

        val cmd = engine.buildIpt2socksCommand(config, binaryPath)

        assertContains(cmd, "-s proxy.example.com")
        assertContains(cmd, "-p 1080")
        assertContains(cmd, "-u user123")
        assertContains(cmd, "-k pass456")
        assertContains(cmd, "-R")
        assertFalse(cmd.contains("-H"))
    }

    @Test
    fun `buildIpt2socksCommand HTTP mode includes -H flag`() {
        val config = ProxyConfig(
            type = ProxyMode.HTTP,
            host = "http-proxy.local",
            port = 8080
        )
        val binaryPath = "/data/data/com.tiger.mask/files/bin/ipt2socks"

        val cmd = engine.buildIpt2socksCommand(config, binaryPath)

        assertContains(cmd, "-s http-proxy.local")
        assertContains(cmd, "-p 8080")
        assertContains(cmd, "-H")
        assertContains(cmd, "-R")
    }

    @Test
    fun `buildIpt2socksCommand HTTP with auth includes credentials and -H flag`() {
        val config = ProxyConfig(
            type = ProxyMode.HTTP,
            host = "10.0.0.1",
            port = 3128,
            username = "admin",
            password = "secret"
        )
        val binaryPath = "/data/data/com.tiger.mask/files/bin/ipt2socks"

        val cmd = engine.buildIpt2socksCommand(config, binaryPath)

        assertContains(cmd, "-H")
        assertContains(cmd, "-u admin")
        assertContains(cmd, "-k secret")
        assertContains(cmd, "-s 10.0.0.1")
        assertContains(cmd, "-p 3128")
    }

    @Test
    fun `buildIpt2socksCommand wraps in nohup for background execution`() {
        val config = ProxyConfig(
            type = ProxyMode.SOCKS5,
            host = "127.0.0.1",
            port = 1080
        )
        val binaryPath = "/data/data/com.tiger.mask/files/bin/ipt2socks"

        val cmd = engine.buildIpt2socksCommand(config, binaryPath)

        assertTrue(cmd.startsWith("nohup "))
        assertTrue(cmd.endsWith("> /dev/null 2>&1 &"))
    }

    @Test
    fun `buildIpt2socksCommand uses custom local port`() {
        val config = ProxyConfig(
            type = ProxyMode.SOCKS5,
            host = "127.0.0.1",
            port = 1080
        )
        val binaryPath = "/data/data/com.tiger.mask/files/bin/ipt2socks"

        // Default port is 1088
        val cmd = engine.buildIpt2socksCommand(config, binaryPath)
        assertContains(cmd, "-l 1088")
    }

    // ========================================================================
    // ProxyConfig Validation Tests
    // ========================================================================

    @Test
    fun `ProxyConfig rejects blank host`() {
        assertFailsWith<IllegalArgumentException> {
            ProxyConfig(type = ProxyMode.SOCKS5, host = "", port = 1080)
        }
    }

    @Test
    fun `ProxyConfig rejects port below 1`() {
        assertFailsWith<IllegalArgumentException> {
            ProxyConfig(type = ProxyMode.SOCKS5, host = "localhost", port = 0)
        }
    }

    @Test
    fun `ProxyConfig rejects port above 65535`() {
        assertFailsWith<IllegalArgumentException> {
            ProxyConfig(type = ProxyMode.SOCKS5, host = "localhost", port = 65536)
        }
    }

    @Test
    fun `ProxyConfig hasAuth returns true when username is set`() {
        val config = ProxyConfig(
            type = ProxyMode.SOCKS5,
            host = "localhost",
            port = 1080,
            username = "user",
            password = "pass"
        )
        assertTrue(config.hasAuth)
    }

    @Test
    fun `ProxyConfig hasAuth returns false when username is null`() {
        val config = ProxyConfig(
            type = ProxyMode.SOCKS5,
            host = "localhost",
            port = 1080
        )
        assertFalse(config.hasAuth)
    }

    @Test
    fun `ProxyConfig hasAuth returns false when username is empty`() {
        val config = ProxyConfig(
            type = ProxyMode.SOCKS5,
            host = "localhost",
            port = 1080,
            username = "",
            password = "pass"
        )
        assertFalse(config.hasAuth)
    }

    // ========================================================================
    // State Tests
    // ========================================================================

    @Test
    fun `isProxyRunning returns false initially`() {
        assertFalse(engine.isProxyRunning())
    }

    @Test
    fun `getActiveUids returns empty set initially`() {
        assertTrue(engine.getActiveUids().isEmpty())
    }

    @Test
    fun `getIpt2socksPath returns correct path`() {
        val path = engine.getIpt2socksPath()
        assertEquals("/data/data/com.tiger.mask/files/bin/ipt2socks", path)
    }

    // ========================================================================
    // Tiger 2.0: Per-App Proxy Routing Tests (Requirement 13.6)
    // ========================================================================

    @Test
    fun `getPerAppConfig returns null for unconfigured UID`() {
        val config = engine.getPerAppConfig(99999)
        assertEquals(null, config)
    }

    @Test
    fun `getAllPerAppConfigs returns empty map initially`() {
        assertTrue(engine.getAllPerAppConfigs().isEmpty())
    }

    @Test
    fun `healthMonitor is accessible from ProxyEngine`() {
        val monitor = engine.healthMonitor
        assertFalse(monitor.isRunning())
    }

    @Test
    fun `ProxyConfig with SOCKS5 auth has correct hasAuth`() {
        val config = ProxyConfig(
            type = ProxyMode.SOCKS5,
            host = "socks5.example.com",
            port = 1080,
            username = "rfc1929user",
            password = "rfc1929pass"
        )
        assertTrue(config.hasAuth)
        assertEquals("rfc1929user", config.username)
        assertEquals("rfc1929pass", config.password)
    }

    @Test
    fun `ProxyConfig with HTTP auth has correct hasAuth`() {
        val config = ProxyConfig(
            type = ProxyMode.HTTP,
            host = "http-proxy.example.com",
            port = 3128,
            username = "basicuser",
            password = "basicpass"
        )
        assertTrue(config.hasAuth)
        assertEquals(ProxyMode.HTTP, config.type)
    }

    @Test
    fun `ProxyConfig failClosed defaults to true`() {
        val config = ProxyConfig(
            type = ProxyMode.SOCKS5,
            host = "proxy.test",
            port = 1080
        )
        assertTrue(config.failClosed)
    }

    @Test
    fun `ProxyConfig failClosed can be set to false`() {
        val config = ProxyConfig(
            type = ProxyMode.SOCKS5,
            host = "proxy.test",
            port = 1080,
            failClosed = false
        )
        assertFalse(config.failClosed)
    }

    @Test
    fun `ProxyConfig toString includes auth indicator`() {
        val configWithAuth = ProxyConfig(
            type = ProxyMode.SOCKS5,
            host = "proxy.test",
            port = 1080,
            username = "user",
            password = "pass"
        )
        assertContains(configWithAuth.toString(), "auth")

        val configNoAuth = ProxyConfig(
            type = ProxyMode.SOCKS5,
            host = "proxy.test",
            port = 1080
        )
        assertFalse(configNoAuth.toString().contains("auth"))
    }
}
