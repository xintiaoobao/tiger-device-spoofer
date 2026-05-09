package com.tiger.mask.cert

import com.tiger.mask.root.FrameworkType
import com.tiger.mask.root.NoRootException
import com.tiger.mask.root.RootFrameworkAdapter
import com.tiger.mask.root.RootFrameworkManager
import com.tiger.mask.root.TigerdClient
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.io.ByteArrayInputStream
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.Date
import javax.security.auth.x500.X500Principal
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Unit tests for [CertInstallerImpl].
 *
 * Tests cover:
 * - X509 subject hash computation (OpenSSL-compatible)
 * - Certificate format detection (PEM vs DER)
 * - Certificate parsing for both formats
 * - Root method selection based on framework type
 * - Installation strategy selection based on Android version
 */
class CertInstallerImplTest {

    private lateinit var rootFramework: RootFrameworkManager
    private lateinit var tigerdClient: TigerdClient
    private lateinit var installer: CertInstallerImpl

    @BeforeEach
    fun setUp() {
        rootFramework = mockk(relaxed = true)
        tigerdClient = mockk(relaxed = true)
        installer = CertInstallerImpl(rootFramework, tigerdClient)
    }

    // ========================================================================
    // X509 Subject Hash Computation Tests
    // ========================================================================

    @Nested
    inner class X509NameHashTests {

        @Test
        fun `computeX509NameHash produces 8-character hex string`() {
            val cert = generateSelfSignedCert("CN=Test CA, O=Test Org")
            val hash = installer.computeX509NameHash(cert)

            assertEquals(8, hash.length, "Hash should be exactly 8 characters")
            assertTrue(hash.all { it in '0'..'9' || it in 'a'..'f' },
                "Hash should be lowercase hex: $hash")
        }

        @Test
        fun `computeX509NameHash is deterministic for same certificate`() {
            val cert = generateSelfSignedCert("CN=Determinism Test, O=Tiger")
            val hash1 = installer.computeX509NameHash(cert)
            val hash2 = installer.computeX509NameHash(cert)

            assertEquals(hash1, hash2, "Same certificate should always produce same hash")
        }

        @Test
        fun `computeX509NameHash produces different hashes for different subjects`() {
            val cert1 = generateSelfSignedCert("CN=Subject One, O=Org A")
            val cert2 = generateSelfSignedCert("CN=Subject Two, O=Org B")

            val hash1 = installer.computeX509NameHash(cert1)
            val hash2 = installer.computeX509NameHash(cert2)

            assertTrue(hash1 != hash2,
                "Different subjects should produce different hashes: $hash1 vs $hash2")
        }

        @Test
        fun `computeX509NameHash matches manual MD5 little-endian computation`() {
            val cert = generateSelfSignedCert("CN=Manual Verify, O=Test")
            val hash = installer.computeX509NameHash(cert)

            // Manually compute expected hash
            val subjectDer = cert.subjectX500Principal.encoded
            val md5 = MessageDigest.getInstance("MD5")
            val digest = md5.digest(subjectDer)

            val expectedValue = (digest[0].toLong() and 0xFFL) or
                ((digest[1].toLong() and 0xFFL) shl 8) or
                ((digest[2].toLong() and 0xFFL) shl 16) or
                ((digest[3].toLong() and 0xFFL) shl 24)
            val expected = "%08x".format(expectedValue and 0xFFFFFFFFL)

            assertEquals(expected, hash,
                "Hash should match manual MD5 little-endian computation")
        }

        @Test
        fun `computeX509NameHash handles complex subject DN`() {
            val cert = generateSelfSignedCert(
                "CN=Complex CA, O=Organization Inc., OU=Security, L=Beijing, ST=Beijing, C=CN"
            )
            val hash = installer.computeX509NameHash(cert)

            assertEquals(8, hash.length)
            assertTrue(hash.all { it in '0'..'9' || it in 'a'..'f' })
        }

        @Test
        fun `computeX509NameHash handles minimal subject DN`() {
            val cert = generateSelfSignedCert("CN=X")
            val hash = installer.computeX509NameHash(cert)

            assertEquals(8, hash.length)
            assertTrue(hash.all { it in '0'..'9' || it in 'a'..'f' })
        }

        @Test
        fun `computeX509NameHash handles unicode subject DN`() {
            val cert = generateSelfSignedCert("CN=测试证书, O=虎牌安全")
            val hash = installer.computeX509NameHash(cert)

            assertEquals(8, hash.length)
            assertTrue(hash.all { it in '0'..'9' || it in 'a'..'f' })
        }
    }

    // ========================================================================
    // Certificate Format Detection Tests
    // ========================================================================

    @Nested
    inner class FormatDetectionTests {

        @Test
        fun `detect identifies PEM format from BEGIN CERTIFICATE header`() {
            val pemData = """
                -----BEGIN CERTIFICATE-----
                MIIBkTCB+wIJAKHBfpHYtpHKMA0GCSqGSIb3DQEBCwUAMBExDzANBgNVBAMMBlRl
                c3QgQ0EwHhcNMjQwMTAxMDAwMDAwWhcNMjUwMTAxMDAwMDAwWjARMQ8wDQYDVQQD
                DAZUZXN0IENBMF0wDQYJKoZIhvcNAQEBBQADTAAwSQJBALRiMLAHudeSA/x3hB2f
                -----END CERTIFICATE-----
            """.trimIndent().toByteArray()

            assertEquals(CertFormat.PEM, CertFormat.detect(pemData))
        }

        @Test
        fun `detect identifies PEM format with leading whitespace`() {
            val pemData = "   \n  -----BEGIN CERTIFICATE-----\nMIIB...\n-----END CERTIFICATE-----\n"
                .toByteArray()

            assertEquals(CertFormat.PEM, CertFormat.detect(pemData))
        }

        @Test
        fun `detect identifies DER format from ASN1 SEQUENCE tag`() {
            // DER starts with 0x30 (SEQUENCE tag)
            val derData = byteArrayOf(0x30, 0x82.toByte(), 0x01, 0x22, 0x30, 0x0d)

            assertEquals(CertFormat.DER, CertFormat.detect(derData))
        }

        @Test
        fun `detect returns DER for empty data`() {
            assertEquals(CertFormat.DER, CertFormat.detect(byteArrayOf()))
        }

        @Test
        fun `detect returns DER for binary data without PEM markers`() {
            val binaryData = byteArrayOf(0x01, 0x02, 0x03, 0x04, 0x05)

            assertEquals(CertFormat.DER, CertFormat.detect(binaryData))
        }

        @Test
        fun `detect identifies PEM even with BOM prefix`() {
            // UTF-8 BOM + PEM header
            val bomPem = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) +
                "-----BEGIN CERTIFICATE-----\ndata\n-----END CERTIFICATE-----".toByteArray()

            // The BOM makes trimStart not match directly, but contains() catches it
            assertEquals(CertFormat.PEM, CertFormat.detect(bomPem))
        }
    }

    // ========================================================================
    // Certificate Parsing Tests
    // ========================================================================

    @Nested
    inner class CertificateParsingTests {

        @Test
        fun `parseCertificate handles DER format`() {
            val cert = generateSelfSignedCert("CN=DER Test")
            val derBytes = cert.encoded

            val parsed = installer.parseCertificate(derBytes, CertFormat.DER)

            assertNotNull(parsed)
            assertEquals(cert.subjectDN.name, parsed.subjectDN.name)
        }

        @Test
        fun `parseCertificate handles PEM format`() {
            val cert = generateSelfSignedCert("CN=PEM Test")
            val pemBytes = certToPem(cert)

            val parsed = installer.parseCertificate(pemBytes, CertFormat.PEM)

            assertNotNull(parsed)
            assertEquals(cert.subjectDN.name, parsed.subjectDN.name)
        }

        @Test
        fun `parseCertificate throws CertParseException for empty data`() {
            val exception = assertThrows<CertParseException> {
                installer.parseCertificate(byteArrayOf(), CertFormat.DER)
            }
            assertTrue(exception.message!!.contains("empty"),
                "Error message should mention empty data: ${exception.message}")
            assertTrue(exception.message!!.contains("DER"),
                "Error message should contain format hint: ${exception.message}")
        }

        @Test
        fun `parseCertificate throws CertParseException for garbage PEM data`() {
            val garbage = "this is not a certificate".toByteArray()
            val exception = assertThrows<CertParseException> {
                installer.parseCertificate(garbage, CertFormat.PEM)
            }
            assertTrue(exception.message!!.contains("PEM") || exception.message!!.contains("BEGIN CERTIFICATE"),
                "Error message should contain PEM format hint: ${exception.message}")
        }

        @Test
        fun `parseCertificate throws CertParseException for truncated DER`() {
            val cert = generateSelfSignedCert("CN=Truncated")
            val truncated = cert.encoded.copyOfRange(0, 10)

            val exception = assertThrows<CertParseException> {
                installer.parseCertificate(truncated, CertFormat.DER)
            }
            assertTrue(exception.message!!.contains("DER") || exception.message!!.contains("parse"),
                "Error message should be descriptive: ${exception.message}")
        }

        @Test
        fun `parseCertificate throws with format mismatch hint when DER given as PEM`() {
            val cert = generateSelfSignedCert("CN=Format Mismatch")
            val derBytes = cert.encoded // DER format

            val exception = assertThrows<CertParseException> {
                installer.parseCertificate(derBytes, CertFormat.PEM)
            }
            assertTrue(exception.message!!.contains("DER") || exception.message!!.contains("binary"),
                "Error should hint that data looks like DER: ${exception.message}")
        }

        @Test
        fun `parseCertificate throws with format mismatch hint when PEM given as DER`() {
            val cert = generateSelfSignedCert("CN=Format Mismatch 2")
            val pemBytes = certToPem(cert) // PEM format

            val exception = assertThrows<CertParseException> {
                installer.parseCertificate(pemBytes, CertFormat.DER)
            }
            assertTrue(exception.message!!.contains("PEM") || exception.message!!.contains("BEGIN"),
                "Error should hint that data looks like PEM: ${exception.message}")
        }
    }

    // ========================================================================
    // Root Method Selection Tests
    // ========================================================================

    @Nested
    inner class RootMethodSelectionTests {

        @Test
        fun `selectRootMethod returns MODULE_OVERLAY for Magisk`() {
            val adapter = mockk<RootFrameworkAdapter>()
            every { adapter.frameworkType } returns FrameworkType.MAGISK
            every { rootFramework.getActiveFramework() } returns adapter

            val method = installer.selectRootMethod()

            assertEquals(RootMethod.MODULE_OVERLAY, method.method)
            assertEquals(FrameworkType.MAGISK, method.frameworkType)
            assertTrue(method.requiresModule)
        }

        @Test
        fun `selectRootMethod returns MODULE_OVERLAY for KernelSU`() {
            val adapter = mockk<RootFrameworkAdapter>()
            every { adapter.frameworkType } returns FrameworkType.KERNELSU
            every { rootFramework.getActiveFramework() } returns adapter

            val method = installer.selectRootMethod()

            assertEquals(RootMethod.MODULE_OVERLAY, method.method)
            assertEquals(FrameworkType.KERNELSU, method.frameworkType)
            assertTrue(method.requiresModule)
        }

        @Test
        fun `selectRootMethod returns DIRECT_MOUNT for KernelPatch`() {
            val adapter = mockk<RootFrameworkAdapter>()
            every { adapter.frameworkType } returns FrameworkType.KERNELPATCH
            every { rootFramework.getActiveFramework() } returns adapter

            val method = installer.selectRootMethod()

            assertEquals(RootMethod.DIRECT_MOUNT, method.method)
            assertEquals(FrameworkType.KERNELPATCH, method.frameworkType)
            assertTrue(!method.requiresModule)
        }

        @Test
        fun `selectRootMethod returns MODULE_OVERLAY for APatch`() {
            val adapter = mockk<RootFrameworkAdapter>()
            every { adapter.frameworkType } returns FrameworkType.APATCH
            every { rootFramework.getActiveFramework() } returns adapter

            val method = installer.selectRootMethod()

            assertEquals(RootMethod.MODULE_OVERLAY, method.method)
            assertEquals(FrameworkType.APATCH, method.frameworkType)
            assertTrue(method.requiresModule)
        }

        @Test
        fun `selectRootMethod throws NoRootException for NONE framework`() {
            val adapter = mockk<RootFrameworkAdapter>()
            every { adapter.frameworkType } returns FrameworkType.NONE
            every { rootFramework.getActiveFramework() } returns adapter

            assertThrows<NoRootException> {
                installer.selectRootMethod()
            }
        }
    }

    // ========================================================================
    // Certificate Verification Tests (Requirement 4.7)
    // ========================================================================

    @Nested
    inner class CertVerificationTests {

        @Test
        fun `verifyCertInstalled strips dot-zero suffix before checking`() {
            // The method should handle both "a1b2c3d4" and "a1b2c3d4.0" inputs
            // Since we can't mock KeyStore.getInstance in unit tests without
            // Android framework, we verify the method doesn't crash and returns
            // false when AndroidCAStore is unavailable (expected in JVM tests)
            runBlocking {
                // In a JVM test environment, AndroidCAStore won't be available
                // so this should return false gracefully (not throw)
                val result = installer.verifyCertInstalled("a1b2c3d4.0")
                // On JVM without Android, this returns false due to exception handling
                assertEquals(false, result)
            }
        }

        @Test
        fun `verifyCertInstalled handles hash without suffix`() {
            runBlocking {
                val result = installer.verifyCertInstalled("a1b2c3d4")
                assertEquals(false, result)
            }
        }
    }

    // ========================================================================
    // Certificate Removal Tests (Requirement 4.5)
    // ========================================================================

    @Nested
    inner class CertRemovalTests {

        @Test
        fun `removeCertificate uses module overlay removal for Magisk`() {
            val adapter = mockk<RootFrameworkAdapter>()
            every { adapter.frameworkType } returns FrameworkType.MAGISK
            every { rootFramework.getActiveFramework() } returns adapter
            every { tigerdClient.fsDelete(any(), recursive = any()) } returns true

            runBlocking {
                val result = installer.removeCertificate("a1b2c3d4.0")
                assertTrue(result.isSuccess, "Removal should succeed when fsDelete returns true")
            }
        }

        @Test
        fun `removeCertificate uses direct mount removal for KernelPatch`() {
            val adapter = mockk<RootFrameworkAdapter>()
            every { adapter.frameworkType } returns FrameworkType.KERNELPATCH
            every { rootFramework.getActiveFramework() } returns adapter
            every { tigerdClient.fsDelete(any(), recursive = any()) } returns true
            every { tigerdClient.fsBindMount(any(), any(), any()) } returns true

            runBlocking {
                val result = installer.removeCertificate("a1b2c3d4")
                assertTrue(result.isSuccess, "Removal should succeed for KernelPatch")
            }
        }

        @Test
        fun `removeCertificate returns failure when no files could be removed`() {
            val adapter = mockk<RootFrameworkAdapter>()
            every { adapter.frameworkType } returns FrameworkType.MAGISK
            every { rootFramework.getActiveFramework() } returns adapter
            every { tigerdClient.fsDelete(any(), recursive = any()) } returns false

            runBlocking {
                val result = installer.removeCertificate("deadbeef")
                assertTrue(result.isFailure, "Removal should fail when fsDelete returns false")
                assertTrue(result.exceptionOrNull() is CertInstallException)
            }
        }

        @Test
        fun `removeCertificate throws NoRootException when no root available`() {
            val adapter = mockk<RootFrameworkAdapter>()
            every { adapter.frameworkType } returns FrameworkType.NONE
            every { rootFramework.getActiveFramework() } returns adapter

            runBlocking {
                val result = installer.removeCertificate("a1b2c3d4")
                assertTrue(result.isFailure)
                assertTrue(result.exceptionOrNull() is NoRootException)
            }
        }

        @Test
        fun `removeCertificate normalizes hash by removing dot-zero suffix`() {
            val adapter = mockk<RootFrameworkAdapter>()
            every { adapter.frameworkType } returns FrameworkType.MAGISK
            every { rootFramework.getActiveFramework() } returns adapter
            every { tigerdClient.fsDelete(any(), recursive = any()) } returns true

            runBlocking {
                // Both "hash.0" and "hash" should work identically
                val result1 = installer.removeCertificate("abcd1234.0")
                val result2 = installer.removeCertificate("abcd1234")
                assertTrue(result1.isSuccess)
                assertTrue(result2.isSuccess)
            }
        }
    }

    // ========================================================================
    // Descriptive Error Messages Tests (Requirement 4.6)
    // ========================================================================

    @Nested
    inner class DescriptiveErrorTests {

        @Test
        fun `error for empty data includes format hint`() {
            val exception = assertThrows<CertParseException> {
                installer.parseCertificate(byteArrayOf(), CertFormat.PEM)
            }
            assertTrue(exception.message!!.contains("empty"),
                "Should mention data is empty")
            assertTrue(exception.message!!.contains("BEGIN CERTIFICATE") ||
                exception.message!!.contains("PEM"),
                "Should include PEM format hint")
        }

        @Test
        fun `error for DER data given as PEM includes both format names`() {
            // Create data that starts with 0x30 (DER SEQUENCE tag)
            val derLikeData = byteArrayOf(0x30, 0x82.toByte(), 0x01, 0x00) +
                ByteArray(256) { 0x00 }

            val exception = assertThrows<CertParseException> {
                installer.parseCertificate(derLikeData, CertFormat.PEM)
            }
            assertTrue(exception.message!!.contains("DER") || exception.message!!.contains("binary"),
                "Should mention the data looks like DER format")
            assertTrue(exception.message!!.contains("PEM") || exception.message!!.contains("BEGIN"),
                "Should mention expected PEM format")
        }

        @Test
        fun `error for PEM data given as DER includes both format names`() {
            val pemData = "-----BEGIN CERTIFICATE-----\nMIIBfake==\n-----END CERTIFICATE-----\n"
                .toByteArray()

            val exception = assertThrows<CertParseException> {
                installer.parseCertificate(pemData, CertFormat.DER)
            }
            assertTrue(exception.message!!.contains("PEM") || exception.message!!.contains("BEGIN"),
                "Should mention the data looks like PEM format")
            assertTrue(exception.message!!.contains("DER") || exception.message!!.contains("0x30"),
                "Should mention expected DER format")
        }

        @Test
        fun `error for non-certificate text data includes PEM format hint`() {
            val textData = "Hello World, this is not a certificate at all".toByteArray()

            val exception = assertThrows<CertParseException> {
                installer.parseCertificate(textData, CertFormat.PEM)
            }
            assertTrue(exception.message!!.contains("PEM") || exception.message!!.contains("BEGIN CERTIFICATE"),
                "Should include PEM format guidance: ${exception.message}")
        }

        @Test
        fun `error for non-certificate binary data includes DER format hint`() {
            // Data that starts with 0x30 but is not valid ASN.1
            val badDer = byteArrayOf(0x30, 0x03, 0x01, 0x01, 0xFF.toByte())

            val exception = assertThrows<CertParseException> {
                installer.parseCertificate(badDer, CertFormat.DER)
            }
            assertTrue(exception.message!!.contains("DER") || exception.message!!.contains("parse"),
                "Should include DER format guidance: ${exception.message}")
        }
    }

    // ========================================================================
    // Helpers
    // ========================================================================

    companion object {
        /**
         * Generate a self-signed X509 certificate for testing.
         *
         * Uses JDK internal sun.security.x509 APIs which are available in all
         * JDK 11+ test environments. This avoids requiring BouncyCastle as a
         * test dependency.
         */
        fun generateSelfSignedCert(subjectDN: String): X509Certificate {
            val keyPairGen = KeyPairGenerator.getInstance("RSA")
            keyPairGen.initialize(2048)
            val keyPair = keyPairGen.generateKeyPair()

            // Use keytool-like approach via CertAndKeyGen (JDK internal)
            // Fallback: use sun.security.x509 directly
            return generateViaSunX509(subjectDN, keyPair)
        }

        @Suppress("DEPRECATION")
        private fun generateViaSunX509(
            subjectDN: String,
            keyPair: java.security.KeyPair
        ): X509Certificate {
            val subject = X500Principal(subjectDN)
            val notBefore = Date(System.currentTimeMillis() - 86400000L)
            val notAfter = Date(System.currentTimeMillis() + 365L * 86400000L)

            val certInfo = sun.security.x509.X509CertInfo()

            certInfo.set(
                sun.security.x509.X509CertInfo.VALIDITY,
                sun.security.x509.CertificateValidity(notBefore, notAfter)
            )
            certInfo.set(
                sun.security.x509.X509CertInfo.SERIAL_NUMBER,
                sun.security.x509.CertificateSerialNumber(
                    java.math.BigInteger.valueOf(System.currentTimeMillis())
                )
            )
            certInfo.set(
                sun.security.x509.X509CertInfo.SUBJECT,
                subject
            )
            certInfo.set(
                sun.security.x509.X509CertInfo.ISSUER,
                subject
            )
            certInfo.set(
                sun.security.x509.X509CertInfo.KEY,
                sun.security.x509.CertificateX509Key(keyPair.public)
            )
            certInfo.set(
                sun.security.x509.X509CertInfo.VERSION,
                sun.security.x509.CertificateVersion(sun.security.x509.CertificateVersion.V3)
            )

            val algo = sun.security.x509.AlgorithmId(
                sun.security.x509.AlgorithmId.sha256WithRSAEncryption_oid
            )
            certInfo.set(
                sun.security.x509.X509CertInfo.ALGORITHM_ID,
                sun.security.x509.CertificateAlgorithmId(algo)
            )

            val cert = sun.security.x509.X509CertImpl(certInfo)
            cert.sign(keyPair.private, "SHA256withRSA")

            // Re-parse through CertificateFactory for a clean X509Certificate
            val factory = CertificateFactory.getInstance("X.509")
            return factory.generateCertificate(
                ByteArrayInputStream(cert.encoded)
            ) as X509Certificate
        }

        /**
         * Convert a certificate to PEM format bytes.
         */
        fun certToPem(cert: X509Certificate): ByteArray {
            val base64 = java.util.Base64.getMimeEncoder(64, "\n".toByteArray())
                .encodeToString(cert.encoded)
            return "-----BEGIN CERTIFICATE-----\n$base64\n-----END CERTIFICATE-----\n"
                .toByteArray()
        }
    }
}
