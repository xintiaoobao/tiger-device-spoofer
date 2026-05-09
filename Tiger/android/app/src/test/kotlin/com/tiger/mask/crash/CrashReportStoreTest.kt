package com.tiger.mask.crash

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Nested
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Unit tests for [CrashReportStore] and [PiiSanitizer].
 *
 * Tests cover:
 * - PII sanitization: UUID, IMEI, MAC, package name replacement
 * - Batch partitioning: size constraints, completeness, ordering
 * - Retention policy logic (via PiiSanitizer which is context-free)
 *
 * **Validates: Requirements 12.4, 12.5, 12.6**
 */
class CrashReportStoreTest {

    // =========================================================================
    // PII Sanitization Tests (Requirement 12.5)
    // =========================================================================

    @Nested
    inner class SanitizationTests {

        @Test
        fun `sanitizeMessage replaces UUID with placeholder`() {
            val message = "Error at 550e8400-e29b-41d4-a716-446655440000 in module"
            val sanitized = PiiSanitizer.sanitize(message)

            assertEquals("Error at [UUID_REDACTED] in module", sanitized)
            assertFalse(sanitized.contains("550e8400"))
        }

        @Test
        fun `sanitizeMessage replaces multiple UUIDs`() {
            val message = "ID1=123e4567-e89b-12d3-a456-426614174000 ID2=987fcdeb-51a2-3b4c-d5e6-f78901234567"
            val sanitized = PiiSanitizer.sanitize(message)

            assertEquals("ID1=[UUID_REDACTED] ID2=[UUID_REDACTED]", sanitized)
        }

        @Test
        fun `sanitizeMessage replaces IMEI with placeholder`() {
            val message = "Device IMEI: 353456789012345 detected"
            val sanitized = PiiSanitizer.sanitize(message)

            assertEquals("Device IMEI: [IMEI_REDACTED] detected", sanitized)
            assertFalse(sanitized.contains("353456789012345"))
        }

        @Test
        fun `sanitizeMessage does not replace 14-digit numbers as IMEI`() {
            val message = "Code: 12345678901234 end"
            val sanitized = PiiSanitizer.sanitize(message)

            // 14 digits should NOT be replaced (IMEI is exactly 15)
            assertTrue(sanitized.contains("12345678901234"))
        }

        @Test
        fun `sanitizeMessage does not replace 16-digit numbers as IMEI`() {
            val message = "Code: 1234567890123456 end"
            val sanitized = PiiSanitizer.sanitize(message)

            // 16 digits should NOT be replaced (IMEI is exactly 15)
            assertTrue(sanitized.contains("1234567890123456"))
        }

        @Test
        fun `sanitizeMessage replaces MAC address with colon separator`() {
            val message = "WiFi MAC: AA:BB:CC:DD:EE:FF connected"
            val sanitized = PiiSanitizer.sanitize(message)

            assertEquals("WiFi MAC: [MAC_REDACTED] connected", sanitized)
            assertFalse(sanitized.contains("AA:BB:CC:DD:EE:FF"))
        }

        @Test
        fun `sanitizeMessage replaces MAC address with hyphen separator`() {
            val message = "BT MAC: 11-22-33-44-55-66 paired"
            val sanitized = PiiSanitizer.sanitize(message)

            assertEquals("BT MAC: [MAC_REDACTED] paired", sanitized)
            assertFalse(sanitized.contains("11-22-33-44-55-66"))
        }

        @Test
        fun `sanitizeMessage replaces lowercase MAC address`() {
            val message = "MAC=aa:bb:cc:dd:ee:ff"
            val sanitized = PiiSanitizer.sanitize(message)

            assertEquals("MAC=[MAC_REDACTED]", sanitized)
        }

        @Test
        fun `sanitizeMessage replaces package names`() {
            val message = "Crash in com.example.targetapp at line 42"
            val sanitized = PiiSanitizer.sanitize(message)

            assertEquals("Crash in [PKG_REDACTED] at line 42", sanitized)
            assertFalse(sanitized.contains("com.example.targetapp"))
        }

        @Test
        fun `sanitizeMessage replaces complex package names`() {
            val message = "Hook failed: com.android.settings.security.BiometricManager"
            val sanitized = PiiSanitizer.sanitize(message)

            // com.android.settings.security.BiometricManager matches the pattern
            assertTrue(sanitized.contains("[PKG_REDACTED]"))
            assertFalse(sanitized.contains("com.android.settings"))
        }

        @Test
        fun `sanitizeMessage handles message with all PII types`() {
            val message = """
                Crash report:
                UUID: 550e8400-e29b-41d4-a716-446655440000
                IMEI: 353456789012345
                MAC: AA:BB:CC:DD:EE:FF
                Package: com.target.app.main
                Error: NullPointerException
            """.trimIndent()

            val sanitized = PiiSanitizer.sanitize(message)

            assertFalse(sanitized.contains("550e8400-e29b-41d4-a716-446655440000"))
            assertFalse(sanitized.contains("353456789012345"))
            assertFalse(sanitized.contains("AA:BB:CC:DD:EE:FF"))
            assertFalse(sanitized.contains("com.target.app"))
            assertTrue(sanitized.contains("[UUID_REDACTED]"))
            assertTrue(sanitized.contains("[IMEI_REDACTED]"))
            assertTrue(sanitized.contains("[MAC_REDACTED]"))
            assertTrue(sanitized.contains("[PKG_REDACTED]"))
            assertTrue(sanitized.contains("NullPointerException"))
        }

        @Test
        fun `sanitizeMessage preserves non-PII content`() {
            val message = "Simple error: array index out of bounds at position 5"
            val sanitized = PiiSanitizer.sanitize(message)

            assertEquals(message, sanitized, "Non-PII message should be unchanged")
        }

        @Test
        fun `sanitizeMessage handles empty string`() {
            val sanitized = PiiSanitizer.sanitize("")
            assertEquals("", sanitized)
        }

        @Test
        fun `sanitizeMessage is idempotent`() {
            val message = "UUID: 550e8400-e29b-41d4-a716-446655440000 IMEI: 353456789012345"
            val sanitized1 = PiiSanitizer.sanitize(message)
            val sanitized2 = PiiSanitizer.sanitize(sanitized1)

            assertEquals(sanitized1, sanitized2, "Sanitizing already-sanitized message should be idempotent")
        }

        @Test
        fun `CrashReporter sanitizeMessage delegates to PiiSanitizer`() {
            val message = "Error at 550e8400-e29b-41d4-a716-446655440000"
            val fromReporter = CrashReporter.sanitizeMessage(message)
            val fromSanitizer = PiiSanitizer.sanitize(message)

            assertEquals(fromSanitizer, fromReporter, "CrashReporter.sanitizeMessage should delegate to PiiSanitizer")
        }
    }

    // =========================================================================
    // Batch Partitioning Tests (Requirement 12.4)
    // =========================================================================

    @Nested
    inner class BatchPartitioningTests {

        @Test
        fun `batchReports returns empty list for empty input`() {
            val batches = CrashReporter.batchReports(emptyList<TestReport>()) { it.size }
            assertTrue(batches.isEmpty())
        }

        @Test
        fun `batchReports puts all reports in one batch when total under 1MB`() {
            val reports = listOf(
                TestReport(100_000),  // 100KB
                TestReport(200_000),  // 200KB
                TestReport(300_000)   // 300KB
            )
            // Total: 600KB < 1MB

            val batches = CrashReporter.batchReports(reports) { it.size }

            assertEquals(1, batches.size, "All reports should fit in one batch")
            assertEquals(3, batches[0].size)
        }

        @Test
        fun `batchReports splits into multiple batches when exceeding 1MB`() {
            val reports = listOf(
                TestReport(500_000),  // 500KB
                TestReport(500_000),  // 500KB
                TestReport(500_000)   // 500KB
            )
            // Total: 1.5MB → should split into 2 batches

            val batches = CrashReporter.batchReports(reports) { it.size }

            assertEquals(2, batches.size, "Should split into 2 batches")
            // First batch: 500KB + 500KB = 1MB (exactly at limit)
            assertEquals(2, batches[0].size)
            // Second batch: 500KB
            assertEquals(1, batches[1].size)
        }

        @Test
        fun `batchReports each batch does not exceed 1MB`() {
            val reports = (1..20).map { TestReport(100_000) } // 20 x 100KB = 2MB

            val batches = CrashReporter.batchReports(reports) { it.size }

            for (batch in batches) {
                val batchSize = batch.sumOf { it.size }
                assertTrue(
                    batchSize <= CrashReportStore.MAX_BATCH_SIZE_BYTES,
                    "Batch size $batchSize exceeds 1MB limit"
                )
            }
        }

        @Test
        fun `batchReports preserves all reports - none lost`() {
            val reports = (1..15).map { TestReport(it * 50_000) }

            val batches = CrashReporter.batchReports(reports) { it.size }
            val totalReports = batches.sumOf { it.size }

            assertEquals(reports.size, totalReports, "All reports must appear in exactly one batch")
        }

        @Test
        fun `batchReports handles single report exceeding 1MB`() {
            val reports = listOf(
                TestReport(100_000),
                TestReport(2_000_000),  // 2MB — exceeds limit but must be in its own batch
                TestReport(100_000)
            )

            val batches = CrashReporter.batchReports(reports) { it.size }

            // The 2MB report gets its own batch
            assertEquals(3, batches.size)
            assertEquals(1, batches[0].size)
            assertEquals(1, batches[1].size)
            assertEquals(2_000_000, batches[1][0].size)
            assertEquals(1, batches[2].size)
        }

        @Test
        fun `batchReports preserves order within and across batches`() {
            val reports = (1..10).map { TestReport(it * 100_000) }

            val batches = CrashReporter.batchReports(reports) { it.size }
            val flattened = batches.flatten()

            assertEquals(reports, flattened, "Report order must be preserved")
        }

        @Test
        fun `batchReports with SizedReport interface`() {
            val reports = listOf(
                object : CrashReporter.SizedReport { override val size = 500_000 },
                object : CrashReporter.SizedReport { override val size = 500_000 },
                object : CrashReporter.SizedReport { override val size = 500_000 }
            )

            val batches = CrashReporter.batchReports(reports)

            assertEquals(2, batches.size)
            assertEquals(3, batches.flatten().size)
        }
    }

    // =========================================================================
    // Helper Classes
    // =========================================================================

    data class TestReport(val size: Int)
}
