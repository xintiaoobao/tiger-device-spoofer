package com.tiger.mask.root

import java.io.File
import java.security.MessageDigest

/**
 * Utility for computing cryptographic hashes for module integrity verification.
 */
internal object HashUtils {

    /**
     * Compute the SHA-256 hash of a file.
     *
     * @param file the file to hash
     * @return lowercase hex-encoded SHA-256 hash string
     * @throws java.io.IOException if the file cannot be read
     */
    fun computeSha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().buffered().use { input ->
            val buffer = ByteArray(8192)
            var bytesRead: Int
            while (input.read(buffer).also { bytesRead = it } != -1) {
                digest.update(buffer, 0, bytesRead)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    /**
     * Compute the SHA-256 hash of raw bytes.
     *
     * @param data the byte array to hash
     * @return lowercase hex-encoded SHA-256 hash string
     */
    fun computeSha256(data: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256")
        return digest.digest(data).joinToString("") { "%02x".format(it) }
    }
}
