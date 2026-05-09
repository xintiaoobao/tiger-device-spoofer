import '../../../core/platform/method_channel.dart';
import '../presentation/traffic_replay_page.dart';

/// Service layer for network traffic record & replay operations.
///
/// Provides a clean interface between the UI layer and the platform bridge,
/// handling data transformation and error mapping.
///
/// Requirements: 29.1, 29.2, 29.3, 29.4, 29.5
class ReplayService {
  const ReplayService._();

  /// Singleton instance.
  static const ReplayService instance = ReplayService._();

  // ─────────────────────────────────────────────────────────────────────────
  // Recording Control (via tigerd MITM proxy)
  // ─────────────────────────────────────────────────────────────────────────

  /// Start recording traffic for a target application.
  ///
  /// Sets up iptables REDIRECT rules and starts the MITM proxy in tigerd.
  /// Requires:
  /// - Root access (tigerd running)
  /// - Valid target app UID
  /// - For HTTPS interception: user CA cert installed in system store
  Future<bool> startRecording({
    required int uid,
    required String targetPkg,
    int proxyPort = 8899,
    bool interceptHttps = true,
    List<String> urlFilters = const [],
  }) async {
    return await TigerPlatformBridge.startTrafficRecording(
      uid: uid,
      targetPkg: targetPkg,
      proxyPort: proxyPort,
      interceptHttps: interceptHttps,
      urlFilters: urlFilters,
    );
  }

  /// Stop recording traffic for a target application.
  ///
  /// Removes iptables rules and kills the MITM proxy process.
  /// Captured entries are finalized and available for import.
  Future<bool> stopRecording(int uid) async {
    return await TigerPlatformBridge.stopTrafficRecording(uid);
  }

  /// Get the current recording status.
  ///
  /// Returns recording state including captured count and duration.
  Future<RecordingStatus> getRecordingStatus(int uid) async {
    final result = await TigerPlatformBridge.getRecordingStatus(uid);
    return RecordingStatus.fromMap(result);
  }

  // ─────────────────────────────────────────────────────────────────────────
  // Template Management (Room database via method channel)
  // ─────────────────────────────────────────────────────────────────────────

  /// List all replay templates from the database.
  Future<List<ReplayTemplateEntry>> listTemplates() async {
    final result = await TigerPlatformBridge.listReplayTemplates();
    return result.map(ReplayTemplateEntry.fromMap).toList();
  }

  /// Update a replay template.
  Future<bool> updateTemplate(ReplayTemplateEntry template) async {
    return await TigerPlatformBridge.updateReplayTemplate(template.toMap());
  }

  /// Delete a replay template by ID.
  Future<bool> deleteTemplate(String templateId) async {
    return await TigerPlatformBridge.deleteReplayTemplate(templateId);
  }

  /// Enable or disable a replay template.
  ///
  /// When enabled, the Xposed NetworkReplayHook will intercept matching
  /// requests and return the template response instead of making a real
  /// network call. Only affects explicitly selected URLs (Requirement 29.5).
  Future<bool> setTemplateEnabled(String templateId, bool enabled) async {
    return await TigerPlatformBridge.setReplayTemplateEnabled(
      templateId,
      enabled,
    );
  }

  /// Import captured entries from a recording session into the database.
  ///
  /// This triggers the ReplayRepository to scan the recording output
  /// directory and import new entries with auto-sanitization.
  Future<int> importRecordingSession(String sessionDir) async {
    final result = await TigerPlatformBridge.invokeMethod<int>(
      'importRecordingSession',
      {'sessionDir': sessionDir},
    );
    return result ?? 0;
  }

  /// Disable all replay templates at once.
  Future<bool> disableAll() async {
    final result = await TigerPlatformBridge.invokeMethod<bool>(
      'disableAllReplayTemplates',
      {},
    );
    return result ?? false;
  }

  /// Enable all templates for a specific package.
  Future<bool> enableAllForPackage(String packageName) async {
    final result = await TigerPlatformBridge.invokeMethod<bool>(
      'enableAllReplayTemplatesForPkg',
      {'packageName': packageName},
    );
    return result ?? false;
  }
}
