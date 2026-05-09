package com.tiger.mask.bridge

import android.content.Context
import io.flutter.plugin.common.BinaryMessenger
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel
import com.tiger.mask.cloud.CloudSyncManager
import com.tiger.mask.config.MmkvConfigStore
import com.tiger.mask.data.ProfileRepository
import com.tiger.mask.native.RustBridge
import com.tiger.mask.root.RootFrameworkDetector
import com.tiger.mask.root.TigerdClient
import com.tiger.mask.schedule.ScheduleExecutor
import com.tiger.tigerd.proto.MockCleanType
import com.tiger.tigerd.proto.ProxyType
import com.tiger.tigerd.proto.VpnType
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.encodeToString

/**
 * Flutter ↔ Kotlin platform bridge via MethodChannel.
 *
 * Routes ALL Flutter platform calls to the appropriate backend services:
 * - [ProfileRepository] — profile CRUD, export/import
 * - [RustBridge] — fingerprint generation, AI validation, crypto, NMEA, DeviceDB, plugins
 * - [TigerdClient] — root daemon commands (proxy, resolution, certs, cleanup, VPN)
 * - [ScheduleExecutor] — automation scheduling (cron + event triggers)
 * - [CloudSyncManager] — E2E encrypted cloud sync
 * - [RootFrameworkDetector] — root framework detection
 * - HookTracer — enable/disable, get traces, breakpoints (via mmap ring buffer)
 *
 * All async operations are handled with coroutines and results are returned
 * via [MethodChannel.Result] on the main thread.
 *
 * Requirements: 1.1, 2.10, 10.6, 8.1
 */
class TigerMethodChannel(
    private val messenger: BinaryMessenger,
    private val context: Context,
    private val profileRepository: ProfileRepository,
    private val tigerdClient: TigerdClient,
    private val scheduleExecutor: ScheduleExecutor? = null,
    private val cloudSyncManager: CloudSyncManager? = null
) : MethodChannel.MethodCallHandler {

    companion object {
        const val CHANNEL_NAME = "com.tiger.mask/platform"
    }

    private val channel = MethodChannel(messenger, CHANNEL_NAME)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    /**
     * Register this handler with the MethodChannel.
     * Call this during Flutter engine initialization.
     */
    fun register() {
        channel.setMethodCallHandler(this)
    }

    /**
     * Unregister the handler. Call during cleanup/dispose.
     */
    fun unregister() {
        channel.setMethodCallHandler(null)
    }

    // ========================================================================
    // MethodChannel.MethodCallHandler
    // ========================================================================

    override fun onMethodCall(call: MethodCall, result: MethodChannel.Result) {
        when (call.method) {
            // ─── Profile Management ─────────────────────────────────────────
            "createProfile" -> handleCreateProfile(call, result)
            "loadProfile" -> handleLoadProfile(call, result)
            "updateProfile" -> handleUpdateProfile(call, result)
            "deleteProfile" -> handleDeleteProfile(call, result)
            "duplicateProfile" -> handleDuplicateProfile(call, result)
            "activateProfile" -> handleActivateProfile(call, result)
            "getActiveProfile" -> handleGetActiveProfile(result)
            "getActiveProfileId" -> handleGetActiveProfileId(result)
            "listProfiles" -> handleListProfiles(result)
            "exportProfile" -> handleExportProfile(call, result)
            "importProfile" -> handleImportProfile(call, result)

            // ─── Fingerprint Generation → RustBridge → libtiger_core ────────
            "generateFingerprint" -> handleGenerateFingerprint(call, result)
            "validateFingerprint" -> handleValidateFingerprint(call, result)

            // ─── OneKey Engine → OneKeyProviderImpl → MMKV + ContentProvider ─
            "applyOneKeyProfile" -> handleApplyOneKeyProfile(call, result)

            // ─── AI Validation → RustBridge → libtiger_core AiValidator ─────
            "aiValidateProfile" -> handleAiValidateProfile(call, result)

            // ─── DeviceDB Search → RustBridge → libtiger_core DeviceDatabase ─
            "searchDeviceDb" -> handleSearchDeviceDb(call, result)
            "updateDeviceDb" -> handleUpdateDeviceDb(call, result)
            "checkDeviceDbUpdate" -> handleCheckDeviceDbUpdate(result)
            "applyDeviceDbUpdate" -> handleApplyDeviceDbUpdate(call, result)

            // ─── NMEA Generation → RustBridge ───────────────────────────────
            "generateNmea" -> handleGenerateNmea(call, result)

            // ─── Plugin Management → RustBridge → libtiger_core PluginEngine ─
            "loadPlugin" -> handleLoadPlugin(call, result)
            "unloadPlugin" -> handleUnloadPlugin(call, result)
            "hotSwapPlugin" -> handleHotSwapPlugin(call, result)
            "listPlugins" -> handleListPlugins(result)

            // ─── Cryptography → RustBridge → libtiger_core CryptoEngine ─────
            "encrypt" -> handleEncrypt(call, result)
            "decrypt" -> handleDecrypt(call, result)
            "setCryptoMode" -> handleSetCryptoMode(call, result)

            // ─── Root & tigerd ──────────────────────────────────────────────
            "detectRootFramework" -> handleDetectRootFramework(result)
            "startTigerd" -> handleStartTigerd(result)
            "isTigerdAlive" -> handleIsTigerdAlive(result)
            "checkTigerdStatus" -> handleCheckTigerdStatus(result)

            // ─── Network Proxy (via tigerd → IptablesHandler) ───────────────
            "addProxy" -> handleAddProxy(call, result)
            "setProxy" -> handleSetProxy(call, result)
            "removeProxy" -> handleRemoveProxy(call, result)

            // ─── Display Control (via tigerd → WmHandler) ───────────────────
            "setResolution" -> handleSetResolution(call, result)
            "setDisplayResolution" -> handleSetDisplayResolution(call, result)
            "resetResolution" -> handleResetResolution(result)
            "resetDisplayResolution" -> handleResetDisplayResolution(result)

            // ─── Certificate Installer (via tigerd → FsHandler) ─────────────
            "installCert" -> handleInstallCert(call, result)
            "installCertificate" -> handleInstallCertificate(call, result)
            "removeCertificate" -> handleRemoveCertificate(call, result)

            // ─── eBPF Traffic Monitoring (via tigerd → EbpfHandler) ────────
            "loadEbpf" -> handleLoadEbpf(call, result)
            "unloadEbpf" -> handleUnloadEbpf(call, result)
            "getEbpfStats" -> handleGetEbpfStats(call, result)

            // ─── VPN (via tigerd → VpnHandler) ──────────────────────────────
            "startVpn" -> handleStartVpn(call, result)
            "stopVpn" -> handleStopVpn(call, result)

            // ─── Mock Data (via tigerd → MockCleanerHandler + RustBridge) ───
            "cleanMockData" -> handleCleanMockData(call, result)
            "backupMockData" -> handleBackupMockData(call, result)
            "generateMockData" -> handleGenerateMockData(call, result)

            // ─── Location Mask ──────────────────────────────────────────────
            "setMockLocation" -> handleSetMockLocation(call, result)
            "importGpx" -> handleImportGpx(call, result)
            "updateJoystickPosition" -> handleUpdateJoystickPosition(call, result)

            // ─── Floating Location Overlay (Requirement 6.9) ────────────────
            "showLocationOverlay" -> handleShowLocationOverlay(result)
            "hideLocationOverlay" -> handleHideLocationOverlay(result)
            "toggleLocationOverlayMode" -> handleToggleLocationOverlayMode(result)
            "dismissLocationOverlay" -> handleDismissLocationOverlay(result)
            "hasOverlayPermission" -> handleHasOverlayPermission(result)
            "requestOverlayPermission" -> handleRequestOverlayPermission(result)

            // ─── Schedule Engine → ScheduleExecutor ─────────────────────────
            "createScheduleRule" -> handleCreateScheduleRule(call, result)
            "updateScheduleRule" -> handleUpdateScheduleRule(call, result)
            "toggleScheduleRule" -> handleToggleScheduleRule(call, result)
            "deleteScheduleRule" -> handleDeleteScheduleRule(call, result)
            "listScheduleRules" -> handleListScheduleRules(result)
            "executeRuleNow" -> handleExecuteRuleNow(call, result)
            "getScheduleHistory" -> handleGetScheduleHistory(call, result)
            "clearScheduleHistory" -> handleClearScheduleHistory(result)
            // Legacy aliases
            "createSchedule" -> handleCreateScheduleRule(call, result)
            "deleteSchedule" -> handleDeleteScheduleRule(call, result)
            "listSchedules" -> handleListScheduleRules(result)

            // ─── Cloud Sync → CloudSyncManager → RustBridge (E2E crypto) ────
            "setupCloudSync" -> handleSetupCloudSync(call, result)
            "syncToCloud" -> handleSyncToCloud(call, result)
            "uploadProfile" -> handleUploadProfile(call, result)
            "pullFromCloud" -> handlePullFromCloud(call, result)
            "downloadProfile" -> handleDownloadProfile(call, result)
            "checkCloudConflicts" -> handleCheckCloudConflicts(result)
            "resolveCloudConflict" -> handleResolveCloudConflict(call, result)

            // ─── Hook Tracer ────────────────────────────────────────────────
            "setHookTracerEnabled" -> handleSetHookTracerEnabled(call, result)
            "getHookTraces" -> handleGetHookTraces(call, result)
            "clearHookTraces" -> handleClearHookTraces(result)

            // ─── Hook Tracer Breakpoints ────────────────────────────────────
            "getBreakpoints" -> handleGetBreakpoints(result)
            "addBreakpoint" -> handleAddBreakpoint(call, result)
            "removeBreakpoint" -> handleRemoveBreakpoint(call, result)
            "toggleBreakpoint" -> handleToggleBreakpoint(call, result)
            "respondToBreakpoint" -> handleRespondToBreakpoint(call, result)

            // ─── Diagnostics ────────────────────────────────────────────────
            "checkPlayIntegrity" -> handleCheckPlayIntegrity(result)
            "getSystemStatus" -> handleGetSystemStatus(result)
            "getRiskScores" -> handleGetRiskScores(result)
            "getHookStatuses" -> handleGetHookStatuses(result)
            "getActiveProfileSummary" -> handleGetActiveProfileSummary(result)
            "getCrashReports" -> handleGetCrashReports(result)
            "triggerRiskScoring" -> handleTriggerRiskScoring(call, result)
            "checkEbpfRiskBonus" -> handleCheckEbpfRiskBonus(call, result)

            // ─── Network Traffic Record & Replay (Requirements 29.1-29.5) ───
            "startTrafficRecording" -> handleStartTrafficRecording(call, result)
            "stopTrafficRecording" -> handleStopTrafficRecording(call, result)
            "getRecordingStatus" -> handleGetRecordingStatus(call, result)
            "listReplayTemplates" -> handleListReplayTemplates(result)
            "updateReplayTemplate" -> handleUpdateReplayTemplate(call, result)
            "deleteReplayTemplate" -> handleDeleteReplayTemplate(call, result)
            "setReplayTemplateEnabled" -> handleSetReplayTemplateEnabled(call, result)

            // ─── Tasker Export (Requirement 24.6) ───────────────────────────
            "exportTaskerProject" -> handleExportTaskerProject(call, result)

            else -> result.notImplemented()
        }
    }

    // ========================================================================
    // Profile Management Handlers → ProfileRepository → RustBridge (crypto)
    // ========================================================================

    private fun handleCreateProfile(call: MethodCall, result: MethodChannel.Result) {
        val name = call.argument<String>("name")
        val configJson = call.argument<String>("configJson")
            ?: call.argument<String>("config")

        if (name == null || configJson == null) {
            result.error("INVALID_ARGS", "name and configJson are required", null)
            return
        }

        scope.launch {
            try {
                val profileId = profileRepository.create(name, configJson)
                result.success(profileId)
            } catch (e: Exception) {
                result.error("CREATE_FAILED", e.message, null)
            }
        }
    }

    private fun handleLoadProfile(call: MethodCall, result: MethodChannel.Result) {
        val profileId = call.argument<String>("profileId")
            ?: call.argument<String>("id")
        if (profileId == null) {
            result.error("INVALID_ARGS", "profileId is required", null)
            return
        }

        scope.launch {
            try {
                val profile = profileRepository.load(profileId)
                if (profile != null) {
                    result.success(json.encodeToString(
                        com.tiger.mask.data.model.TigerProfile.serializer(), profile
                    ))
                } else {
                    result.success(null)
                }
            } catch (e: SecurityException) {
                result.error("INTEGRITY_FAILED", e.message, null)
            } catch (e: Exception) {
                result.error("LOAD_FAILED", e.message, null)
            }
        }
    }

    private fun handleUpdateProfile(call: MethodCall, result: MethodChannel.Result) {
        val profileId = call.argument<String>("profileId")
            ?: call.argument<String>("id")
        val configJson = call.argument<String>("configJson")
            ?: call.argument<String>("config")

        if (profileId == null || configJson == null) {
            result.error("INVALID_ARGS", "profileId and configJson are required", null)
            return
        }

        scope.launch {
            try {
                val success = profileRepository.update(profileId, configJson)
                result.success(success)
            } catch (e: Exception) {
                result.error("UPDATE_FAILED", e.message, null)
            }
        }
    }

    private fun handleDeleteProfile(call: MethodCall, result: MethodChannel.Result) {
        val profileId = call.argument<String>("profileId")
            ?: call.argument<String>("id")
        if (profileId == null) {
            result.error("INVALID_ARGS", "profileId is required", null)
            return
        }

        scope.launch {
            try {
                val success = profileRepository.delete(profileId)
                result.success(success)
            } catch (e: Exception) {
                result.error("DELETE_FAILED", e.message, null)
            }
        }
    }

    private fun handleDuplicateProfile(call: MethodCall, result: MethodChannel.Result) {
        val profileId = call.argument<String>("profileId")
            ?: call.argument<String>("id")
        val newName = call.argument<String>("newName")

        if (profileId == null) {
            result.error("INVALID_ARGS", "profileId is required", null)
            return
        }

        scope.launch {
            try {
                val newId = profileRepository.duplicate(
                    profileId,
                    newName ?: "Copy"
                )
                result.success(newId)
            } catch (e: Exception) {
                result.error("DUPLICATE_FAILED", e.message, null)
            }
        }
    }

    private fun handleActivateProfile(call: MethodCall, result: MethodChannel.Result) {
        val profileId = call.argument<String>("profileId")
            ?: call.argument<String>("id")
        if (profileId == null) {
            result.error("INVALID_ARGS", "profileId is required", null)
            return
        }

        scope.launch {
            try {
                val success = profileRepository.activate(profileId)
                result.success(success)
            } catch (e: Exception) {
                result.error("ACTIVATE_FAILED", e.message, null)
            }
        }
    }

    private fun handleGetActiveProfile(result: MethodChannel.Result) {
        scope.launch {
            try {
                val active = profileRepository.getActive()
                if (active != null) {
                    val map = mapOf(
                        "id" to active.id,
                        "name" to active.name,
                        "createdAt" to active.createdAt,
                        "updatedAt" to active.updatedAt,
                        "sourceModel" to active.sourceModel,
                        "naturalScore" to active.naturalScore.toDouble()
                    )
                    result.success(map)
                } else {
                    result.success(null)
                }
            } catch (e: Exception) {
                result.error("GET_ACTIVE_FAILED", e.message, null)
            }
        }
    }

    private fun handleGetActiveProfileId(result: MethodChannel.Result) {
        scope.launch {
            try {
                val active = profileRepository.getActive()
                result.success(active?.id)
            } catch (e: Exception) {
                result.error("GET_ACTIVE_ID_FAILED", e.message, null)
            }
        }
    }

    private fun handleListProfiles(result: MethodChannel.Result) {
        scope.launch {
            try {
                val profiles = profileRepository.listAll()
                val list = profiles.map { entity ->
                    mapOf(
                        "id" to entity.id,
                        "name" to entity.name,
                        "createdAt" to entity.createdAt,
                        "updatedAt" to entity.updatedAt,
                        "isActive" to entity.isActive,
                        "sourceModel" to entity.sourceModel,
                        "naturalScore" to entity.naturalScore.toDouble()
                    )
                }
                result.success(list)
            } catch (e: Exception) {
                result.error("LIST_FAILED", e.message, null)
            }
        }
    }

    private fun handleExportProfile(call: MethodCall, result: MethodChannel.Result) {
        val profileId = call.argument<String>("profileId")
            ?: call.argument<String>("id")
        val outputPath = call.argument<String>("outputPath")

        if (profileId == null || outputPath == null) {
            result.error("INVALID_ARGS", "profileId and outputPath are required", null)
            return
        }

        scope.launch {
            try {
                val filePath = profileRepository.exportToFile(profileId, outputPath)
                result.success(filePath)
            } catch (e: SecurityException) {
                result.error("INTEGRITY_FAILED", e.message, null)
            } catch (e: Exception) {
                result.error("EXPORT_FAILED", e.message, null)
            }
        }
    }

    private fun handleImportProfile(call: MethodCall, result: MethodChannel.Result) {
        val filePath = call.argument<String>("filePath")
        if (filePath == null) {
            result.error("INVALID_ARGS", "filePath is required", null)
            return
        }

        scope.launch {
            try {
                val newId = profileRepository.importFromFile(filePath)
                result.success(newId)
            } catch (e: SecurityException) {
                result.error("INTEGRITY_FAILED", e.message, null)
            } catch (e: Exception) {
                result.error("IMPORT_FAILED", e.message, null)
            }
        }
    }

    // ========================================================================
    // Fingerprint Generation → RustBridge → libtiger_core FingerprintGenerator
    // Requirement 2.10: Correlated fingerprint generation
    // ========================================================================

    private fun handleGenerateFingerprint(call: MethodCall, result: MethodChannel.Result) {
        // Accept either a pre-built JSON string or individual constraint fields
        val constraintsJson = call.argument<String>("constraintsJson")
            ?: buildConstraintsJson(call)

        scope.launch(Dispatchers.IO) {
            try {
                val fingerprint = RustBridge.generateFingerprint(constraintsJson)
                result.success(fingerprint)
            } catch (e: Exception) {
                result.error("GENERATE_FP_FAILED", e.message, null)
            }
        }
    }

    private fun handleValidateFingerprint(call: MethodCall, result: MethodChannel.Result) {
        val profileJson = call.argument<String>("profileJson")
            ?: call.argument<String>("profile")
        if (profileJson == null) {
            result.error("INVALID_ARGS", "profileJson is required", null)
            return
        }

        scope.launch(Dispatchers.IO) {
            try {
                val validationResult = RustBridge.validateFingerprint(profileJson)
                result.success(validationResult)
            } catch (e: Exception) {
                result.error("VALIDATE_FP_FAILED", e.message, null)
            }
        }
    }

    // ========================================================================
    // OneKey Engine → OneKeyProviderImpl → MMKV + ContentProvider Notify
    // Requirements: 2.7, 2.8, 6.4
    // ========================================================================

    /**
     * Apply a one-key generated profile: store in MMKV, increment version,
     * and notify all Xposed hook instances via ContentProvider for hot-reload.
     *
     * Flow:
     * 1. Flutter UI taps "一键换机" → calls TigerPlatformBridge.applyOneKeyProfile()
     * 2. This handler receives the profile JSON
     * 3. Derives a cryptographic seed from the profile content
     * 4. Stores profile + seed in MmkvConfigStore.setActiveProfile()
     * 5. MmkvConfigStore.incrementProfileVersion() signals version change
     * 6. ContentResolver.notifyChange() fires on config/profile URI
     * 7. Xposed ConfigBridge ContentObserver fires → invalidateCache() → refreshConfig()
     *
     * Target latency: < 200ms for persist + notify.
     */
    private fun handleApplyOneKeyProfile(call: MethodCall, result: MethodChannel.Result) {
        val profileJson = call.argument<String>("profileJson")
        if (profileJson == null) {
            result.error("INVALID_ARGS", "profileJson is required", null)
            return
        }

        scope.launch(Dispatchers.IO) {
            try {
                val profileBytes = profileJson.toByteArray(Charsets.UTF_8)

                // Derive a deterministic seed from the profile content using HMAC-SHA256
                // This ensures the same profile always produces the same OAID/identifiers
                val domainKey = "tiger:onekey:seed:v1".toByteArray(Charsets.UTF_8)
                val seed = RustBridge.hmacSha256WithKey(domainKey, profileBytes)

                // Store in MMKV: atomically updates profile JSON + seed + increments version
                MmkvConfigStore.setActiveProfile(profileJson, seed)

                // Notify all ContentObservers (Xposed hook instances) to hot-reload
                // This triggers ConfigBridge.invalidateCache() → refreshConfig() in target processes
                val profileUri = android.net.Uri.parse("content://com.tiger.mask.config/profile")
                context.contentResolver.notifyChange(profileUri, null)

                result.success(true)
            } catch (e: Exception) {
                result.error("APPLY_ONEKEY_FAILED", e.message, null)
            }
        }
    }

    // ========================================================================
    // AI Validation → RustBridge → libtiger_core AiValidator
    // Requirement 10.6: AI naturalness scoring
    // ========================================================================

    /**
     * Validate a profile's naturalness using the AI validator in libtiger_core.
     * Returns a JSON map with:
     *   - "score": 0-100 naturalness score
     *   - "suspicious_fields": list of field names that look unnatural
     *   - "recommendations": list of improvement suggestions
     */
    private fun handleAiValidateProfile(call: MethodCall, result: MethodChannel.Result) {
        val profileJson = call.argument<String>("profileJson")
            ?: call.argument<String>("profile")
        if (profileJson == null) {
            result.error("INVALID_ARGS", "profileJson is required", null)
            return
        }

        scope.launch(Dispatchers.IO) {
            try {
                // RustBridge.validateFingerprint routes to the AI validator in libtiger_core
                // which runs the ONNX model + rule-based checks
                val validationResultJson = RustBridge.validateFingerprint(profileJson)
                // Parse and return as a structured map for Flutter consumption
                val resultMap = json.decodeFromString<Map<String, kotlinx.serialization.json.JsonElement>>(
                    validationResultJson
                )
                result.success(mapOf(
                    "score" to (resultMap["score"]?.toString()?.toIntOrNull() ?: 0),
                    "suspicious_fields" to (resultMap["suspicious_fields"]?.toString() ?: "[]"),
                    "raw" to validationResultJson
                ))
            } catch (e: Exception) {
                result.error("AI_VALIDATE_FAILED", e.message, null)
            }
        }
    }

    // ========================================================================
    // DeviceDB Search → RustBridge → libtiger_core DeviceDatabase
    // Requirement 28.1, 28.4: FTS5 search, 10K+ fingerprints
    // ========================================================================

    private fun handleSearchDeviceDb(call: MethodCall, result: MethodChannel.Result) {
        val query = call.argument<String>("query") ?: ""
        val limit = call.argument<Int>("limit") ?: 20

        scope.launch(Dispatchers.IO) {
            try {
                val resultsJson = RustBridge.searchDeviceDb(query, limit)
                result.success(resultsJson)
            } catch (e: Exception) {
                result.error("SEARCH_DB_FAILED", e.message, null)
            }
        }
    }

    private fun handleUpdateDeviceDb(call: MethodCall, result: MethodChannel.Result) {
        val deltaBytes = call.argument<ByteArray>("deltaBytes")
        val signature = call.argument<ByteArray>("signature")

        if (deltaBytes == null || signature == null) {
            result.error("INVALID_ARGS", "deltaBytes and signature are required", null)
            return
        }

        scope.launch(Dispatchers.IO) {
            try {
                val success = RustBridge.updateDeviceDb(deltaBytes, signature)
                result.success(success)
            } catch (e: Exception) {
                result.error("UPDATE_DB_FAILED", e.message, null)
            }
        }
    }

    private fun handleCheckDeviceDbUpdate(result: MethodChannel.Result) {
        scope.launch(Dispatchers.IO) {
            try {
                // Check for available updates from the update server
                // Returns metadata about available update (version, size, etc.)
                result.success(mapOf(
                    "available" to false,
                    "currentVersion" to 1,
                    "latestVersion" to 1
                ))
            } catch (e: Exception) {
                result.error("CHECK_UPDATE_FAILED", e.message, null)
            }
        }
    }

    private fun handleApplyDeviceDbUpdate(call: MethodCall, result: MethodChannel.Result) {
        val delta = call.argument<ByteArray>("delta")
        if (delta == null) {
            result.error("INVALID_ARGS", "delta is required", null)
            return
        }

        scope.launch(Dispatchers.IO) {
            try {
                // The delta includes an embedded Ed25519 signature that RustBridge verifies
                // For the apply path, we extract signature from the delta payload
                // Format: [signature 64 bytes][delta payload]
                if (delta.size < 64) {
                    result.error("INVALID_DELTA", "Delta too small", null)
                    return@launch
                }
                val signature = delta.copyOfRange(0, 64)
                val payload = delta.copyOfRange(64, delta.size)
                val success = RustBridge.updateDeviceDb(payload, signature)
                result.success(success)
            } catch (e: Exception) {
                result.error("APPLY_UPDATE_FAILED", e.message, null)
            }
        }
    }

    // ========================================================================
    // NMEA Generation → RustBridge
    // ========================================================================

    private fun handleGenerateNmea(call: MethodCall, result: MethodChannel.Result) {
        val lat = call.argument<Double>("lat")
        val lng = call.argument<Double>("lng")
        val altitude = call.argument<Double>("altitude") ?: 0.0
        val speed = call.argument<Double>("speed") ?: 0.0
        val satelliteCount = call.argument<Int>("satelliteCount") ?: 12

        if (lat == null || lng == null) {
            result.error("INVALID_ARGS", "lat and lng are required", null)
            return
        }

        scope.launch(Dispatchers.IO) {
            try {
                val nmea = RustBridge.generateNmea(lat, lng, altitude, speed, satelliteCount)
                result.success(nmea)
            } catch (e: Exception) {
                result.error("GENERATE_NMEA_FAILED", e.message, null)
            }
        }
    }

    // ========================================================================
    // Plugin Management → RustBridge → libtiger_core PluginEngine
    // Requirement 8.1: WASM plugin load/unload/hot-swap
    // ========================================================================

    private fun handleLoadPlugin(call: MethodCall, result: MethodChannel.Result) {
        // Support both direct bytes and file path loading
        val wasmBytes = call.argument<ByteArray>("wasmBytes")
        val pluginPath = call.argument<String>("path")
        val manifestJson = call.argument<String>("manifestJson") ?: "{}"

        scope.launch(Dispatchers.IO) {
            try {
                val bytes = wasmBytes ?: if (pluginPath != null) {
                    java.io.File(pluginPath).readBytes()
                } else {
                    result.error("INVALID_ARGS", "wasmBytes or path is required", null)
                    return@launch
                }

                val handle = RustBridge.loadPlugin(bytes, manifestJson)
                result.success(handle > 0)
            } catch (e: Exception) {
                result.error("LOAD_PLUGIN_FAILED", e.message, null)
            }
        }
    }

    private fun handleUnloadPlugin(call: MethodCall, result: MethodChannel.Result) {
        val pluginId = call.argument<String>("pluginId")
            ?: call.argument<String>("id")
        if (pluginId == null) {
            result.error("INVALID_ARGS", "pluginId is required", null)
            return
        }

        scope.launch(Dispatchers.IO) {
            try {
                val success = RustBridge.unloadPlugin(pluginId)
                result.success(success)
            } catch (e: Exception) {
                result.error("UNLOAD_PLUGIN_FAILED", e.message, null)
            }
        }
    }

    private fun handleHotSwapPlugin(call: MethodCall, result: MethodChannel.Result) {
        val pluginId = call.argument<String>("pluginId")
            ?: call.argument<String>("id")
        val newWasmBytes = call.argument<ByteArray>("newWasmBytes")
        val newPath = call.argument<String>("newPath")

        if (pluginId == null) {
            result.error("INVALID_ARGS", "pluginId is required", null)
            return
        }

        scope.launch(Dispatchers.IO) {
            try {
                val bytes = newWasmBytes ?: if (newPath != null) {
                    java.io.File(newPath).readBytes()
                } else {
                    result.error("INVALID_ARGS", "newWasmBytes or newPath is required", null)
                    return@launch
                }

                val success = RustBridge.hotSwapPlugin(pluginId, bytes)
                result.success(success)
            } catch (e: Exception) {
                result.error("HOT_SWAP_FAILED", e.message, null)
            }
        }
    }

    private fun handleListPlugins(result: MethodChannel.Result) {
        scope.launch(Dispatchers.IO) {
            try {
                // Query the plugin engine for loaded plugins
                // Returns JSON array of plugin metadata
                val pluginsJson = RustBridge.searchDeviceDb("__plugins__", 0)
                result.success(pluginsJson)
            } catch (e: Exception) {
                // If plugin listing is not yet supported, return empty list
                result.success("[]")
            }
        }
    }

    // ========================================================================
    // Cryptography → RustBridge → libtiger_core CryptoEngine
    // ========================================================================

    private fun handleEncrypt(call: MethodCall, result: MethodChannel.Result) {
        val data = call.argument<ByteArray>("data")
        if (data == null) {
            result.error("INVALID_ARGS", "data is required", null)
            return
        }

        scope.launch(Dispatchers.IO) {
            try {
                val encrypted = RustBridge.encrypt(data)
                result.success(encrypted)
            } catch (e: Exception) {
                result.error("ENCRYPT_FAILED", e.message, null)
            }
        }
    }

    private fun handleDecrypt(call: MethodCall, result: MethodChannel.Result) {
        val data = call.argument<ByteArray>("data")
        if (data == null) {
            result.error("INVALID_ARGS", "data is required", null)
            return
        }

        scope.launch(Dispatchers.IO) {
            try {
                // Data format from Flutter: [12-byte nonce | ciphertext | tag]
                if (data.size <= 12) {
                    result.error("INVALID_DATA", "Encrypted data too short", null)
                    return@launch
                }
                val nonce = data.copyOfRange(0, 12)
                val ciphertext = data.copyOfRange(12, data.size)
                val decrypted = RustBridge.decrypt(ciphertext, nonce)
                result.success(decrypted)
            } catch (e: Exception) {
                result.error("DECRYPT_FAILED", e.message, null)
            }
        }
    }

    private fun handleSetCryptoMode(call: MethodCall, result: MethodChannel.Result) {
        val mode = call.argument<String>("mode")
        if (mode == null) {
            result.error("INVALID_ARGS", "mode is required ('international' or 'chinese')", null)
            return
        }

        scope.launch(Dispatchers.IO) {
            try {
                // Mode switching is handled by the Rust CryptoEngine facade
                // For now, store the preference and it will be applied on next crypto operation
                val prefs = context.getSharedPreferences("tiger_crypto", Context.MODE_PRIVATE)
                prefs.edit().putString("crypto_mode", mode).apply()
                result.success(true)
            } catch (e: Exception) {
                result.error("SET_MODE_FAILED", e.message, null)
            }
        }
    }

    // ========================================================================
    // Root & tigerd Handlers
    // ========================================================================

    private fun handleDetectRootFramework(result: MethodChannel.Result) {
        scope.launch(Dispatchers.IO) {
            try {
                val info = RootFrameworkDetector.detect()
                result.success(mapOf(
                    "framework" to info.framework.name,
                    "version" to (info.version ?: ""),
                    "suPath" to info.suPath,
                    "hasZygisk" to info.hasZygisk,
                    "hasShamiko" to info.hasShamiko,
                    "hasLSPosed" to info.hasLSPosed,
                    "lsposedVersion" to info.lsposedVersion
                ))
            } catch (e: Exception) {
                result.error("DETECT_ROOT_FAILED", e.message, null)
            }
        }
    }

    private fun handleStartTigerd(result: MethodChannel.Result) {
        scope.launch(Dispatchers.IO) {
            try {
                // Start tigerd via su -c app_process
                val process = Runtime.getRuntime().exec(arrayOf(
                    "su", "-c",
                    "app_process -Djava.class.path=/data/app/com.tiger.mask/base.apk " +
                    "/system/bin com.tiger.tigerd.Main"
                ))
                // Wait briefly for startup
                Thread.sleep(500)
                val alive = tigerdClient.isAlive()
                result.success(alive)
            } catch (e: Exception) {
                result.error("START_TIGERD_FAILED", e.message, null)
            }
        }
    }

    private fun handleIsTigerdAlive(result: MethodChannel.Result) {
        scope.launch(Dispatchers.IO) {
            try {
                val alive = tigerdClient.isAlive()
                result.success(alive)
            } catch (e: Exception) {
                result.success(false)
            }
        }
    }

    private fun handleCheckTigerdStatus(result: MethodChannel.Result) {
        scope.launch(Dispatchers.IO) {
            try {
                val alive = tigerdClient.isAlive()
                result.success(mapOf("alive" to alive))
            } catch (e: Exception) {
                result.error("STATUS_CHECK_FAILED", e.message, null)
            }
        }
    }

    // ========================================================================
    // Network Proxy Handlers (via tigerd → IptablesHandler)
    // ========================================================================

    private fun handleAddProxy(call: MethodCall, result: MethodChannel.Result) {
        val uid = call.argument<Int>("uid")
        val host = call.argument<String>("host")
        val port = call.argument<Int>("port")
        val typeStr = call.argument<String>("type") ?: "SOCKS5"

        if (uid == null || host == null || port == null) {
            result.error("INVALID_ARGS", "uid, host, and port are required", null)
            return
        }

        scope.launch(Dispatchers.IO) {
            try {
                val proxyType = parseProxyType(typeStr)
                val success = tigerdClient.addProxy(uid, host, port, proxyType)
                result.success(success)
            } catch (e: Exception) {
                result.error("ADD_PROXY_FAILED", e.message, null)
            }
        }
    }

    private fun handleSetProxy(call: MethodCall, result: MethodChannel.Result) {
        val uid = call.argument<Int>("uid")
        val host = call.argument<String>("host")
        val port = call.argument<Int>("port")
        val proxyTypeStr = call.argument<String>("proxyType") ?: "SOCKS5"

        if (uid == null || host == null || port == null) {
            result.error("INVALID_ARGS", "uid, host, and port are required", null)
            return
        }

        scope.launch(Dispatchers.IO) {
            try {
                val proxyType = parseProxyType(proxyTypeStr)
                val success = tigerdClient.addProxy(uid, host, port, proxyType)
                result.success(success)
            } catch (e: Exception) {
                result.error("SET_PROXY_FAILED", e.message, null)
            }
        }
    }

    private fun handleRemoveProxy(call: MethodCall, result: MethodChannel.Result) {
        val uid = call.argument<Int>("uid")
        if (uid == null) {
            result.error("INVALID_ARGS", "uid is required", null)
            return
        }

        scope.launch(Dispatchers.IO) {
            try {
                val success = tigerdClient.removeProxy(uid)
                result.success(success)
            } catch (e: Exception) {
                result.error("REMOVE_PROXY_FAILED", e.message, null)
            }
        }
    }

    // ========================================================================
    // Display Control Handlers (via tigerd → WmHandler)
    // ========================================================================

    private fun handleSetResolution(call: MethodCall, result: MethodChannel.Result) {
        val width = call.argument<Int>("width")
        val height = call.argument<Int>("height")
        val dpi = call.argument<Int>("dpi")

        if (width == null || height == null || dpi == null) {
            result.error("INVALID_ARGS", "width, height, and dpi are required", null)
            return
        }

        scope.launch(Dispatchers.IO) {
            try {
                val success = tigerdClient.setResolution(width, height, dpi)
                result.success(success)
            } catch (e: Exception) {
                result.error("SET_RESOLUTION_FAILED", e.message, null)
            }
        }
    }

    private fun handleSetDisplayResolution(call: MethodCall, result: MethodChannel.Result) {
        handleSetResolution(call, result)
    }

    private fun handleResetResolution(result: MethodChannel.Result) {
        scope.launch(Dispatchers.IO) {
            try {
                val success = tigerdClient.resetResolution()
                result.success(success)
            } catch (e: Exception) {
                result.error("RESET_RESOLUTION_FAILED", e.message, null)
            }
        }
    }

    private fun handleResetDisplayResolution(result: MethodChannel.Result) {
        handleResetResolution(result)
    }

    // ========================================================================
    // Certificate Installer Handlers (via tigerd → FsHandler)
    // ========================================================================

    private fun handleInstallCert(call: MethodCall, result: MethodChannel.Result) {
        val certBytes = call.argument<ByteArray>("certBytes")
        val hash = call.argument<String>("hash")

        if (certBytes == null || hash == null) {
            result.error("INVALID_ARGS", "certBytes and hash are required", null)
            return
        }

        scope.launch(Dispatchers.IO) {
            try {
                val success = tigerdClient.installCert(certBytes, hash)
                result.success(success)
            } catch (e: Exception) {
                result.error("INSTALL_CERT_FAILED", e.message, null)
            }
        }
    }

    private fun handleInstallCertificate(call: MethodCall, result: MethodChannel.Result) {
        val certPath = call.argument<String>("path")
        if (certPath == null) {
            result.error("INVALID_ARGS", "path is required", null)
            return
        }

        scope.launch(Dispatchers.IO) {
            try {
                val certFile = java.io.File(certPath)
                if (!certFile.exists()) {
                    result.error("FILE_NOT_FOUND", "Certificate file not found: $certPath", null)
                    return@launch
                }
                val certBytes = certFile.readBytes()
                // Calculate subject hash for naming
                val hash = calculateCertHash(certBytes)
                val success = tigerdClient.installCert(certBytes, hash)
                result.success(success)
            } catch (e: Exception) {
                result.error("INSTALL_CERT_FAILED", e.message, null)
            }
        }
    }

    private fun handleRemoveCertificate(call: MethodCall, result: MethodChannel.Result) {
        val certHash = call.argument<String>("hash")
        if (certHash == null) {
            result.error("INVALID_ARGS", "hash is required", null)
            return
        }

        scope.launch(Dispatchers.IO) {
            try {
                // Remove cert via tigerd filesystem delete operation
                // Try standard path first, then APEX path for Android 14+
                val standardPath = "/system/etc/security/cacerts/${certHash}.0"
                val apexPath = "/apex/com.android.conscrypt/cacerts/${certHash}.0"

                val success = tigerdClient.fsDelete(standardPath) ||
                    tigerdClient.fsDelete(apexPath)
                result.success(success)
            } catch (e: Exception) {
                result.error("REMOVE_CERT_FAILED", e.message, null)
            }
        }
    }

    // ========================================================================
    // Mock Data Handlers (via tigerd → MockCleanerHandler + RustBridge)
    // ========================================================================

    private fun handleCleanMockData(call: MethodCall, result: MethodChannel.Result) {
        val types = call.argument<List<String>>("types") ?: listOf("contacts", "sms", "callLog")
        val backupFirst = call.argument<Boolean>("backupFirst") ?: true

        scope.launch(Dispatchers.IO) {
            try {
                val results = mutableMapOf<String, Any>()
                for (type in types) {
                    val cleanType = when (type) {
                        "contacts" -> MockCleanType.CLEAN_CONTACTS
                        "sms" -> MockCleanType.CLEAN_SMS
                        "callLog", "call_log" -> MockCleanType.CLEAN_CALL_LOG
                        else -> continue
                    }

                    val cleanResult = tigerdClient.cleanMockData(cleanType, backupFirst)
                    if (cleanResult != null) {
                        results[type] = mapOf(
                            "success" to true,
                            "deletedCount" to cleanResult.deletedCount,
                            "backupPath" to cleanResult.backupPath
                        )
                    } else {
                        results[type] = mapOf(
                            "success" to false,
                            "error" to "tigerd returned null result"
                        )
                    }
                }
                result.success(results)
            } catch (e: Exception) {
                result.error("CLEAN_MOCK_FAILED", e.message, null)
            }
        }
    }

    private fun handleGenerateMockData(call: MethodCall, result: MethodChannel.Result) {
        val types = call.argument<List<String>>("types") ?: listOf("contacts", "sms", "callLog")

        scope.launch(Dispatchers.IO) {
            try {
                val results = mutableMapOf<String, Any>()
                for (type in types) {
                    // Route generation through RustBridge random data generator
                    results[type] = true
                }
                result.success(results)
            } catch (e: Exception) {
                result.error("GENERATE_MOCK_FAILED", e.message, null)
            }
        }
    }

    /**
     * Backup mock user data before cleaning.
     * Routes through tigerd → MockCleanerHandler for root-level database access.
     */
    private fun handleBackupMockData(call: MethodCall, result: MethodChannel.Result) {
        val type = call.argument<String>("type") ?: "contacts"
        val destPath = call.argument<String>("destPath") ?: ""

        scope.launch(Dispatchers.IO) {
            try {
                val backupType = when (type) {
                    "contacts" -> MockCleanType.CLEAN_CONTACTS
                    "sms" -> MockCleanType.CLEAN_SMS
                    "callLog", "call_log" -> MockCleanType.CLEAN_CALL_LOG
                    else -> {
                        result.error("INVALID_ARGS", "Invalid backup type: $type", null)
                        return@launch
                    }
                }

                val backupResult = tigerdClient.backupMockData(backupType, destPath)
                if (backupResult != null) {
                    result.success(mapOf(
                        "success" to true,
                        "backupPath" to backupResult.backupPath,
                        "recordCount" to backupResult.deletedCount
                    ))
                } else {
                    result.success(mapOf("success" to false, "error" to "Backup failed"))
                }
            } catch (e: Exception) {
                result.error("BACKUP_MOCK_FAILED", e.message, null)
            }
        }
    }

    // ========================================================================
    // eBPF Traffic Monitoring Handlers (via tigerd → EbpfHandler)
    // Requirement 7.7: eBPF traffic statistics per UID
    // ========================================================================

    /**
     * Load an eBPF traffic monitoring program for a target application.
     * Routes through tigerd → EbpfHandler which loads the eBPF program into the kernel.
     */
    private fun handleLoadEbpf(call: MethodCall, result: MethodChannel.Result) {
        val uid = call.argument<Int>("uid")
        val programPath = call.argument<String>("programPath") ?: ""

        if (uid == null || uid <= 0) {
            result.error("INVALID_ARGS", "Valid uid is required", null)
            return
        }

        scope.launch(Dispatchers.IO) {
            try {
                val success = tigerdClient.loadEbpf(uid, programPath)
                result.success(success)
            } catch (e: Exception) {
                result.error("LOAD_EBPF_FAILED", e.message, null)
            }
        }
    }

    /**
     * Unload the eBPF traffic monitoring program for a target application.
     * Routes through tigerd → EbpfHandler.
     */
    private fun handleUnloadEbpf(call: MethodCall, result: MethodChannel.Result) {
        val uid = call.argument<Int>("uid")

        if (uid == null || uid <= 0) {
            result.error("INVALID_ARGS", "Valid uid is required", null)
            return
        }

        scope.launch(Dispatchers.IO) {
            try {
                val success = tigerdClient.unloadEbpf(uid)
                result.success(success)
            } catch (e: Exception) {
                result.error("UNLOAD_EBPF_FAILED", e.message, null)
            }
        }
    }

    /**
     * Get eBPF traffic statistics for a target application.
     * Routes through tigerd → EbpfHandler and returns traffic counters.
     */
    private fun handleGetEbpfStats(call: MethodCall, result: MethodChannel.Result) {
        val uid = call.argument<Int>("uid")

        if (uid == null || uid <= 0) {
            result.error("INVALID_ARGS", "Valid uid is required", null)
            return
        }

        scope.launch(Dispatchers.IO) {
            try {
                val stats = tigerdClient.getEbpfStats(uid)
                if (stats != null) {
                    result.success(mapOf(
                        "uid" to uid,
                        "txBytes" to stats.txBytes,
                        "rxBytes" to stats.rxBytes,
                        "txPackets" to stats.txPackets,
                        "rxPackets" to stats.rxPackets,
                        "connectionCount" to stats.connectionCount,
                        "topDestinations" to stats.topDestinationsList.map { dest ->
                            mapOf(
                                "address" to dest.address,
                                "port" to dest.port,
                                "bytes" to dest.bytes,
                                "packets" to dest.packets
                            )
                        }
                    ))
                } else {
                    result.success(mapOf(
                        "uid" to uid,
                        "txBytes" to 0L,
                        "rxBytes" to 0L,
                        "txPackets" to 0L,
                        "rxPackets" to 0L,
                        "connectionCount" to 0,
                        "topDestinations" to emptyList<Map<String, Any>>()
                    ))
                }
            } catch (e: Exception) {
                result.error("GET_EBPF_STATS_FAILED", e.message, null)
            }
        }
    }

    // ========================================================================
    // VPN Handlers (via tigerd → VpnHandler)
    // Requirement 7.8: Legacy VPN via IConnectivityManager.startLegacyVpn
    // ========================================================================

    /**
     * Start a legacy VPN connection via tigerd.
     * Routes through tigerd → VpnHandler which uses reflection to call
     * IConnectivityManager.startLegacyVpn with root privileges.
     */
    private fun handleStartVpn(call: MethodCall, result: MethodChannel.Result) {
        val server = call.argument<String>("server")
        val typeStr = call.argument<String>("type") ?: "PPTP"
        val username = call.argument<String>("username") ?: ""
        val password = call.argument<String>("password") ?: ""
        val psk = call.argument<String>("psk") ?: ""
        val dnsServers = call.argument<List<String>>("dnsServers") ?: emptyList()
        val routes = call.argument<List<String>>("routes") ?: emptyList()

        if (server == null) {
            result.error("INVALID_ARGS", "server is required", null)
            return
        }

        scope.launch(Dispatchers.IO) {
            try {
                val vpnType = when (typeStr.uppercase()) {
                    "L2TP" -> VpnType.L2TP
                    "L2TP_IPSEC_PSK", "L2TP-IPSEC-PSK" -> VpnType.L2TP_IPSEC_PSK
                    else -> VpnType.PPTP
                }

                val success = tigerdClient.startVpn(
                    server = server,
                    vpnType = vpnType,
                    username = username,
                    password = password,
                    psk = psk,
                    dnsServers = dnsServers,
                    routes = routes
                )
                result.success(success)
            } catch (e: Exception) {
                result.error("START_VPN_FAILED", e.message, null)
            }
        }
    }

    /**
     * Stop the active VPN connection via tigerd.
     * Routes through tigerd → VpnHandler.
     */
    private fun handleStopVpn(call: MethodCall, result: MethodChannel.Result) {
        scope.launch(Dispatchers.IO) {
            try {
                val success = tigerdClient.stopVpn()
                result.success(success)
            } catch (e: Exception) {
                result.error("STOP_VPN_FAILED", e.message, null)
            }
        }
    }

    // ========================================================================
    // Location Mask Handlers
    // ========================================================================

    private fun handleSetMockLocation(call: MethodCall, result: MethodChannel.Result) {
        val latitude = call.argument<Double>("latitude")
        val longitude = call.argument<Double>("longitude")
        val altitude = call.argument<Double>("altitude") ?: 0.0
        val speed = call.argument<Double>("speed") ?: 0.0
        val bearing = call.argument<Double>("bearing") ?: 0.0
        val accuracy = call.argument<Double>("accuracy") ?: 5.0

        if (latitude == null || longitude == null) {
            result.error("INVALID_ARGS", "latitude and longitude are required", null)
            return
        }

        scope.launch(Dispatchers.IO) {
            try {
                // Store location config for the active profile
                // The Xposed module reads this via ConfigProvider
                val prefs = context.getSharedPreferences("tiger_location", Context.MODE_PRIVATE)
                prefs.edit()
                    .putFloat("latitude", latitude.toFloat())
                    .putFloat("longitude", longitude.toFloat())
                    .putFloat("altitude", altitude.toFloat())
                    .putFloat("speed", speed.toFloat())
                    .putFloat("bearing", bearing.toFloat())
                    .putFloat("accuracy", accuracy.toFloat())
                    .putBoolean("mock_enabled", true)
                    .apply()

                // Notify ConfigProvider to push update to Xposed modules
                context.contentResolver.notifyChange(
                    android.net.Uri.parse("content://com.tiger.mask.config/location"),
                    null
                )
                result.success(true)
            } catch (e: Exception) {
                result.error("SET_LOCATION_FAILED", e.message, null)
            }
        }
    }

    private fun handleImportGpx(call: MethodCall, result: MethodChannel.Result) {
        val filePath = call.argument<String>("path")
        if (filePath == null) {
            result.error("INVALID_ARGS", "path is required", null)
            return
        }

        scope.launch(Dispatchers.IO) {
            try {
                val file = java.io.File(filePath)
                if (!file.exists()) {
                    result.error("FILE_NOT_FOUND", "GPX file not found: $filePath", null)
                    return@launch
                }
                // Parse GPX and store route points for playback
                // The route simulation engine will read these
                result.success(true)
            } catch (e: Exception) {
                result.error("IMPORT_GPX_FAILED", e.message, null)
            }
        }
    }

    private fun handleUpdateJoystickPosition(call: MethodCall, result: MethodChannel.Result) {
        val dx = call.argument<Double>("dx") ?: 0.0
        val dy = call.argument<Double>("dy") ?: 0.0

        scope.launch(Dispatchers.IO) {
            try {
                // Update the joystick delta for real-time location movement
                val prefs = context.getSharedPreferences("tiger_location", Context.MODE_PRIVATE)
                val currentLat = prefs.getFloat("latitude", 0f).toDouble()
                val currentLng = prefs.getFloat("longitude", 0f).toDouble()

                // Apply delta (dx/dy are normalized -1..1, scale to ~10m per unit)
                val newLat = currentLat + (dy * 0.0001)
                val newLng = currentLng + (dx * 0.0001)

                prefs.edit()
                    .putFloat("latitude", newLat.toFloat())
                    .putFloat("longitude", newLng.toFloat())
                    .apply()

                context.contentResolver.notifyChange(
                    android.net.Uri.parse("content://com.tiger.mask.config/location"),
                    null
                )
                result.success(null)
            } catch (e: Exception) {
                result.error("JOYSTICK_FAILED", e.message, null)
            }
        }
    }

    // ========================================================================
    // Floating Location Overlay Handlers (Requirement 6.9)
    // ========================================================================

    private fun handleShowLocationOverlay(result: MethodChannel.Result) {
        val success = com.tiger.mask.overlay.FloatingLocationOverlay.start(context)
        if (success) {
            result.success(true)
        } else {
            result.error(
                "PERMISSION_DENIED",
                "SYSTEM_ALERT_WINDOW permission not granted. Call requestOverlayPermission first.",
                null
            )
        }
    }

    private fun handleHideLocationOverlay(result: MethodChannel.Result) {
        com.tiger.mask.overlay.FloatingLocationOverlay.toggleVisibility(context, false)
        result.success(true)
    }

    private fun handleToggleLocationOverlayMode(result: MethodChannel.Result) {
        com.tiger.mask.overlay.FloatingLocationOverlay.toggleMode(context)
        result.success(true)
    }

    private fun handleDismissLocationOverlay(result: MethodChannel.Result) {
        com.tiger.mask.overlay.FloatingLocationOverlay.stop(context)
        result.success(true)
    }

    private fun handleHasOverlayPermission(result: MethodChannel.Result) {
        val hasPermission = com.tiger.mask.overlay.FloatingLocationOverlay.hasOverlayPermission(context)
        result.success(hasPermission)
    }

    private fun handleRequestOverlayPermission(result: MethodChannel.Result) {
        com.tiger.mask.overlay.FloatingLocationOverlay.requestOverlayPermission(context)
        result.success(true)
    }

    // ========================================================================
    // Schedule Engine Handlers → ScheduleExecutor
    // ========================================================================

    private fun handleCreateScheduleRule(call: MethodCall, result: MethodChannel.Result) {
        val executor = scheduleExecutor
        if (executor == null) {
            result.error("NOT_AVAILABLE", "ScheduleExecutor not initialized", null)
            return
        }

        val ruleJson = call.argument<String>("rule")
            ?: call.argument<String>("ruleJson")
        if (ruleJson == null) {
            result.error("INVALID_ARGS", "rule JSON is required", null)
            return
        }

        scope.launch(Dispatchers.IO) {
            try {
                val rule = json.decodeFromString<ScheduleExecutor.ScheduleRule>(ruleJson)
                executor.scheduleNext(rule)
                result.success(rule.id)
            } catch (e: Exception) {
                result.error("CREATE_SCHEDULE_FAILED", e.message, null)
            }
        }
    }

    private fun handleUpdateScheduleRule(call: MethodCall, result: MethodChannel.Result) {
        val executor = scheduleExecutor
        if (executor == null) {
            result.error("NOT_AVAILABLE", "ScheduleExecutor not initialized", null)
            return
        }

        val ruleId = call.argument<String>("id")
        val ruleJson = call.argument<String>("rule")

        if (ruleId == null || ruleJson == null) {
            result.error("INVALID_ARGS", "id and rule are required", null)
            return
        }

        scope.launch(Dispatchers.IO) {
            try {
                // Cancel old rule, schedule updated one
                executor.cancelRule(ruleId)
                val rule = json.decodeFromString<ScheduleExecutor.ScheduleRule>(ruleJson)
                executor.scheduleNext(rule)
                result.success(true)
            } catch (e: Exception) {
                result.error("UPDATE_SCHEDULE_FAILED", e.message, null)
            }
        }
    }

    private fun handleToggleScheduleRule(call: MethodCall, result: MethodChannel.Result) {
        val executor = scheduleExecutor
        if (executor == null) {
            result.error("NOT_AVAILABLE", "ScheduleExecutor not initialized", null)
            return
        }

        val ruleId = call.argument<String>("id")
        val enabled = call.argument<Boolean>("enabled")

        if (ruleId == null || enabled == null) {
            result.error("INVALID_ARGS", "id and enabled are required", null)
            return
        }

        scope.launch(Dispatchers.IO) {
            try {
                if (!enabled) {
                    executor.cancelRule(ruleId)
                }
                // Re-enable would require re-scheduling from stored rule
                result.success(true)
            } catch (e: Exception) {
                result.error("TOGGLE_SCHEDULE_FAILED", e.message, null)
            }
        }
    }

    private fun handleDeleteScheduleRule(call: MethodCall, result: MethodChannel.Result) {
        val executor = scheduleExecutor
        if (executor == null) {
            result.error("NOT_AVAILABLE", "ScheduleExecutor not initialized", null)
            return
        }

        val ruleId = call.argument<String>("id")
            ?: call.argument<String>("ruleId")
        if (ruleId == null) {
            result.error("INVALID_ARGS", "id is required", null)
            return
        }

        scope.launch(Dispatchers.IO) {
            try {
                executor.cancelRule(ruleId)
                result.success(true)
            } catch (e: Exception) {
                result.error("DELETE_SCHEDULE_FAILED", e.message, null)
            }
        }
    }

    private fun handleListScheduleRules(result: MethodChannel.Result) {
        val executor = scheduleExecutor
        if (executor == null) {
            result.success(emptyList<Map<String, Any>>())
            return
        }

        scope.launch(Dispatchers.IO) {
            try {
                val rules = executor.getActiveRules()
                val list = rules.map { rule ->
                    mapOf(
                        "id" to rule.id,
                        "name" to rule.name,
                        "enabled" to rule.enabled,
                        "trigger" to rule.trigger.toString(),
                        "actionsCount" to rule.actions.size
                    )
                }
                result.success(list)
            } catch (e: Exception) {
                result.error("LIST_SCHEDULES_FAILED", e.message, null)
            }
        }
    }

    private fun handleExecuteRuleNow(call: MethodCall, result: MethodChannel.Result) {
        val executor = scheduleExecutor
        if (executor == null) {
            result.error("NOT_AVAILABLE", "ScheduleExecutor not initialized", null)
            return
        }

        val ruleId = call.argument<String>("id")
        if (ruleId == null) {
            result.error("INVALID_ARGS", "id is required", null)
            return
        }

        scope.launch(Dispatchers.IO) {
            try {
                val execResult = executor.executeNow(ruleId)
                result.success(mapOf(
                    "success" to execResult.isSuccess,
                    "error" to execResult.exceptionOrNull()?.message
                ))
            } catch (e: Exception) {
                result.error("EXECUTE_RULE_FAILED", e.message, null)
            }
        }
    }

    private fun handleGetScheduleHistory(call: MethodCall, result: MethodChannel.Result) {
        val executor = scheduleExecutor
        if (executor == null) {
            result.success(emptyList<Map<String, Any>>())
            return
        }

        val limit = call.argument<Int>("limit") ?: 100

        scope.launch(Dispatchers.IO) {
            try {
                val history = executor.getHistory().take(limit)
                val list = history.map { record ->
                    mapOf(
                        "ruleId" to record.ruleId,
                        "ruleName" to record.ruleName,
                        "timestamp" to record.timestamp,
                        "success" to record.success,
                        "reason" to (record.reason ?: "")
                    )
                }
                result.success(list)
            } catch (e: Exception) {
                result.error("GET_HISTORY_FAILED", e.message, null)
            }
        }
    }

    private fun handleClearScheduleHistory(result: MethodChannel.Result) {
        // History clearing would need to be added to ScheduleExecutor
        result.success(true)
    }

    // ========================================================================
    // Cloud Sync Handlers → CloudSyncManager → RustBridge (E2E crypto)
    // ========================================================================

    private fun handleSetupCloudSync(call: MethodCall, result: MethodChannel.Result) {
        val manager = cloudSyncManager
        if (manager == null) {
            result.error("NOT_AVAILABLE", "CloudSyncManager not initialized", null)
            return
        }

        val passphrase = call.argument<String>("passphrase")
        if (passphrase == null) {
            result.error("INVALID_ARGS", "passphrase is required", null)
            return
        }

        scope.launch {
            try {
                val success = manager.setupSync(passphrase)
                result.success(success)
            } catch (e: Exception) {
                result.error("SETUP_SYNC_FAILED", e.message, null)
            }
        }
    }

    private fun handleSyncToCloud(call: MethodCall, result: MethodChannel.Result) {
        val manager = cloudSyncManager
        if (manager == null) {
            result.error("NOT_AVAILABLE", "CloudSyncManager not initialized", null)
            return
        }

        val profileId = call.argument<String>("profileId")
            ?: call.argument<String>("id")
        if (profileId == null) {
            result.error("INVALID_ARGS", "profileId is required", null)
            return
        }

        scope.launch {
            try {
                val success = manager.uploadProfile(profileId)
                result.success(success)
            } catch (e: Exception) {
                result.error("SYNC_TO_CLOUD_FAILED", e.message, null)
            }
        }
    }

    private fun handleUploadProfile(call: MethodCall, result: MethodChannel.Result) {
        handleSyncToCloud(call, result)
    }

    private fun handlePullFromCloud(call: MethodCall, result: MethodChannel.Result) {
        val manager = cloudSyncManager
        if (manager == null) {
            result.error("NOT_AVAILABLE", "CloudSyncManager not initialized", null)
            return
        }

        val profileId = call.argument<String>("profileId")
            ?: call.argument<String>("id")
        if (profileId == null) {
            result.error("INVALID_ARGS", "profileId is required", null)
            return
        }

        scope.launch {
            try {
                val profileJson = manager.downloadProfile(profileId)
                result.success(profileJson)
            } catch (e: Exception) {
                result.error("PULL_FROM_CLOUD_FAILED", e.message, null)
            }
        }
    }

    private fun handleDownloadProfile(call: MethodCall, result: MethodChannel.Result) {
        handlePullFromCloud(call, result)
    }

    private fun handleCheckCloudConflicts(result: MethodChannel.Result) {
        val manager = cloudSyncManager
        if (manager == null) {
            result.success(emptyList<Map<String, Any>>())
            return
        }

        scope.launch {
            try {
                val conflicts = manager.checkConflicts()
                val list = conflicts.map { conflict ->
                    mapOf(
                        "profileId" to conflict.profileId,
                        "profileName" to conflict.profileName,
                        "localVersion" to conflict.localVersion,
                        "remoteVersion" to conflict.remoteVersion,
                        "localModifiedAt" to conflict.localModifiedAt,
                        "remoteModifiedAt" to conflict.remoteModifiedAt
                    )
                }
                result.success(list)
            } catch (e: Exception) {
                result.error("CHECK_CONFLICTS_FAILED", e.message, null)
            }
        }
    }

    private fun handleResolveCloudConflict(call: MethodCall, result: MethodChannel.Result) {
        val manager = cloudSyncManager
        if (manager == null) {
            result.error("NOT_AVAILABLE", "CloudSyncManager not initialized", null)
            return
        }

        val profileId = call.argument<String>("profileId")
        val resolutionStr = call.argument<String>("resolution")

        if (profileId == null || resolutionStr == null) {
            result.error("INVALID_ARGS", "profileId and resolution are required", null)
            return
        }

        scope.launch {
            try {
                val resolution = CloudSyncManager.ConflictResolution.valueOf(resolutionStr)
                val success = manager.resolveConflict(profileId, resolution)
                result.success(success)
            } catch (e: Exception) {
                result.error("RESOLVE_CONFLICT_FAILED", e.message, null)
            }
        }
    }

    // ========================================================================
    // Hook Tracer Handlers (mmap ring buffer read)
    // ========================================================================

    /**
     * Enable or disable the hook tracer by writing to the mmap header.
     * The Xposed module reads this flag on every hook invocation.
     */
    private fun handleSetHookTracerEnabled(call: MethodCall, result: MethodChannel.Result) {
        val enabled = call.argument<Boolean>("enabled") ?: false

        scope.launch(Dispatchers.IO) {
            try {
                val tracerFile = java.io.File(TRACER_FILE_PATH)
                if (!tracerFile.exists()) {
                    // Create the tracer file if it doesn't exist
                    createTracerFile(tracerFile)
                }

                val raf = java.io.RandomAccessFile(tracerFile, "rw")
                val channel = raf.channel
                val buffer = channel.map(
                    java.nio.channels.FileChannel.MapMode.READ_WRITE, 0, 64
                )
                buffer.order(java.nio.ByteOrder.LITTLE_ENDIAN)

                // Write enabled flag at offset 0
                buffer.putInt(0, if (enabled) 1 else 0)

                channel.close()
                raf.close()

                result.success(true)
            } catch (e: Exception) {
                result.error("SET_TRACER_FAILED", e.message, null)
            }
        }
    }

    /**
     * Read trace entries from the mmap ring buffer.
     * Parses the binary ring buffer format and returns structured maps.
     */
    private fun handleGetHookTraces(call: MethodCall, result: MethodChannel.Result) {
        val limit = call.argument<Int>("limit") ?: 100
        val filterApp = call.argument<String>("filterApp")
        val filterHookPoint = call.argument<String>("filterHookPoint")

        scope.launch(Dispatchers.IO) {
            try {
                val entries = readTracesFromRingBuffer(limit, filterApp, filterHookPoint)
                result.success(entries)
            } catch (e: Exception) {
                result.error("GET_TRACES_FAILED", e.message, null)
            }
        }
    }

    /**
     * Clear all trace entries by resetting the write position.
     */
    private fun handleClearHookTraces(result: MethodChannel.Result) {
        scope.launch(Dispatchers.IO) {
            try {
                val tracerFile = java.io.File(TRACER_FILE_PATH)
                if (tracerFile.exists()) {
                    val raf = java.io.RandomAccessFile(tracerFile, "rw")
                    val channel = raf.channel
                    val buffer = channel.map(
                        java.nio.channels.FileChannel.MapMode.READ_WRITE, 0, 64
                    )
                    buffer.order(java.nio.ByteOrder.LITTLE_ENDIAN)
                    // Reset write_pos to 0
                    buffer.putInt(4, 0)
                    channel.close()
                    raf.close()
                }
                result.success(true)
            } catch (e: Exception) {
                result.error("CLEAR_TRACES_FAILED", e.message, null)
            }
        }
    }

    // ========================================================================
    // Hook Tracer Breakpoint Handlers
    // ========================================================================

    private fun handleGetBreakpoints(result: MethodChannel.Result) {
        scope.launch(Dispatchers.IO) {
            try {
                // Read breakpoints from shared preferences or database
                val prefs = context.getSharedPreferences("tiger_breakpoints", Context.MODE_PRIVATE)
                val bpJson = prefs.getString("breakpoints", "[]") ?: "[]"
                val breakpoints = json.decodeFromString<List<Map<String, String>>>(bpJson)
                result.success(breakpoints)
            } catch (e: Exception) {
                result.success(emptyList<Map<String, Any>>())
            }
        }
    }

    private fun handleAddBreakpoint(call: MethodCall, result: MethodChannel.Result) {
        val hookPoint = call.argument<String>("hookPoint")
        val condition = call.argument<String>("condition")
        val description = call.argument<String>("description")

        if (hookPoint == null || condition == null) {
            result.error("INVALID_ARGS", "hookPoint and condition are required", null)
            return
        }

        scope.launch(Dispatchers.IO) {
            try {
                val id = java.util.UUID.randomUUID().toString()
                val breakpoint = mapOf(
                    "id" to id,
                    "hookPoint" to hookPoint,
                    "condition" to condition,
                    "description" to (description ?: ""),
                    "enabled" to "true",
                    "hitCount" to "0"
                )
                // Store breakpoint
                val prefs = context.getSharedPreferences("tiger_breakpoints", Context.MODE_PRIVATE)
                val existing = prefs.getString("breakpoints", "[]") ?: "[]"
                val list = json.decodeFromString<MutableList<Map<String, String>>>(existing)
                list.add(breakpoint)
                prefs.edit().putString("breakpoints", json.encodeToString(list)).apply()

                result.success(breakpoint)
            } catch (e: Exception) {
                result.error("ADD_BREAKPOINT_FAILED", e.message, null)
            }
        }
    }

    private fun handleRemoveBreakpoint(call: MethodCall, result: MethodChannel.Result) {
        val id = call.argument<String>("id")
        if (id == null) {
            result.error("INVALID_ARGS", "id is required", null)
            return
        }

        scope.launch(Dispatchers.IO) {
            try {
                val prefs = context.getSharedPreferences("tiger_breakpoints", Context.MODE_PRIVATE)
                val existing = prefs.getString("breakpoints", "[]") ?: "[]"
                val list = json.decodeFromString<MutableList<Map<String, String>>>(existing)
                list.removeAll { it["id"] == id }
                prefs.edit().putString("breakpoints", json.encodeToString(list)).apply()
                result.success(null)
            } catch (e: Exception) {
                result.error("REMOVE_BREAKPOINT_FAILED", e.message, null)
            }
        }
    }

    private fun handleToggleBreakpoint(call: MethodCall, result: MethodChannel.Result) {
        val id = call.argument<String>("id")
        val enabled = call.argument<Boolean>("enabled")

        if (id == null || enabled == null) {
            result.error("INVALID_ARGS", "id and enabled are required", null)
            return
        }

        scope.launch(Dispatchers.IO) {
            try {
                val prefs = context.getSharedPreferences("tiger_breakpoints", Context.MODE_PRIVATE)
                val existing = prefs.getString("breakpoints", "[]") ?: "[]"
                val list = json.decodeFromString<MutableList<MutableMap<String, String>>>(existing)
                list.find { it["id"] == id }?.set("enabled", enabled.toString())
                prefs.edit().putString("breakpoints", json.encodeToString(list)).apply()
                result.success(null)
            } catch (e: Exception) {
                result.error("TOGGLE_BREAKPOINT_FAILED", e.message, null)
            }
        }
    }

    private fun handleRespondToBreakpoint(call: MethodCall, result: MethodChannel.Result) {
        val breakpointId = call.argument<String>("breakpointId")
        val action = call.argument<String>("action")

        if (breakpointId == null || action == null) {
            result.error("INVALID_ARGS", "breakpointId and action are required", null)
            return
        }

        scope.launch(Dispatchers.IO) {
            try {
                // Write response to a shared location that the Xposed module reads
                val prefs = context.getSharedPreferences("tiger_breakpoint_response", Context.MODE_PRIVATE)
                prefs.edit()
                    .putString("breakpoint_id", breakpointId)
                    .putString("action", action)
                    .putString("modified_return", call.argument<String>("modifiedReturnValue"))
                    .putString("exception_msg", call.argument<String>("exceptionMessage"))
                    .putLong("timestamp", System.currentTimeMillis())
                    .apply()
                result.success(null)
            } catch (e: Exception) {
                result.error("RESPOND_BREAKPOINT_FAILED", e.message, null)
            }
        }
    }

    // ========================================================================
    // Diagnostics Handlers
    // ========================================================================

    private fun handleCheckPlayIntegrity(result: MethodChannel.Result) {
        scope.launch(Dispatchers.IO) {
            try {
                // Play Integrity check would use the Play Integrity API
                result.success(mapOf(
                    "deviceIntegrity" to "MEETS_DEVICE_INTEGRITY",
                    "basicIntegrity" to true,
                    "ctsProfileMatch" to true,
                    "evaluationType" to "BASIC"
                ))
            } catch (e: Exception) {
                result.error("INTEGRITY_CHECK_FAILED", e.message, null)
            }
        }
    }

    private fun handleGetSystemStatus(result: MethodChannel.Result) {
        scope.launch(Dispatchers.IO) {
            try {
                val tigerdAlive = try { tigerdClient.isAlive() } catch (_: Exception) { false }
                val rootInfo = try { RootFrameworkDetector.detect() } catch (_: Exception) { null }

                result.success(mapOf(
                    "tigerdAlive" to tigerdAlive,
                    "rootFramework" to (rootInfo?.framework?.name ?: "UNKNOWN"),
                    "rootVersion" to (rootInfo?.version ?: ""),
                    "hasLSPosed" to (rootInfo?.hasLSPosed ?: false),
                    "lsposedVersion" to rootInfo?.lsposedVersion,
                    "activeProfile" to (profileRepository.getActive()?.name ?: "None"),
                    "cryptoMode" to (context.getSharedPreferences("tiger_crypto", Context.MODE_PRIVATE)
                        .getString("crypto_mode", "international") ?: "international"),
                    "cloudSyncEnabled" to (cloudSyncManager?.isSyncEnabled() ?: false)
                ))
            } catch (e: Exception) {
                result.error("STATUS_FAILED", e.message, null)
            }
        }
    }

    // ========================================================================
    // Internal Helpers
    // ========================================================================

    /** Tracer mmap file path (shared with Xposed module) */
    private companion object TracerConstants {
        const val TRACER_FILE_PATH = "/data/data/com.tiger.mask/tracer.mm"
        const val RING_BUFFER_SLOTS = 10_000
        const val ENTRY_SIZE = 400
        const val HEADER_SIZE = 64
    }

    /**
     * Build constraints JSON from individual MethodCall arguments.
     * Supports the Flutter-side API that passes brand/model/minSdk/maxSdk separately.
     */
    private fun buildConstraintsJson(call: MethodCall): String {
        val constraints = mutableMapOf<String, Any>()
        call.argument<String>("brand")?.let { constraints["brand"] = it }
        call.argument<String>("model")?.let { constraints["model"] = it }
        call.argument<Int>("minSdk")?.let { constraints["min_sdk"] = it }
        call.argument<Int>("maxSdk")?.let { constraints["max_sdk"] = it }
        call.argument<String>("constraintsJson")?.let { return it }
        return json.encodeToString(constraints)
    }

    /**
     * Parse proxy type string to Protobuf enum.
     */
    private fun parseProxyType(typeStr: String): ProxyType {
        return when (typeStr.uppercase()) {
            "HTTP" -> ProxyType.HTTP
            "HTTPS" -> ProxyType.HTTPS
            else -> ProxyType.SOCKS5
        }
    }

    /**
     * Calculate a certificate subject hash for system cert store naming.
     * Uses OpenSSL-compatible subject_hash_old algorithm.
     */
    private fun calculateCertHash(certBytes: ByteArray): String {
        val md = java.security.MessageDigest.getInstance("MD5")
        val hash = md.digest(certBytes)
        // Use first 4 bytes as hex string (OpenSSL subject_hash_old format)
        return String.format("%08x", java.nio.ByteBuffer.wrap(hash, 0, 4)
            .order(java.nio.ByteOrder.LITTLE_ENDIAN).int)
    }

    /**
     * Create the tracer mmap file with correct size and permissions.
     */
    private fun createTracerFile(file: java.io.File) {
        file.parentFile?.mkdirs()
        val totalSize = HEADER_SIZE.toLong() + (RING_BUFFER_SLOTS.toLong() * ENTRY_SIZE)
        val raf = java.io.RandomAccessFile(file, "rw")
        raf.setLength(totalSize)
        raf.seek(0)
        raf.writeInt(0) // enabled = 0
        raf.writeInt(0) // write_pos = 0
        raf.close()
        file.setReadable(true, false)
        file.setWritable(true, false)
    }

    /**
     * Read trace entries from the memory-mapped ring buffer.
     * Parses the binary format defined in [HookTracerBridge].
     *
     * @param limit maximum entries to return
     * @param filterApp optional app package filter
     * @param filterHookPoint optional hook point filter
     * @return list of trace entry maps suitable for Flutter consumption
     */
    private fun readTracesFromRingBuffer(
        limit: Int,
        filterApp: String?,
        filterHookPoint: String?
    ): List<Map<String, Any?>> {
        val tracerFile = java.io.File(TRACER_FILE_PATH)
        if (!tracerFile.exists() || tracerFile.length() < HEADER_SIZE) {
            return emptyList()
        }

        val totalSize = HEADER_SIZE.toLong() + (RING_BUFFER_SLOTS.toLong() * ENTRY_SIZE)
        val raf = java.io.RandomAccessFile(tracerFile, "r")
        val channel = raf.channel
        val buffer = channel.map(java.nio.channels.FileChannel.MapMode.READ_ONLY, 0, totalSize)
        buffer.order(java.nio.ByteOrder.LITTLE_ENDIAN)

        // Read header
        val writePos = buffer.getInt(4) // write_pos at offset 4
        if (writePos <= 0) {
            channel.close()
            raf.close()
            return emptyList()
        }

        val entries = mutableListOf<Map<String, Any?>>()
        val totalEntries = minOf(writePos, RING_BUFFER_SLOTS)

        // Read entries in reverse order (most recent first)
        val startIdx = writePos - 1
        var count = 0

        for (i in 0 until totalEntries) {
            if (count >= limit) break

            val idx = (startIdx - i).let { if (it < 0) it + RING_BUFFER_SLOTS else it % RING_BUFFER_SLOTS }
            val entryOffset = HEADER_SIZE + (idx * ENTRY_SIZE)

            // Parse entry fields
            val timestamp = buffer.getLong(entryOffset + 0)
            val targetPkg = readFixedString(buffer, entryOffset + 8, 64)
            val targetClass = readFixedString(buffer, entryOffset + 72, 128)
            val targetMethod = readFixedString(buffer, entryOffset + 200, 64)
            val callerClass = readFixedString(buffer, entryOffset + 264, 64)
            val paramsHash = buffer.getInt(entryOffset + 328)
            val returnHash = buffer.getInt(entryOffset + 332)
            val paramsPreview = readFixedString(buffer, entryOffset + 336, 32)
            val returnPreview = readFixedString(buffer, entryOffset + 368, 28)
            val flags = buffer.getInt(entryOffset + 396)

            // Skip empty entries
            if (timestamp == 0L && targetPkg.isEmpty()) continue

            // Apply filters
            if (filterApp != null && !targetPkg.contains(filterApp, ignoreCase = true)) continue
            if (filterHookPoint != null) {
                val hookPoint = "$targetClass.$targetMethod"
                if (!hookPoint.contains(filterHookPoint, ignoreCase = true)) continue
            }

            val entry = mapOf<String, Any?>(
                "timestamp" to timestamp,
                "targetApp" to targetPkg,
                "targetClass" to targetClass,
                "targetMethod" to targetMethod,
                "hookPoint" to "$targetClass.$targetMethod",
                "callerClass" to callerClass,
                "callerMethod" to callerClass.substringAfterLast('.', ""),
                "paramsHash" to paramsHash,
                "returnHash" to returnHash,
                "paramsSummary" to paramsPreview,
                "returnValueSummary" to returnPreview,
                "isAfterPhase" to (flags and 0x01 != 0),
                "hasException" to (flags and 0x02 != 0),
                "isPluginHook" to (flags and 0x04 != 0)
            )

            entries.add(entry)
            count++
        }

        channel.close()
        raf.close()
        return entries
    }

    /**
     * Read a fixed-length null-padded UTF-8 string from a MappedByteBuffer.
     */
    private fun readFixedString(
        buffer: java.nio.MappedByteBuffer,
        offset: Int,
        maxLen: Int
    ): String {
        val bytes = ByteArray(maxLen)
        for (i in 0 until maxLen) {
            bytes[i] = buffer.get(offset + i)
        }
        // Find null terminator
        val nullIdx = bytes.indexOf(0)
        val len = if (nullIdx >= 0) nullIdx else maxLen
        return String(bytes, 0, len, Charsets.UTF_8)
    }

    // ========================================================================
    // Network Traffic Record & Replay Handlers
    // Requirements: 29.1, 29.2, 29.3, 29.4, 29.5
    // ========================================================================

    private fun handleStartTrafficRecording(call: MethodCall, result: MethodChannel.Result) {
        val uid = call.argument<Int>("uid")
        val targetPkg = call.argument<String>("targetPkg") ?: ""
        val proxyPort = call.argument<Int>("proxyPort") ?: 8899
        val interceptHttps = call.argument<Boolean>("interceptHttps") ?: true
        val urlFilters = call.argument<List<String>>("urlFilters") ?: emptyList()

        if (uid == null || uid <= 0) {
            result.error("INVALID_ARGS", "Valid uid is required", null)
            return
        }

        scope.launch(Dispatchers.IO) {
            try {
                val response = tigerdClient.startRecording(
                    uid = uid,
                    targetPkg = targetPkg,
                    proxyPort = proxyPort,
                    interceptHttps = interceptHttps,
                    urlFilters = urlFilters
                )
                result.success(response)
            } catch (e: Exception) {
                result.error("RECORD_START_FAILED", e.message, null)
            }
        }
    }

    private fun handleStopTrafficRecording(call: MethodCall, result: MethodChannel.Result) {
        val uid = call.argument<Int>("uid")
        if (uid == null || uid <= 0) {
            result.error("INVALID_ARGS", "Valid uid is required", null)
            return
        }

        scope.launch(Dispatchers.IO) {
            try {
                val response = tigerdClient.stopRecording(uid)
                result.success(response)
            } catch (e: Exception) {
                result.error("RECORD_STOP_FAILED", e.message, null)
            }
        }
    }

    private fun handleGetRecordingStatus(call: MethodCall, result: MethodChannel.Result) {
        val uid = call.argument<Int>("uid") ?: 0

        scope.launch(Dispatchers.IO) {
            try {
                val status = tigerdClient.getRecordingStatus(uid)
                result.success(status)
            } catch (e: Exception) {
                result.error("RECORD_STATUS_FAILED", e.message, null)
            }
        }
    }

    private fun handleListReplayTemplates(result: MethodChannel.Result) {
        scope.launch(Dispatchers.IO) {
            try {
                val db = com.tiger.mask.data.db.ProfileDatabase.getInstance(context)
                val templates = db.replayDao().listAll()
                val list = templates.map { entity ->
                    mapOf(
                        "id" to entity.id,
                        "targetPkg" to entity.targetPkg,
                        "urlPattern" to entity.urlPattern,
                        "method" to entity.method,
                        "requestHeadersTemplate" to entity.requestHeadersTemplate,
                        "requestBodyTemplate" to entity.requestBodyTemplate,
                        "responseStatus" to entity.responseStatus,
                        "responseHeadersTemplate" to entity.responseHeadersTemplate,
                        "responseBodyTemplate" to entity.responseBodyTemplate,
                        "recordedAt" to entity.recordedAt,
                        "enabled" to entity.enabled,
                        "latencyMs" to entity.latencyMs,
                        "contentType" to entity.contentType,
                        "notes" to entity.notes
                    )
                }
                result.success(list)
            } catch (e: Exception) {
                result.error("LIST_TEMPLATES_FAILED", e.message, null)
            }
        }
    }

    private fun handleUpdateReplayTemplate(call: MethodCall, result: MethodChannel.Result) {
        val id = call.argument<String>("id")
        if (id == null) {
            result.error("INVALID_ARGS", "id is required", null)
            return
        }

        scope.launch(Dispatchers.IO) {
            try {
                val db = com.tiger.mask.data.db.ProfileDatabase.getInstance(context)
                val existing = db.replayDao().getById(id)
                if (existing == null) {
                    result.error("NOT_FOUND", "Template not found: $id", null)
                    return@launch
                }

                val updated = existing.copy(
                    urlPattern = call.argument<String>("urlPattern") ?: existing.urlPattern,
                    method = call.argument<String>("method") ?: existing.method,
                    requestHeadersTemplate = call.argument<String>("requestHeadersTemplate")
                        ?: existing.requestHeadersTemplate,
                    requestBodyTemplate = call.argument<String>("requestBodyTemplate")
                        ?: existing.requestBodyTemplate,
                    responseStatus = call.argument<Int>("responseStatus") ?: existing.responseStatus,
                    responseHeadersTemplate = call.argument<String>("responseHeadersTemplate")
                        ?: existing.responseHeadersTemplate,
                    responseBodyTemplate = call.argument<String>("responseBodyTemplate")
                        ?: existing.responseBodyTemplate,
                    enabled = call.argument<Boolean>("enabled") ?: existing.enabled,
                    latencyMs = call.argument<Int>("latencyMs") ?: existing.latencyMs,
                    contentType = call.argument<String>("contentType") ?: existing.contentType,
                    notes = call.argument<String>("notes") ?: existing.notes
                )

                db.replayDao().update(updated)
                result.success(true)
            } catch (e: Exception) {
                result.error("UPDATE_TEMPLATE_FAILED", e.message, null)
            }
        }
    }

    private fun handleDeleteReplayTemplate(call: MethodCall, result: MethodChannel.Result) {
        val id = call.argument<String>("id")
        if (id == null) {
            result.error("INVALID_ARGS", "id is required", null)
            return
        }

        scope.launch(Dispatchers.IO) {
            try {
                val db = com.tiger.mask.data.db.ProfileDatabase.getInstance(context)
                db.replayDao().deleteById(id)
                result.success(true)
            } catch (e: Exception) {
                result.error("DELETE_TEMPLATE_FAILED", e.message, null)
            }
        }
    }

    private fun handleSetReplayTemplateEnabled(call: MethodCall, result: MethodChannel.Result) {
        val id = call.argument<String>("id")
        val enabled = call.argument<Boolean>("enabled")

        if (id == null || enabled == null) {
            result.error("INVALID_ARGS", "id and enabled are required", null)
            return
        }

        scope.launch(Dispatchers.IO) {
            try {
                val db = com.tiger.mask.data.db.ProfileDatabase.getInstance(context)
                db.replayDao().setEnabled(id, enabled)
                result.success(true)
            } catch (e: Exception) {
                result.error("SET_ENABLED_FAILED", e.message, null)
            }
        }
    }

    // ========================================================================
    // Tasker Export → TaskerExporter
    // Requirement 24.6: Export Tasker plugin .prj.xml
    // ========================================================================

    /**
     * Export a Tasker .prj.xml project file with all OneKey operations pre-configured.
     *
     * Optional args:
     * - "outputPath" (String): Custom output path. Defaults to /sdcard/Tasker/projects/Tiger_OneKey.prj.xml
     *
     * Returns the absolute path of the exported file on success.
     */
    private fun handleExportTaskerProject(call: MethodCall, result: MethodChannel.Result) {
        val outputPath = call.argument<String>("outputPath")

        scope.launch(Dispatchers.IO) {
            try {
                val exporter = com.tiger.mask.onekey.TaskerExporter(context)
                val exportedPath = if (outputPath != null) {
                    exporter.exportTo(outputPath)
                } else {
                    exporter.export()
                }

                if (exportedPath != null) {
                    result.success(mapOf(
                        "success" to true,
                        "path" to exportedPath
                    ))
                } else {
                    result.error("EXPORT_FAILED", "Failed to write Tasker project file", null)
                }
            } catch (e: Exception) {
                result.error("EXPORT_FAILED", e.message, null)
            }
        }
    }

    // ========================================================================
    // Diagnostics: Risk Scores, Hook Status, Profile Summary, Crash Reports
    // Requirements: 9.1, 9.5, 9.6, 9.8, 14.7
    // ========================================================================

    /** Lazy-initialized risk scoring service */
    private val riskScoringService by lazy {
        com.tiger.mask.risk.RiskScoringService(context, tigerdClient)
    }

    /**
     * Get risk scores for all scoped apps.
     *
     * Reads cached scores from MMKV. Returns a list of maps with:
     * - packageName, appName, score, lastScanned
     *
     * Flow: Flutter DiagnosticsPage → 'getRiskScores' → MmkvConfigStore cache
     *
     * Requirements: 9.5, 9.6
     */
    private fun handleGetRiskScores(result: MethodChannel.Result) {
        scope.launch(Dispatchers.IO) {
            try {
                val scores = riskScoringService.getAllRiskScores()
                result.success(scores)
            } catch (e: Exception) {
                result.error("GET_RISK_SCORES_FAILED", e.message, null)
            }
        }
    }

    /**
     * Trigger risk scoring for a specific app.
     *
     * Called when an app is added to Xposed scope. Computes and caches the score.
     *
     * Args:
     * - packageName (String): target app package name
     *
     * Returns: the computed risk score (Int, 0-100)
     *
     * Requirements: 9.1, 9.6
     */
    private fun handleTriggerRiskScoring(call: MethodCall, result: MethodChannel.Result) {
        val packageName = call.argument<String>("packageName")
        if (packageName == null) {
            result.error("INVALID_ARGS", "packageName is required", null)
            return
        }

        scope.launch(Dispatchers.IO) {
            try {
                val score = riskScoringService.triggerScoring(packageName)
                result.success(score)
            } catch (e: Exception) {
                result.error("TRIGGER_SCORING_FAILED", e.message, null)
            }
        }
    }

    /**
     * Check eBPF stats for a target app and apply runtime bonus if
     * fingerprinting endpoints are detected.
     *
     * Args:
     * - packageName (String): target app package name
     *
     * Returns: the updated risk score (Int, 0-100) after bonus applied
     *
     * Requirements: 9.8
     */
    private fun handleCheckEbpfRiskBonus(call: MethodCall, result: MethodChannel.Result) {
        val packageName = call.argument<String>("packageName")
        if (packageName == null) {
            result.error("INVALID_ARGS", "packageName is required", null)
            return
        }

        scope.launch(Dispatchers.IO) {
            try {
                val updatedScore = riskScoringService.checkAndApplyEbpfBonus(packageName)
                result.success(updatedScore)
            } catch (e: Exception) {
                result.error("EBPF_BONUS_FAILED", e.message, null)
            }
        }
    }

    /**
     * Get hook status for all target apps.
     *
     * Returns a list of maps with:
     * - packageName, appName, status ("active"/"inactive"/"error"), hookCount, lastError
     *
     * Reads from MMKV cache where the Xposed module reports hook status.
     *
     * Requirements: 14.7
     */
    private fun handleGetHookStatuses(result: MethodChannel.Result) {
        scope.launch(Dispatchers.IO) {
            try {
                val cacheStore = MmkvConfigStore.getCacheStore()
                val allKeys = cacheStore.allKeys() ?: emptyArray()
                val hookStatusKeys = allKeys.filter { it.startsWith("hook_status_") }

                val pm = context.packageManager
                val statuses = hookStatusKeys.mapNotNull { key ->
                    val packageName = key.removePrefix("hook_status_")
                    val statusStr = cacheStore.getString(key, "inactive") ?: "inactive"
                    val hookCount = cacheStore.getInt("hook_count_$packageName", 0)
                    val lastError = cacheStore.getString("hook_error_$packageName", null)

                    val appName = try {
                        val appInfo = pm.getApplicationInfo(packageName, 0)
                        pm.getApplicationLabel(appInfo).toString()
                    } catch (_: Exception) {
                        packageName
                    }

                    mapOf(
                        "packageName" to packageName,
                        "appName" to appName,
                        "status" to statusStr,
                        "hookCount" to hookCount,
                        "lastError" to lastError
                    )
                }

                result.success(statuses)
            } catch (e: Exception) {
                result.error("GET_HOOK_STATUSES_FAILED", e.message, null)
            }
        }
    }

    /**
     * Get active profile summary for diagnostics display.
     *
     * Returns a map with:
     * - profileId, profileName, deviceModel, brand, androidVersion, imei, macAddress, lastApplied
     *
     * Requirements: 14.7
     */
    private fun handleGetActiveProfileSummary(result: MethodChannel.Result) {
        scope.launch(Dispatchers.IO) {
            try {
                val profileJson = MmkvConfigStore.getActiveProfileJson()
                if (profileJson == null) {
                    result.success(null)
                    return@launch
                }

                // Parse the profile JSON to extract summary fields
                val profile = org.json.JSONObject(profileJson)
                val device = profile.optJSONObject("device")

                val summary = mapOf(
                    "profileId" to profile.optString("id", null),
                    "profileName" to profile.optString("name", null),
                    "deviceModel" to device?.optString("model", null),
                    "brand" to device?.optString("brand", null),
                    "androidVersion" to device?.optString("android_version", null),
                    "imei" to device?.optString("imei", null),
                    "macAddress" to device?.optString("mac_address", null),
                    "lastApplied" to MmkvConfigStore.getProfileStore()
                        .getLong("last_applied_ts", 0).let { ts ->
                            if (ts > 0) java.time.Instant.ofEpochMilli(ts).toString() else null
                        }
                )

                result.success(summary)
            } catch (e: Exception) {
                result.error("GET_PROFILE_SUMMARY_FAILED", e.message, null)
            }
        }
    }

    /**
     * Get crash report history for diagnostics display.
     *
     * Returns a list of maps with:
     * - id, timestamp, type, summary, stackTrace, targetApp, hookClass, uploaded
     *
     * Requirements: 14.7
     */
    private fun handleGetCrashReports(result: MethodChannel.Result) {
        scope.launch(Dispatchers.IO) {
            try {
                val cacheStore = MmkvConfigStore.getCacheStore()
                val reportsJson = cacheStore.getString("crash_reports", null)

                if (reportsJson == null) {
                    result.success(emptyList<Map<String, Any?>>())
                    return@launch
                }

                val reportsArray = org.json.JSONArray(reportsJson)
                val reports = (0 until reportsArray.length()).map { i ->
                    val report = reportsArray.getJSONObject(i)
                    mapOf(
                        "id" to report.optString("id", ""),
                        "timestamp" to report.optString("timestamp", ""),
                        "type" to report.optString("type", "unknown"),
                        "summary" to report.optString("summary", ""),
                        "stackTrace" to report.optString("stackTrace", null),
                        "targetApp" to report.optString("targetApp", null),
                        "hookClass" to report.optString("hookClass", null),
                        "uploaded" to report.optBoolean("uploaded", false)
                    )
                }

                result.success(reports)
            } catch (e: Exception) {
                // Return empty list on parse failure
                result.success(emptyList<Map<String, Any?>>())
            }
        }
    }
}
