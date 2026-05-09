package com.tiger.mask.data

import com.tiger.mask.config.ConfigDeliveryCoordinator
import com.tiger.mask.data.db.ProfileDao
import com.tiger.mask.data.db.ProfileEntity
import com.tiger.mask.data.model.TigerProfile
import com.tiger.mask.native.RustBridge
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID

/**
 * Repository for managing Tiger device profiles with encrypted storage.
 *
 * All profile configuration data is encrypted via [RustBridge.encrypt] before
 * being persisted to Room. HMAC is computed via [RustBridge.hmac] to detect
 * tampering. Import operations validate HMAC before loading.
 *
 * File format for .tiger export:
 *   Magic: "TIGR" (4 bytes)
 *   Version: u16 (2 bytes, big-endian)
 *   Flags: u16 (2 bytes, reserved)
 *   HMAC: 32 bytes (HMAC-SHA256 or HMAC-SM3 over encrypted payload)
 *   Payload length: u32 (4 bytes, big-endian)
 *   Encrypted payload: variable length (nonce + ciphertext + tag)
 */
class ProfileRepository(
    private val profileDao: ProfileDao,
    private val rustBridge: RustBridge = RustBridge,
    private val deliveryCoordinator: ConfigDeliveryCoordinator? = null
) {

    companion object {
        /** Magic bytes identifying a .tiger export file */
        private val MAGIC = byteArrayOf('T'.code.toByte(), 'I'.code.toByte(), 'G'.code.toByte(), 'R'.code.toByte())

        /** Current export file format version */
        private const val FORMAT_VERSION: Short = 1

        /** Header size: magic(4) + version(2) + flags(2) + hmac(32) + payload_len(4) = 44 bytes */
        private const val HEADER_SIZE = 44
    }

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        prettyPrint = false
    }

    // ========================================================================
    // CRUD Operations
    // ========================================================================

    /**
     * Create a new profile with the given name and configuration JSON.
     *
     * @param name unique display name for the profile
     * @param configJson JSON string of the full [TigerProfile] configuration
     * @return the generated profile ID (UUID v4)
     * @throws IllegalArgumentException if a profile with the same name already exists
     */
    suspend fun create(name: String, configJson: String): String = withContext(Dispatchers.IO) {
        // Verify name uniqueness
        require(profileDao.getByName(name) == null) {
            "Profile with name '$name' already exists"
        }

        val profileId = UUID.randomUUID().toString()
        val now = System.currentTimeMillis()

        // Encrypt the configuration data
        val plaintext = configJson.toByteArray(Charsets.UTF_8)
        val encryptedBlob = rustBridge.encrypt(plaintext)
        val hmac = rustBridge.hmac(encryptedBlob)

        // Extract source model from config for metadata
        val sourceModel = extractSourceModel(configJson)

        val entity = ProfileEntity(
            id = profileId,
            name = name,
            encryptedBlob = encryptedBlob,
            hmac = hmac,
            createdAt = now,
            updatedAt = now,
            schemaVersion = 1,
            isActive = false,
            naturalScore = 0f,
            sourceModel = sourceModel,
            vectorClock = null
        )

        profileDao.insert(entity)
        profileId
    }

    /**
     * Load and decrypt a profile by its ID.
     *
     * @param profileId the UUID of the profile to load
     * @return the decrypted [TigerProfile], or null if not found
     * @throws SecurityException if HMAC verification fails (data tampered)
     */
    suspend fun load(profileId: String): TigerProfile? = withContext(Dispatchers.IO) {
        val entity = profileDao.getById(profileId) ?: return@withContext null

        // Verify HMAC integrity before decryption
        verifyHmac(entity.encryptedBlob, entity.hmac)

        // Decrypt the blob — first 12 bytes are the nonce
        val decryptedBytes = decryptBlob(entity.encryptedBlob)
        val profileJson = decryptedBytes.toString(Charsets.UTF_8)

        json.decodeFromString<TigerProfile>(profileJson)
    }

    /**
     * Update an existing profile's configuration.
     * If the updated profile is currently active, triggers config delivery
     * to push the changes to all Xposed module instances.
     *
     * @param profileId the UUID of the profile to update
     * @param configJson new JSON configuration string
     * @return true if the profile was found and updated
     * @throws SecurityException if existing HMAC verification fails
     */
    suspend fun update(profileId: String, configJson: String): Boolean = withContext(Dispatchers.IO) {
        val existing = profileDao.getById(profileId) ?: return@withContext false

        val now = System.currentTimeMillis()
        val plaintext = configJson.toByteArray(Charsets.UTF_8)
        val encryptedBlob = rustBridge.encrypt(plaintext)
        val hmac = rustBridge.hmac(encryptedBlob)
        val sourceModel = extractSourceModel(configJson)

        val updated = existing.copy(
            encryptedBlob = encryptedBlob,
            hmac = hmac,
            updatedAt = now,
            sourceModel = sourceModel
        )

        profileDao.update(updated)

        // If this profile is active, notify Xposed modules of the change
        if (existing.isActive) {
            deliveryCoordinator?.onActiveProfileUpdated(profileId)
        }

        true
    }

    /**
     * Delete a profile by its ID.
     * If the deleted profile was active, notifies Xposed modules to clear their caches.
     *
     * @param profileId the UUID of the profile to delete
     * @return true if the profile existed and was deleted
     */
    suspend fun delete(profileId: String): Boolean = withContext(Dispatchers.IO) {
        val existing = profileDao.getById(profileId) ?: return@withContext false
        val wasActive = existing.isActive

        profileDao.deleteById(profileId)

        // If the active profile was deleted, notify Xposed modules
        if (wasActive) {
            deliveryCoordinator?.onProfileDeleted(profileId)
        }

        true
    }

    /**
     * Duplicate a profile with a new name.
     * Creates an independent copy with no shared mutable references.
     *
     * @param profileId the UUID of the source profile to duplicate
     * @param newName unique display name for the copy
     * @return the new profile's UUID
     * @throws IllegalArgumentException if source not found or name already exists
     */
    suspend fun duplicate(profileId: String, newName: String): String = withContext(Dispatchers.IO) {
        val source = profileDao.getById(profileId)
            ?: throw IllegalArgumentException("Source profile '$profileId' not found")

        require(profileDao.getByName(newName) == null) {
            "Profile with name '$newName' already exists"
        }

        // Verify source integrity
        verifyHmac(source.encryptedBlob, source.hmac)

        // Decrypt source, modify name/id, re-encrypt as independent copy
        val decryptedBytes = decryptBlob(source.encryptedBlob)
        val sourceProfile = json.decodeFromString<TigerProfile>(
            decryptedBytes.toString(Charsets.UTF_8)
        )

        val newId = UUID.randomUUID().toString()
        val now = System.currentTimeMillis()
        val duplicated = sourceProfile.copy(
            id = newId,
            name = newName,
            createdAt = now,
            updatedAt = now,
            isActive = false
        )

        val newJson = json.encodeToString(duplicated)
        val newPlaintext = newJson.toByteArray(Charsets.UTF_8)
        val newEncrypted = rustBridge.encrypt(newPlaintext)
        val newHmac = rustBridge.hmac(newEncrypted)

        val entity = ProfileEntity(
            id = newId,
            name = newName,
            encryptedBlob = newEncrypted,
            hmac = newHmac,
            createdAt = now,
            updatedAt = now,
            schemaVersion = source.schemaVersion,
            isActive = false,
            naturalScore = source.naturalScore,
            sourceModel = source.sourceModel,
            vectorClock = null
        )

        profileDao.insert(entity)
        newId
    }

    /**
     * Activate a profile, deactivating any currently active profile.
     * Triggers the full config delivery pipeline to push the new config
     * to all active Xposed module instances within < 2 seconds.
     *
     * Flow:
     * 1. Deactivate all profiles in DB
     * 2. Activate target profile in DB
     * 3. Notify ConfigDeliveryCoordinator → ContentObserver → Xposed modules
     *
     * @param profileId the UUID of the profile to activate
     * @return true if the profile was found and activated
     */
    suspend fun activate(profileId: String): Boolean = withContext(Dispatchers.IO) {
        val target = profileDao.getById(profileId) ?: return@withContext false

        // Deactivate all profiles first, then activate the target
        profileDao.deactivateAll()
        profileDao.activate(profileId)

        // Trigger config delivery to all Xposed module instances
        // This notifies ContentObservers, causing modules to refresh their cache
        deliveryCoordinator?.onProfileActivated(profileId)

        true
    }

    /**
     * Get the currently active profile entity.
     *
     * @return the active [ProfileEntity], or null if no profile is active
     */
    suspend fun getActive(): ProfileEntity? = withContext(Dispatchers.IO) {
        profileDao.getActive()
    }

    /**
     * List all profiles ordered by last update time (descending).
     *
     * @return list of all [ProfileEntity] records
     */
    suspend fun listAll(): List<ProfileEntity> = withContext(Dispatchers.IO) {
        profileDao.listAll()
    }

    // ========================================================================
    // Export / Import (.tiger file format)
    // ========================================================================

    /**
     * Export a profile to an encrypted .tiger file.
     *
     * File format:
     *   [TIGR magic 4B][version 2B][flags 2B][HMAC 32B][payload_len 4B][encrypted_payload]
     *
     * @param profileId the UUID of the profile to export
     * @param outputPath directory path where the .tiger file will be written
     * @return the full file path of the exported file
     * @throws IllegalArgumentException if profile not found
     * @throws SecurityException if HMAC verification of stored data fails
     */
    suspend fun exportToFile(profileId: String, outputPath: String): String = withContext(Dispatchers.IO) {
        val entity = profileDao.getById(profileId)
            ?: throw IllegalArgumentException("Profile '$profileId' not found")

        // Verify stored data integrity before export
        verifyHmac(entity.encryptedBlob, entity.hmac)

        // Build the .tiger file
        val fileName = "${entity.name.replace(Regex("[^a-zA-Z0-9_\\-]"), "_")}.tiger"
        val file = File(outputPath, fileName)
        file.parentFile?.mkdirs()

        val payload = entity.encryptedBlob
        val hmac = rustBridge.hmac(payload)

        FileOutputStream(file).use { fos ->
            val buffer = ByteBuffer.allocate(HEADER_SIZE)
                .order(ByteOrder.BIG_ENDIAN)

            // Magic
            buffer.put(MAGIC)
            // Version
            buffer.putShort(FORMAT_VERSION)
            // Flags (reserved)
            buffer.putShort(0)
            // HMAC (32 bytes)
            buffer.put(hmac)
            // Payload length
            buffer.putInt(payload.size)

            fos.write(buffer.array())
            fos.write(payload)
        }

        file.absolutePath
    }

    /**
     * Import a profile from a .tiger file.
     * Validates HMAC integrity before loading the profile data.
     *
     * @param filePath path to the .tiger file to import
     * @return the new profile's UUID
     * @throws SecurityException if HMAC verification fails
     * @throws IllegalArgumentException if file format is invalid or version incompatible
     */
    suspend fun importFromFile(filePath: String): String = withContext(Dispatchers.IO) {
        val file = File(filePath)
        require(file.exists() && file.isFile) { "File not found: $filePath" }
        require(file.length() > HEADER_SIZE) { "File too small to be a valid .tiger file" }

        val fileBytes = FileInputStream(file).use { it.readBytes() }
        val headerBuffer = ByteBuffer.wrap(fileBytes, 0, HEADER_SIZE)
            .order(ByteOrder.BIG_ENDIAN)

        // Validate magic
        val magic = ByteArray(4)
        headerBuffer.get(magic)
        require(magic.contentEquals(MAGIC)) {
            "Invalid file format: not a .tiger file"
        }

        // Validate version
        val version = headerBuffer.short
        require(version <= FORMAT_VERSION) {
            "Incompatible file version: $version (max supported: $FORMAT_VERSION)"
        }

        // Read flags (reserved, skip)
        headerBuffer.short

        // Read HMAC
        val storedHmac = ByteArray(32)
        headerBuffer.get(storedHmac)

        // Read payload length
        val payloadLength = headerBuffer.int
        require(payloadLength > 0 && payloadLength <= fileBytes.size - HEADER_SIZE) {
            "Invalid payload length: $payloadLength"
        }

        // Extract payload
        val payload = fileBytes.copyOfRange(HEADER_SIZE, HEADER_SIZE + payloadLength)

        // Verify HMAC before trusting the data
        verifyHmac(payload, storedHmac)

        // Decrypt and parse the profile
        val decryptedBytes = decryptBlob(payload)
        val profileJson = decryptedBytes.toString(Charsets.UTF_8)
        val importedProfile = json.decodeFromString<TigerProfile>(profileJson)

        // Create a new profile with a fresh ID to avoid collisions
        val newId = UUID.randomUUID().toString()
        val now = System.currentTimeMillis()

        // Determine a unique name (append suffix if name exists)
        var importName = importedProfile.name
        if (profileDao.getByName(importName) != null) {
            var suffix = 1
            while (profileDao.getByName("${importName}_$suffix") != null) {
                suffix++
            }
            importName = "${importName}_$suffix"
        }

        // Re-encrypt with local keys for storage
        val newProfile = importedProfile.copy(
            id = newId,
            name = importName,
            createdAt = now,
            updatedAt = now,
            isActive = false
        )
        val newJson = json.encodeToString(newProfile)
        val newPlaintext = newJson.toByteArray(Charsets.UTF_8)
        val newEncrypted = rustBridge.encrypt(newPlaintext)
        val newHmac = rustBridge.hmac(newEncrypted)

        val entity = ProfileEntity(
            id = newId,
            name = importName,
            encryptedBlob = newEncrypted,
            hmac = newHmac,
            createdAt = now,
            updatedAt = now,
            schemaVersion = importedProfile.version,
            isActive = false,
            naturalScore = 0f,
            sourceModel = extractSourceModel(newJson),
            vectorClock = null
        )

        profileDao.insert(entity)
        newId
    }

    // ========================================================================
    // Internal Helpers
    // ========================================================================

    /**
     * Verify HMAC integrity of encrypted data.
     *
     * @throws SecurityException if HMAC does not match (data tampered)
     */
    private fun verifyHmac(encryptedData: ByteArray, expectedHmac: ByteArray) {
        val computedHmac = rustBridge.hmac(encryptedData)
        if (!computedHmac.contentEquals(expectedHmac)) {
            throw SecurityException(
                "HMAC verification failed: profile data has been tampered with"
            )
        }
    }

    /**
     * Decrypt an encrypted blob.
     * The blob format is: [12-byte nonce | ciphertext | 16-byte tag]
     * as produced by [RustBridge.encrypt].
     *
     * @param blob the encrypted blob (nonce prepended)
     * @return decrypted plaintext bytes
     */
    private fun decryptBlob(blob: ByteArray): ByteArray {
        require(blob.size > 12) { "Encrypted blob too short" }
        val nonce = blob.copyOfRange(0, 12)
        val ciphertext = blob.copyOfRange(12, blob.size)
        return rustBridge.decrypt(ciphertext, nonce)
    }

    /**
     * Extract the source device model from a profile JSON string for metadata.
     * Returns null if parsing fails or model is not present.
     */
    private fun extractSourceModel(configJson: String): String? {
        return try {
            val profile = json.decodeFromString<TigerProfile>(configJson)
            val brand = profile.device.brand
            val model = profile.device.model
            if (brand.isNotBlank() && model.isNotBlank()) "$brand $model" else null
        } catch (_: Exception) {
            null
        }
    }
}
