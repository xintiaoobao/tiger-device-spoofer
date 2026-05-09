import 'dart:typed_data';

import 'package:flutter/services.dart';

/// Platform bridge for Flutter ↔ Kotlin communication via MethodChannel.
///
/// Defines all method signatures for interacting with the native Android layer,
/// including profile management, Rust FFI calls, tigerd commands, and more.
class TigerPlatformBridge {
  TigerPlatformBridge._();

  static const MethodChannel _channel = MethodChannel('com.tiger.mask/platform');

  // ─────────────────────────────────────────────────────────────────────────
  // Profile Management
  // ─────────────────────────────────────────────────────────────────────────

  /// Create a new profile with the given name and configuration JSON.
  static Future<String> createProfile(String name, String configJson) async {
    final result = await _channel.invokeMethod<String>('createProfile', {
      'name': name,
      'configJson': configJson,
    });
    return result!;
  }

  /// Load a profile by its ID. Returns decrypted profile JSON.
  static Future<String?> loadProfile(String profileId) async {
    return await _channel.invokeMethod<String>('loadProfile', {
      'profileId': profileId,
    });
  }

  /// Update an existing profile.
  static Future<bool> updateProfile(String profileId, String configJson) async {
    final result = await _channel.invokeMethod<bool>('updateProfile', {
      'profileId': profileId,
      'configJson': configJson,
    });
    return result ?? false;
  }

  /// Delete a profile by ID.
  static Future<bool> deleteProfile(String profileId) async {
    final result = await _channel.invokeMethod<bool>('deleteProfile', {
      'profileId': profileId,
    });
    return result ?? false;
  }

  /// Duplicate a profile. Returns the new profile ID.
  static Future<String> duplicateProfile(String profileId, {String? newName}) async {
    final result = await _channel.invokeMethod<String>('duplicateProfile', {
      'profileId': profileId,
      if (newName != null) 'newName': newName,
    });
    return result!;
  }

  /// Activate a profile, pushing config to all Xposed module instances.
  static Future<bool> activateProfile(String profileId) async {
    final result = await _channel.invokeMethod<bool>('activateProfile', {
      'profileId': profileId,
    });
    return result ?? false;
  }

  /// Get the currently active profile ID.
  static Future<String?> getActiveProfileId() async {
    return await _channel.invokeMethod<String>('getActiveProfileId');
  }

  /// List all profile summaries (id, name, isActive).
  static Future<List<Map<String, dynamic>>> listProfiles() async {
    final result = await _channel.invokeMethod<List>('listProfiles');
    return result?.cast<Map<String, dynamic>>() ?? [];
  }

  /// Export a profile to encrypted .tiger file. Returns file path.
  static Future<String> exportProfile(String profileId, String outputPath) async {
    final result = await _channel.invokeMethod<String>('exportProfile', {
      'profileId': profileId,
      'outputPath': outputPath,
    });
    return result!;
  }

  /// Import a profile from .tiger file. Returns new profile ID.
  static Future<String> importProfile(String filePath) async {
    final result = await _channel.invokeMethod<String>('importProfile', {
      'filePath': filePath,
    });
    return result!;
  }

  // ─────────────────────────────────────────────────────────────────────────
  // Fingerprint Generation (Rust FFI)
  // ─────────────────────────────────────────────────────────────────────────

  /// Generate a correlated device fingerprint with optional constraints.
  static Future<String> generateFingerprint({
    String? brand,
    String? model,
    int? minSdk,
    int? maxSdk,
  }) async {
    final result = await _channel.invokeMethod<String>('generateFingerprint', {
      if (brand != null) 'brand': brand,
      if (model != null) 'model': model,
      if (minSdk != null) 'minSdk': minSdk,
      if (maxSdk != null) 'maxSdk': maxSdk,
    });
    return result!;
  }

  /// One-key new device: generate a fingerprint, apply it as active profile,
  /// persist to MMKV_Store, and notify ConfigProvider for hot-reload.
  /// This invokes the OneKeyProvider ContentProvider internally.
  /// Target latency: < 200ms for persist + notify.
  static Future<bool> applyOneKeyProfile(String profileJson) async {
    final result = await _channel.invokeMethod<bool>('applyOneKeyProfile', {
      'profileJson': profileJson,
    });
    return result ?? false;
  }

  /// Validate a fingerprint's naturalness score via AI Validator.
  static Future<Map<String, dynamic>> validateFingerprint(String profileJson) async {
    final result = await _channel.invokeMethod<Map>('validateFingerprint', {
      'profileJson': profileJson,
    });
    return result?.cast<String, dynamic>() ?? {};
  }

  /// Validate a profile's naturalness using the AI validator in libtiger_core.
  /// Returns score (0-100), suspicious_fields, and recommendations.
  static Future<Map<String, dynamic>> aiValidateProfile(String profileJson) async {
    final result = await _channel.invokeMethod<Map>('aiValidateProfile', {
      'profileJson': profileJson,
    });
    return result?.cast<String, dynamic>() ?? {};
  }

  // ─────────────────────────────────────────────────────────────────────────
  // DeviceDB
  // ─────────────────────────────────────────────────────────────────────────

  /// Search the device database by query string.
  static Future<List<Map<String, dynamic>>> searchDeviceDb(String query) async {
    final result = await _channel.invokeMethod<List>('searchDeviceDb', {
      'query': query,
    });
    return result?.cast<Map<String, dynamic>>() ?? [];
  }

  /// Check for DeviceDB updates from cloud.
  static Future<Map<String, dynamic>> checkDeviceDbUpdate() async {
    final result = await _channel.invokeMethod<Map>('checkDeviceDbUpdate');
    return result?.cast<String, dynamic>() ?? {};
  }

  /// Apply DeviceDB differential update.
  static Future<bool> applyDeviceDbUpdate(Uint8List deltaBytes) async {
    final result = await _channel.invokeMethod<bool>('applyDeviceDbUpdate', {
      'delta': deltaBytes,
    });
    return result ?? false;
  }

  // ─────────────────────────────────────────────────────────────────────────
  // Cryptography
  // ─────────────────────────────────────────────────────────────────────────

  /// Encrypt data using current crypto mode (AES-256-GCM or SM4-GCM).
  static Future<Uint8List> encrypt(Uint8List plaintext) async {
    final result = await _channel.invokeMethod<Uint8List>('encrypt', {
      'data': plaintext,
    });
    return result!;
  }

  /// Decrypt data using current crypto mode.
  static Future<Uint8List> decrypt(Uint8List ciphertext) async {
    final result = await _channel.invokeMethod<Uint8List>('decrypt', {
      'data': ciphertext,
    });
    return result!;
  }

  /// Switch crypto mode between international (AES) and Chinese (SM4).
  static Future<bool> setCryptoMode(String mode) async {
    final result = await _channel.invokeMethod<bool>('setCryptoMode', {
      'mode': mode, // 'international' or 'chinese'
    });
    return result ?? false;
  }

  // ─────────────────────────────────────────────────────────────────────────
  // Root & tigerd
  // ─────────────────────────────────────────────────────────────────────────

  /// Detect installed root framework (Magisk/KernelSU/APatch).
  static Future<Map<String, dynamic>> detectRootFramework() async {
    final result = await _channel.invokeMethod<Map>('detectRootFramework');
    return result?.cast<String, dynamic>() ?? {};
  }

  /// Start tigerd root daemon.
  static Future<bool> startTigerd() async {
    final result = await _channel.invokeMethod<bool>('startTigerd');
    return result ?? false;
  }

  /// Check tigerd health status.
  static Future<bool> isTigerdAlive() async {
    final result = await _channel.invokeMethod<bool>('isTigerdAlive');
    return result ?? false;
  }

  // ─────────────────────────────────────────────────────────────────────────
  // Network Proxy (via tigerd)
  // ─────────────────────────────────────────────────────────────────────────

  /// Configure proxy for a target app UID.
  static Future<bool> setProxy({
    required int uid,
    required String proxyType,
    required String host,
    required int port,
  }) async {
    final result = await _channel.invokeMethod<bool>('setProxy', {
      'uid': uid,
      'proxyType': proxyType,
      'host': host,
      'port': port,
    });
    return result ?? false;
  }

  /// Remove proxy for a target app UID.
  static Future<bool> removeProxy(int uid) async {
    final result = await _channel.invokeMethod<bool>('removeProxy', {
      'uid': uid,
    });
    return result ?? false;
  }

  // ─────────────────────────────────────────────────────────────────────────
  // Display Control (via tigerd)
  // ─────────────────────────────────────────────────────────────────────────

  /// Set physical display resolution via wm commands.
  static Future<bool> setDisplayResolution(int width, int height, int dpi) async {
    final result = await _channel.invokeMethod<bool>('setDisplayResolution', {
      'width': width,
      'height': height,
      'dpi': dpi,
    });
    return result ?? false;
  }

  /// Reset display resolution to default.
  static Future<bool> resetDisplayResolution() async {
    final result = await _channel.invokeMethod<bool>('resetDisplayResolution');
    return result ?? false;
  }

  // ─────────────────────────────────────────────────────────────────────────
  // WASM Plugin Engine
  // ─────────────────────────────────────────────────────────────────────────

  /// Load a WASM plugin from file path.
  static Future<bool> loadPlugin(String pluginPath) async {
    final result = await _channel.invokeMethod<bool>('loadPlugin', {
      'path': pluginPath,
    });
    return result ?? false;
  }

  /// Unload a WASM plugin by ID.
  static Future<bool> unloadPlugin(String pluginId) async {
    final result = await _channel.invokeMethod<bool>('unloadPlugin', {
      'pluginId': pluginId,
    });
    return result ?? false;
  }

  /// Hot-swap a WASM plugin with a new version.
  static Future<bool> hotSwapPlugin(String pluginId, String newPluginPath) async {
    final result = await _channel.invokeMethod<bool>('hotSwapPlugin', {
      'pluginId': pluginId,
      'newPath': newPluginPath,
    });
    return result ?? false;
  }

  /// List installed plugins.
  static Future<List<Map<String, dynamic>>> listPlugins() async {
    final result = await _channel.invokeMethod<List>('listPlugins');
    return result?.cast<Map<String, dynamic>>() ?? [];
  }

  // ─────────────────────────────────────────────────────────────────────────
  // Mock Data Operations
  // ─────────────────────────────────────────────────────────────────────────

  /// Clean mock data (contacts/SMS/call log).
  static Future<Map<String, dynamic>> cleanMockData(List<String> types) async {
    final result = await _channel.invokeMethod<Map>('cleanMockData', {
      'types': types, // ['contacts', 'sms', 'callLog']
    });
    return result?.cast<String, dynamic>() ?? {};
  }

  /// Generate random mock data.
  static Future<Map<String, dynamic>> generateMockData(List<String> types) async {
    final result = await _channel.invokeMethod<Map>('generateMockData', {
      'types': types,
    });
    return result?.cast<String, dynamic>() ?? {};
  }

  // ─────────────────────────────────────────────────────────────────────────
  // Certificate Installer
  // ─────────────────────────────────────────────────────────────────────────

  /// Install a CA certificate to system store.
  static Future<bool> installCertificate(String certPath) async {
    final result = await _channel.invokeMethod<bool>('installCertificate', {
      'path': certPath,
    });
    return result ?? false;
  }

  /// Remove an installed certificate by hash.
  static Future<bool> removeCertificate(String certHash) async {
    final result = await _channel.invokeMethod<bool>('removeCertificate', {
      'hash': certHash,
    });
    return result ?? false;
  }

  // ─────────────────────────────────────────────────────────────────────────
  // Cloud Sync
  // ─────────────────────────────────────────────────────────────────────────

  /// Set up cloud sync with passphrase.
  static Future<bool> setupCloudSync(String passphrase) async {
    final result = await _channel.invokeMethod<bool>('setupCloudSync', {
      'passphrase': passphrase,
    });
    return result ?? false;
  }

  /// Upload a profile to cloud.
  static Future<bool> uploadProfile(String profileId) async {
    final result = await _channel.invokeMethod<bool>('uploadProfile', {
      'profileId': profileId,
    });
    return result ?? false;
  }

  /// Download a profile from cloud.
  static Future<String?> downloadProfile(String profileId) async {
    return await _channel.invokeMethod<String>('downloadProfile', {
      'profileId': profileId,
    });
  }

  // ─────────────────────────────────────────────────────────────────────────
  // Schedule Engine
  // ─────────────────────────────────────────────────────────────────────────

  /// Create a scheduled rule.
  static Future<String> createScheduleRule(String ruleJson) async {
    final result = await _channel.invokeMethod<String>('createScheduleRule', {
      'rule': ruleJson,
    });
    return result!;
  }

  /// Update an existing scheduled rule.
  static Future<bool> updateScheduleRule(String ruleId, String ruleJson) async {
    final result = await _channel.invokeMethod<bool>('updateScheduleRule', {
      'id': ruleId,
      'rule': ruleJson,
    });
    return result ?? false;
  }

  /// Toggle a scheduled rule enabled/disabled.
  static Future<bool> toggleScheduleRule(String ruleId, bool enabled) async {
    final result = await _channel.invokeMethod<bool>('toggleScheduleRule', {
      'id': ruleId,
      'enabled': enabled,
    });
    return result ?? false;
  }

  /// Delete a scheduled rule.
  static Future<bool> deleteScheduleRule(String ruleId) async {
    final result = await _channel.invokeMethod<bool>('deleteScheduleRule', {
      'id': ruleId,
    });
    return result ?? false;
  }

  /// List all scheduled rules.
  static Future<List<Map<String, dynamic>>> listScheduleRules() async {
    final result = await _channel.invokeMethod<List>('listScheduleRules');
    return result?.cast<Map<String, dynamic>>() ?? [];
  }

  /// Execute a rule immediately (dry run).
  static Future<Map<String, dynamic>> executeRuleNow(String ruleId) async {
    final result = await _channel.invokeMethod<Map>('executeRuleNow', {
      'id': ruleId,
    });
    return result?.cast<String, dynamic>() ?? {};
  }

  /// Get schedule execution history.
  static Future<List<Map<String, dynamic>>> getScheduleHistory({
    int limit = 100,
  }) async {
    final result = await _channel.invokeMethod<List>('getScheduleHistory', {
      'limit': limit,
    });
    return result?.cast<Map<String, dynamic>>() ?? [];
  }

  /// Clear schedule execution history.
  static Future<bool> clearScheduleHistory() async {
    final result = await _channel.invokeMethod<bool>('clearScheduleHistory');
    return result ?? false;
  }

  // ─────────────────────────────────────────────────────────────────────────
  // Hook Tracer
  // ─────────────────────────────────────────────────────────────────────────

  /// Enable/disable hook tracer.
  static Future<bool> setHookTracerEnabled(bool enabled) async {
    final result = await _channel.invokeMethod<bool>('setHookTracerEnabled', {
      'enabled': enabled,
    });
    return result ?? false;
  }

  /// Get recent hook trace entries.
  static Future<List<Map<String, dynamic>>> getHookTraces({
    int limit = 100,
    String? filterApp,
    String? filterHookPoint,
  }) async {
    final result = await _channel.invokeMethod<List>('getHookTraces', {
      'limit': limit,
      if (filterApp != null) 'filterApp': filterApp,
      if (filterHookPoint != null) 'filterHookPoint': filterHookPoint,
    });
    return result?.cast<Map<String, dynamic>>() ?? [];
  }

  /// Clear all hook trace entries.
  static Future<bool> clearHookTraces() async {
    final result = await _channel.invokeMethod<bool>('clearHookTraces');
    return result ?? false;
  }

  // ─────────────────────────────────────────────────────────────────────────
  // Location Mask
  // ─────────────────────────────────────────────────────────────────────────

  /// Set mock location with full parameters.
  static Future<bool> setMockLocation(
    double latitude,
    double longitude,
    double altitude,
    double speed,
    double bearing,
    double accuracy,
  ) async {
    final result = await _channel.invokeMethod<bool>('setMockLocation', {
      'latitude': latitude,
      'longitude': longitude,
      'altitude': altitude,
      'speed': speed,
      'bearing': bearing,
      'accuracy': accuracy,
    });
    return result ?? false;
  }

  /// Import a GPX file for route simulation.
  static Future<bool> importGpx(String filePath) async {
    final result = await _channel.invokeMethod<bool>('importGpx', {
      'path': filePath,
    });
    return result ?? false;
  }

  /// Update joystick position for real-time location spoofing.
  static Future<void> updateJoystickPosition(double dx, double dy) async {
    await _channel.invokeMethod<void>('updateJoystickPosition', {
      'dx': dx,
      'dy': dy,
    });
  }

  // ─────────────────────────────────────────────────────────────────────────
  // Diagnostics
  // ─────────────────────────────────────────────────────────────────────────

  /// Run Play Integrity diagnostic check.
  static Future<Map<String, dynamic>> checkPlayIntegrity() async {
    final result = await _channel.invokeMethod<Map>('checkPlayIntegrity');
    return result?.cast<String, dynamic>() ?? {};
  }

  /// Get system status summary.
  static Future<Map<String, dynamic>> getSystemStatus() async {
    final result = await _channel.invokeMethod<Map>('getSystemStatus');
    return result?.cast<String, dynamic>() ?? {};
  }

  // ─────────────────────────────────────────────────────────────────────────
  // Risk Scoring (Requirements 9.1, 9.5, 9.6, 9.8)
  // ─────────────────────────────────────────────────────────────────────────

  /// Trigger risk scoring for a specific app when added to Xposed scope.
  ///
  /// Computes the app's fingerprinting aggressiveness score (0-100) and
  /// caches it in MMKV with 7-day TTL.
  ///
  /// Returns the computed risk score.
  static Future<int> triggerRiskScoring(String packageName) async {
    final result = await _channel.invokeMethod<int>('triggerRiskScoring', {
      'packageName': packageName,
    });
    return result ?? 0;
  }

  /// Check eBPF traffic stats for a target app and apply runtime bonus
  /// if fingerprinting endpoints are detected.
  ///
  /// When the eBPF monitor detects requests to known fingerprinting endpoints
  /// (device-api.*, fingerprint.*, risk.*, antifraud.*), the app's risk score
  /// is increased by min(endpoint_count * 10, 30), capped at 100 total.
  ///
  /// Returns the updated risk score after bonus applied.
  static Future<int> checkEbpfRiskBonus(String packageName) async {
    final result = await _channel.invokeMethod<int>('checkEbpfRiskBonus', {
      'packageName': packageName,
    });
    return result ?? 0;
  }

  // ─────────────────────────────────────────────────────────────────────────
  // Network Traffic Record & Replay (Requirements 29.1 - 29.5)
  // ─────────────────────────────────────────────────────────────────────────

  /// Start traffic recording for a target app via tigerd MITM proxy.
  static Future<bool> startTrafficRecording({
    required int uid,
    required String targetPkg,
    int proxyPort = 8899,
    bool interceptHttps = true,
    List<String> urlFilters = const [],
  }) async {
    final result = await _channel.invokeMethod<bool>('startTrafficRecording', {
      'uid': uid,
      'targetPkg': targetPkg,
      'proxyPort': proxyPort,
      'interceptHttps': interceptHttps,
      'urlFilters': urlFilters,
    });
    return result ?? false;
  }

  /// Stop traffic recording for a target app.
  static Future<bool> stopTrafficRecording(int uid) async {
    final result = await _channel.invokeMethod<bool>('stopTrafficRecording', {
      'uid': uid,
    });
    return result ?? false;
  }

  /// Get current recording status.
  static Future<Map<String, dynamic>> getRecordingStatus(int uid) async {
    final result = await _channel.invokeMethod<Map>('getRecordingStatus', {
      'uid': uid,
    });
    return result?.cast<String, dynamic>() ?? {};
  }

  /// List all replay templates from the database.
  static Future<List<Map<String, dynamic>>> listReplayTemplates() async {
    final result = await _channel.invokeMethod<List>('listReplayTemplates');
    return result?.cast<Map<String, dynamic>>() ?? [];
  }

  /// Update a replay template.
  static Future<bool> updateReplayTemplate(Map<String, dynamic> template) async {
    final result = await _channel.invokeMethod<bool>('updateReplayTemplate', template);
    return result ?? false;
  }

  /// Delete a replay template by ID.
  static Future<bool> deleteReplayTemplate(String templateId) async {
    final result = await _channel.invokeMethod<bool>('deleteReplayTemplate', {
      'id': templateId,
    });
    return result ?? false;
  }

  /// Enable/disable a replay template.
  static Future<bool> setReplayTemplateEnabled(String templateId, bool enabled) async {
    final result = await _channel.invokeMethod<bool>('setReplayTemplateEnabled', {
      'id': templateId,
      'enabled': enabled,
    });
    return result ?? false;
  }

  // ─────────────────────────────────────────────────────────────────────────
  // Generic Method Invocation (for dynamic calls)
  // ─────────────────────────────────────────────────────────────────────────

  /// Generic method invocation for dynamic platform calls.
  static Future<T?> invokeMethod<T>(String method, Map<String, dynamic> args) async {
    return await _channel.invokeMethod<T>(method, args);
  }

  // ─────────────────────────────────────────────────────────────────────────
  // Tasker Export (Requirement 24.6)
  // ─────────────────────────────────────────────────────────────────────────

  /// Export a Tasker .prj.xml project file with all OneKey operations pre-configured.
  ///
  /// The exported file can be imported into Tasker to provide ready-to-use
  /// tasks for all Tiger OneKey operations (switch_profile, execute, s5_start,
  /// s5_stop, randomize_location, clean_mock, generate_mock).
  ///
  /// [outputPath] — Optional custom output path. Defaults to
  /// /sdcard/Tasker/projects/Tiger_OneKey.prj.xml
  ///
  /// Returns a map with 'success' (bool) and 'path' (String) on success.
  static Future<Map<String, dynamic>> exportTaskerProject({String? outputPath}) async {
    final result = await _channel.invokeMethod<Map>('exportTaskerProject', {
      if (outputPath != null) 'outputPath': outputPath,
    });
    return result?.cast<String, dynamic>() ?? {'success': false};
  }

  // ─────────────────────────────────────────────────────────────────────────
  // Data Export/Import (Requirement 14.8)
  // ─────────────────────────────────────────────────────────────────────────

  /// Export all data (profiles, settings, per-app rules) to an encrypted backup file.
  /// Returns the output file path.
  static Future<String> exportAllData() async {
    final result = await _channel.invokeMethod<String>('exportAllData');
    return result!;
  }

  /// Import all data from an encrypted backup file.
  /// Opens a file picker for the user to select the backup file.
  /// Returns true if import was successful, false if cancelled or failed.
  static Future<bool> importAllData() async {
    final result = await _channel.invokeMethod<bool>('importAllData');
    return result ?? false;
  }

  /// Share a file via the system share sheet.
  static Future<void> shareFile(String filePath) async {
    await _channel.invokeMethod<void>('shareFile', {
      'filePath': filePath,
    });
  }
}
