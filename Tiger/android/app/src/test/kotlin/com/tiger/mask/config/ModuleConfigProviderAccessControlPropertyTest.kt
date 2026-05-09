package com.tiger.mask.config

import android.os.Bundle
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.kotest.property.Arb
import io.kotest.property.PropTestConfig
import io.kotest.property.arbitrary.*
import io.kotest.property.checkAll
import java.security.MessageDigest

/**
 * Property-Based Test for ConfigProvider Access Control (P9).
 *
 * **Property 9: ConfigProvider Access Control** — Only processes signed with
 * Tiger APK certificate can read configuration.
 *
 * This test verifies that:
 * 1. Any calling package whose signature does NOT match the Tiger APK signing
 *    certificate hash is rejected with an error Bundle (success=false).
 * 2. A calling package signed with the correct Tiger certificate is allowed access.
 * 3. The same-UID fast path allows calls from the same process.
 *
 * **Validates: Requirements 9.2**
 *
 * Feature: tiger-device-spoofer, Property 9: ConfigProvider Access Control
 */
class ModuleConfigProviderAccessControlPropertyTest : FunSpec({

    // ========================================================================
    // Constants matching ModuleConfigProvider
    // ========================================================================

    val TIGER_CERT_SHA256 = "placeholder_sha256_hash_of_tiger_signing_certificate"
    val KEY_SUCCESS = "success"
    val KEY_ERROR = "error"

    // ========================================================================
    // Access Control Logic Under Test (extracted from ModuleConfigProvider)
    // ========================================================================

    /**
     * Simulates the signature verification logic from ModuleConfigProvider.
     * This is the core access control predicate that determines whether a caller
     * is authorized to read configuration data.
     *
     * @param callingUid The UID of the calling process
     * @param myUid The UID of the ConfigProvider's own process
     * @param callerPackages The packages associated with the calling UID
     * @param certHashProvider A function that returns the SHA-256 cert hash for a package
     * @param expectedCertHash The expected Tiger APK certificate hash
     * @return true if the caller is authorized, false otherwise
     */
    fun verifyCallerSignature(
        callingUid: Int,
        myUid: Int,
        callerPackages: Array<String>?,
        certHashProvider: (String) -> String?,
        expectedCertHash: String
    ): Boolean {
        // Fast path: same UID (same app / same process)
        if (callingUid == myUid) {
            return true
        }

        // No packages for this UID → reject
        if (callerPackages.isNullOrEmpty()) {
            return false
        }

        // Check each package's signing certificate
        for (packageName in callerPackages) {
            val certHash = certHashProvider(packageName)
            if (certHash != null && certHash.equals(expectedCertHash, ignoreCase = true)) {
                return true
            }
        }

        return false
    }

    /**
     * Simulates the call() method's response when caller verification fails.
     * Returns an error Bundle with success=false and an error message.
     */
    fun buildRejectionBundle(): Bundle {
        return Bundle().apply {
            putBoolean(KEY_SUCCESS, false)
            putString(KEY_ERROR, "Caller signature verification failed")
        }
    }

    /**
     * Computes SHA-256 hash of a certificate byte array, matching the
     * implementation in ModuleConfigProvider.getPackageCertSha256().
     */
    fun computeCertSha256(certBytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val hash = digest.digest(certBytes)
        return hash.joinToString("") { "%02x".format(it) }
    }

    // ========================================================================
    // Generators
    // ========================================================================

    /**
     * Generate random package names (realistic Android format).
     */
    val packageNameArb: Arb<String> = Arb.bind(
        Arb.element("com", "org", "net", "io", "me", "dev", "cn", "app"),
        Arb.string(minSize = 3, maxSize = 10, codepoints = Arb.of(('a'..'z').map { Codepoint(it.code) })),
        Arb.string(minSize = 3, maxSize = 12, codepoints = Arb.of(('a'..'z').map { Codepoint(it.code) }))
    ) { prefix, company, app -> "$prefix.$company.$app" }

    /**
     * Generate random certificate byte arrays (simulating APK signing certificates).
     * Real certificates are DER-encoded X.509, but for hash comparison purposes,
     * any byte array will do since we're testing the hash comparison logic.
     */
    val certBytesArb: Arb<ByteArray> = Arb.byteArray(Arb.constant(64), Arb.byte())

    /**
     * Generate random UIDs (Android app UIDs are typically 10000-19999).
     */
    val appUidArb: Arb<Int> = Arb.int(10000..19999)

    /**
     * Generate a random SHA-256 hex string (64 hex chars) that does NOT match
     * the Tiger cert hash. Used to simulate unsigned/differently-signed callers.
     */
    val nonMatchingCertHashArb: Arb<String> = Arb.byteArray(Arb.constant(32), Arb.byte())
        .filter { bytes ->
            val hash = bytes.joinToString("") { "%02x".format(it) }
            !hash.equals(TIGER_CERT_SHA256, ignoreCase = true)
        }
        .map { bytes -> bytes.joinToString("") { "%02x".format(it) } }

    /**
     * Generate a list of 1-3 random package names (simulating packages for a UID).
     */
    val packageListArb: Arb<Array<String>> = Arb.list(packageNameArb, 1..3)
        .map { it.distinct().toTypedArray() }

    // ========================================================================
    // Property Tests
    // ========================================================================

    val pbtConfig = PropTestConfig(iterations = 500)

    test("P9: Unsigned/differently-signed callers are always rejected") {
        /**
         * **Validates: Requirements 9.2**
         *
         * For any calling UID that is different from the provider's own UID,
         * and for any set of packages whose certificate hashes do NOT match
         * the Tiger APK certificate hash, the access control check must reject.
         */
        checkAll(pbtConfig, appUidArb, appUidArb, packageListArb, nonMatchingCertHashArb) {
            callingUid, myUid, callerPackages, wrongCertHash ->

            // Ensure calling UID differs from own UID (not same-process fast path)
            val effectiveCallingUid = if (callingUid == myUid) callingUid + 1 else callingUid

            // All packages have a non-matching certificate hash
            val certHashProvider: (String) -> String? = { _ -> wrongCertHash }

            val result = verifyCallerSignature(
                callingUid = effectiveCallingUid,
                myUid = myUid,
                callerPackages = callerPackages,
                certHashProvider = certHashProvider,
                expectedCertHash = TIGER_CERT_SHA256
            )

            result shouldBe false
        }
    }

    test("P9: Callers with null/empty package list are always rejected") {
        /**
         * **Validates: Requirements 9.2**
         *
         * For any calling UID that is different from the provider's own UID,
         * if the PackageManager returns null or empty packages for that UID,
         * the access control check must reject.
         */
        checkAll(pbtConfig, appUidArb, appUidArb) { callingUid, myUid ->
            val effectiveCallingUid = if (callingUid == myUid) callingUid + 1 else callingUid

            // Test with null packages
            val resultNull = verifyCallerSignature(
                callingUid = effectiveCallingUid,
                myUid = myUid,
                callerPackages = null,
                certHashProvider = { _ -> TIGER_CERT_SHA256 },
                expectedCertHash = TIGER_CERT_SHA256
            )
            resultNull shouldBe false

            // Test with empty packages
            val resultEmpty = verifyCallerSignature(
                callingUid = effectiveCallingUid,
                myUid = myUid,
                callerPackages = emptyArray(),
                certHashProvider = { _ -> TIGER_CERT_SHA256 },
                expectedCertHash = TIGER_CERT_SHA256
            )
            resultEmpty shouldBe false
        }
    }

    test("P9: Correctly signed Tiger process is always allowed") {
        /**
         * **Validates: Requirements 9.2**
         *
         * For any calling UID that is different from the provider's own UID,
         * if at least one package associated with that UID has a certificate hash
         * matching the Tiger APK certificate hash, the access control check must allow.
         */
        checkAll(pbtConfig, appUidArb, appUidArb, packageListArb) {
            callingUid, myUid, callerPackages ->

            val effectiveCallingUid = if (callingUid == myUid) callingUid + 1 else callingUid

            // At least one package has the correct Tiger certificate hash
            val tigerPackage = callerPackages.first()
            val certHashProvider: (String) -> String? = { pkg ->
                if (pkg == tigerPackage) TIGER_CERT_SHA256 else "wrong_hash_${pkg.hashCode()}"
            }

            val result = verifyCallerSignature(
                callingUid = effectiveCallingUid,
                myUid = myUid,
                callerPackages = callerPackages,
                certHashProvider = certHashProvider,
                expectedCertHash = TIGER_CERT_SHA256
            )

            result shouldBe true
        }
    }

    test("P9: Same-UID fast path always allows access regardless of signature") {
        /**
         * **Validates: Requirements 9.2**
         *
         * When the calling UID equals the provider's own UID (same app/process),
         * access is always granted without checking signatures. This is the
         * in-process optimization for the :boot process calling itself.
         */
        checkAll(pbtConfig, appUidArb) { uid ->
            // Same UID should always pass, even with null packages or wrong cert
            val result = verifyCallerSignature(
                callingUid = uid,
                myUid = uid,
                callerPackages = null,
                certHashProvider = { _ -> null },
                expectedCertHash = TIGER_CERT_SHA256
            )

            result shouldBe true
        }
    }

    test("P9: Rejection Bundle always contains success=false and error message") {
        /**
         * **Validates: Requirements 9.2**
         *
         * When a caller is rejected, the returned Bundle must contain:
         * - KEY_SUCCESS = false
         * - KEY_ERROR = non-empty error message describing the rejection
         *
         * This ensures the caller receives a clear indication of why access was denied.
         */
        checkAll(pbtConfig, appUidArb, appUidArb, packageListArb, nonMatchingCertHashArb) {
            callingUid, myUid, callerPackages, wrongCertHash ->

            val effectiveCallingUid = if (callingUid == myUid) callingUid + 1 else callingUid
            val certHashProvider: (String) -> String? = { _ -> wrongCertHash }

            val isRejected = !verifyCallerSignature(
                callingUid = effectiveCallingUid,
                myUid = myUid,
                callerPackages = callerPackages,
                certHashProvider = certHashProvider,
                expectedCertHash = TIGER_CERT_SHA256
            )

            // When rejected, the error bundle must be well-formed
            if (isRejected) {
                val bundle = buildRejectionBundle()
                bundle.getBoolean(KEY_SUCCESS) shouldBe false
                val errorMsg = bundle.getString(KEY_ERROR)
                errorMsg shouldNotBe null
                errorMsg!! shouldContain "signature"
            }
        }
    }

    test("P9: Certificate hash comparison is case-insensitive") {
        /**
         * **Validates: Requirements 9.2**
         *
         * The certificate hash comparison must be case-insensitive, so that
         * "ABCDEF..." and "abcdef..." are treated as the same hash.
         * This matches the implementation's use of equals(ignoreCase = true).
         */
        checkAll(pbtConfig, appUidArb, appUidArb, packageListArb) {
            callingUid, myUid, callerPackages ->

            val effectiveCallingUid = if (callingUid == myUid) callingUid + 1 else callingUid

            // Provide the cert hash in uppercase
            val upperCaseHash = TIGER_CERT_SHA256.uppercase()
            val certHashProvider: (String) -> String? = { _ -> upperCaseHash }

            val result = verifyCallerSignature(
                callingUid = effectiveCallingUid,
                myUid = myUid,
                callerPackages = callerPackages,
                certHashProvider = certHashProvider,
                expectedCertHash = TIGER_CERT_SHA256
            )

            result shouldBe true

            // Also test with mixed case
            val mixedCaseHash = TIGER_CERT_SHA256.mapIndexed { i, c ->
                if (i % 2 == 0) c.uppercaseChar() else c.lowercaseChar()
            }.joinToString("")
            val mixedCertHashProvider: (String) -> String? = { _ -> mixedCaseHash }

            val resultMixed = verifyCallerSignature(
                callingUid = effectiveCallingUid,
                myUid = myUid,
                callerPackages = callerPackages,
                certHashProvider = mixedCertHashProvider,
                expectedCertHash = TIGER_CERT_SHA256
            )

            resultMixed shouldBe true
        }
    }

    test("P9: SHA-256 hash computation is deterministic for same certificate bytes") {
        /**
         * **Validates: Requirements 9.2**
         *
         * For any certificate byte array, computing the SHA-256 hash multiple times
         * must always produce the same result. This ensures the verification is
         * reliable and not affected by non-determinism.
         */
        checkAll(pbtConfig, certBytesArb) { certBytes ->
            val hash1 = computeCertSha256(certBytes)
            val hash2 = computeCertSha256(certBytes)
            val hash3 = computeCertSha256(certBytes)

            hash1 shouldBe hash2
            hash2 shouldBe hash3

            // Hash should be 64 hex characters (256 bits = 32 bytes = 64 hex chars)
            hash1.length shouldBe 64
            hash1.all { it in '0'..'9' || it in 'a'..'f' } shouldBe true
        }
    }

    test("P9: Different certificates always produce different hashes (collision resistance)") {
        /**
         * **Validates: Requirements 9.2**
         *
         * For any two distinct certificate byte arrays, their SHA-256 hashes
         * should be different. This validates that the hash function provides
         * adequate collision resistance for access control purposes.
         *
         * Note: SHA-256 collision resistance is a cryptographic guarantee, but
         * we verify the implementation doesn't accidentally truncate or corrupt hashes.
         */
        val certPairArb = Arb.bind(certBytesArb, certBytesArb) { a, b -> Pair(a, b) }
            .filter { (a, b) -> !a.contentEquals(b) }

        checkAll(PropTestConfig(iterations = 300), certPairArb) { (certA, certB) ->
            val hashA = computeCertSha256(certA)
            val hashB = computeCertSha256(certB)

            // Different certs → different hashes (with overwhelming probability)
            hashA shouldNotBe hashB
        }
    }

    test("P9: Multiple packages - only one needs to match for access") {
        /**
         * **Validates: Requirements 9.2**
         *
         * When a UID has multiple associated packages, access is granted if
         * ANY one of them has the correct Tiger certificate. This models the
         * scenario where the Xposed module (signed with Tiger cert) runs in
         * a target app process alongside other packages.
         */
        checkAll(pbtConfig, appUidArb, appUidArb, nonMatchingCertHashArb) {
            callingUid, myUid, wrongHash ->

            val effectiveCallingUid = if (callingUid == myUid) callingUid + 1 else callingUid

            // Create a list with multiple packages, only one has the correct cert
            val packages = arrayOf("com.other.app1", "com.tiger.mask", "com.other.app2")
            val certHashProvider: (String) -> String? = { pkg ->
                if (pkg == "com.tiger.mask") TIGER_CERT_SHA256 else wrongHash
            }

            val result = verifyCallerSignature(
                callingUid = effectiveCallingUid,
                myUid = myUid,
                callerPackages = packages,
                certHashProvider = certHashProvider,
                expectedCertHash = TIGER_CERT_SHA256
            )

            result shouldBe true
        }
    }

    test("P9: Null cert hash from provider always results in rejection") {
        /**
         * **Validates: Requirements 9.2**
         *
         * When the PackageManager cannot retrieve a certificate for a package
         * (returns null hash), that package should not be considered as matching.
         * If ALL packages return null hashes, the caller must be rejected.
         */
        checkAll(pbtConfig, appUidArb, appUidArb, packageListArb) {
            callingUid, myUid, callerPackages ->

            val effectiveCallingUid = if (callingUid == myUid) callingUid + 1 else callingUid

            // All packages return null cert hash (e.g., PackageManager error)
            val certHashProvider: (String) -> String? = { _ -> null }

            val result = verifyCallerSignature(
                callingUid = effectiveCallingUid,
                myUid = myUid,
                callerPackages = callerPackages,
                certHashProvider = certHashProvider,
                expectedCertHash = TIGER_CERT_SHA256
            )

            result shouldBe false
        }
    }
})
