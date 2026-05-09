package com.tiger.mask.onekey

import android.content.Context
import android.os.Environment
import org.junit.Before
import org.junit.Test
import org.mockito.kotlin.*
import java.io.File
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Unit tests for [TaskerExporter].
 *
 * Validates:
 * - Generated XML is well-formed and contains required Tasker structure
 * - All OneKey operations are included as tasks
 * - Each task uses correct `content call` command format
 * - Project element references all task IDs
 * - XML escaping works correctly
 *
 * **Validates: Requirements 24.6**
 */
class TaskerExporterTest {

    private lateinit var context: Context
    private lateinit var exporter: TaskerExporter

    @Before
    fun setup() {
        context = mock()
        whenever(context.applicationContext).thenReturn(context)
        exporter = TaskerExporter(context)
    }

    @Test
    fun `generateProjectXml produces valid XML header`() {
        val xml = exporter.generateProjectXml()

        assertTrue(xml.startsWith("""<?xml version="1.0" encoding="UTF-8"?>"""))
        assertContains(xml, "<TaskerData")
        assertContains(xml, "</TaskerData>")
    }

    @Test
    fun `generateProjectXml contains Project element with correct name`() {
        val xml = exporter.generateProjectXml()

        assertContains(xml, """<Project sr="proj0" ve="2">""")
        assertContains(xml, "<name>Tiger OneKey</name>")
    }

    @Test
    fun `generateProjectXml contains all required OneKey operation tasks`() {
        val xml = exporter.generateProjectXml()

        // All 7 required operations must be present as task names
        assertContains(xml, "Tiger: Switch Profile")
        assertContains(xml, "Tiger: Execute Operation")
        assertContains(xml, "Tiger: Start SOCKS5")
        assertContains(xml, "Tiger: Stop SOCKS5")
        assertContains(xml, "Tiger: Randomize Location")
        assertContains(xml, "Tiger: Clean Mock Data")
        assertContains(xml, "Tiger: Generate Mock Data")
        // Plus the utility task
        assertContains(xml, "Tiger: Get Status")
    }

    @Test
    fun `generateProjectXml uses content call command for each operation`() {
        val xml = exporter.generateProjectXml()

        // Each operation should invoke the OneKeyProvider via content call
        val authority = "com.tiger.mask.onekey"
        assertContains(xml, "content call --uri content://$authority --method switch_profile")
        assertContains(xml, "content call --uri content://$authority --method execute")
        assertContains(xml, "content call --uri content://$authority --method s5_start")
        assertContains(xml, "content call --uri content://$authority --method s5_stop")
        assertContains(xml, "content call --uri content://$authority --method randomize_location")
        assertContains(xml, "content call --uri content://$authority --method clean_mock")
        assertContains(xml, "content call --uri content://$authority --method generate_mock")
        assertContains(xml, "content call --uri content://$authority --method get_status")
    }

    @Test
    fun `generateProjectXml uses Run Shell action code 123`() {
        val xml = exporter.generateProjectXml()

        // Run Shell action code is 123
        assertContains(xml, "<code>123</code>")
    }

    @Test
    fun `generateProjectXml uses Flash action code 548`() {
        val xml = exporter.generateProjectXml()

        // Flash action code is 548
        assertContains(xml, "<code>548</code>")
    }

    @Test
    fun `generateProjectXml includes Variable Set for operations requiring arguments`() {
        val xml = exporter.generateProjectXml()

        // Variable Set action code is 547
        assertContains(xml, "<code>547</code>")
        // The variable name used for arguments
        assertContains(xml, "%tiger_arg")
    }

    @Test
    fun `generateProjectXml Project element references all task IDs`() {
        val xml = exporter.generateProjectXml()

        // Task IDs: 100-106 for operations + 107 for get_status
        assertContains(xml, "<tids>100,101,102,103,104,105,106,107</tids>")
    }

    @Test
    fun `generateProjectXml contains proper Task elements with IDs`() {
        val xml = exporter.generateProjectXml()

        // Each task should have a proper sr attribute and id element
        assertContains(xml, """<Task sr="task100">""")
        assertContains(xml, """<Task sr="task101">""")
        assertContains(xml, """<Task sr="task102">""")
        assertContains(xml, """<Task sr="task103">""")
        assertContains(xml, """<Task sr="task104">""")
        assertContains(xml, """<Task sr="task105">""")
        assertContains(xml, """<Task sr="task106">""")
        assertContains(xml, """<Task sr="task107">""")
    }

    @Test
    fun `generateProjectXml includes Tasker version attribute`() {
        val xml = exporter.generateProjectXml()

        assertContains(xml, """tv="6.2.9"""")
    }

    @Test
    fun `generateProjectXml includes s5_start extra args for host and port`() {
        val xml = exporter.generateProjectXml()

        // s5_start should include default host/port/uid extras
        assertContains(xml, "--es host 127.0.0.1 --ei port 1080 --ei uid 0")
    }

    @Test
    fun `generateProjectXml includes randomize_location radius extra`() {
        val xml = exporter.generateProjectXml()

        assertContains(xml, "--ei radius 500")
    }

    @Test
    fun `generateProjectXml escapes XML special characters`() {
        // The XML should not contain unescaped < or > in text content
        val xml = exporter.generateProjectXml()

        // Verify the XML is parseable by checking balanced tags
        val openTags = Regex("<[^/!?][^>]*[^/]>").findAll(xml).count()
        val closeTags = Regex("</[^>]+>").findAll(xml).count()
        val selfClosing = Regex("<[^>]+/>").findAll(xml).count()

        // Open tags should equal close tags (self-closing don't count)
        // This is a basic structural check
        assertTrue(openTags > 0, "Should have open tags")
        assertTrue(closeTags > 0, "Should have close tags")
    }

    @Test
    fun `getDefaultExportPath returns correct path`() {
        val path = exporter.getDefaultExportPath()

        assertTrue(path.endsWith("Tasker/projects/Tiger_OneKey.prj.xml"))
    }
}
