import 'dart:async';

import 'package:flutter_riverpod/flutter_riverpod.dart';

import '../../../core/platform/method_channel.dart';
import '../../../shared/constants/app_constants.dart';

// ─────────────────────────────────────────────────────────────────────────────
// State Models
// ─────────────────────────────────────────────────────────────────────────────

/// Cloud sync setup status.
enum CloudSyncSetupStatus { notConfigured, configuring, configured, error }

/// Sync status for an individual profile.
enum ProfileSyncStatus { synced, pending, conflict, notSynced, syncing }

/// Conflict resolution choice.
enum ConflictResolution { keepLocal, keepRemote, merge }

/// Represents a profile's sync state.
class ProfileSyncInfo {
  const ProfileSyncInfo({
    required this.profileId,
    required this.profileName,
    required this.status,
    required this.syncEnabled,
    this.lastSyncedAt,
    this.localVersion,
    this.remoteVersion,
    this.conflictDetails,
  });

  final String profileId;
  final String profileName;
  final ProfileSyncStatus status;
  final bool syncEnabled;
  final DateTime? lastSyncedAt;
  final int? localVersion;
  final int? remoteVersion;
  final ConflictDetails? conflictDetails;

  ProfileSyncInfo copyWith({
    ProfileSyncStatus? status,
    bool? syncEnabled,
    DateTime? lastSyncedAt,
    int? localVersion,
    int? remoteVersion,
    ConflictDetails? conflictDetails,
  }) {
    return ProfileSyncInfo(
      profileId: profileId,
      profileName: profileName,
      status: status ?? this.status,
      syncEnabled: syncEnabled ?? this.syncEnabled,
      lastSyncedAt: lastSyncedAt ?? this.lastSyncedAt,
      localVersion: localVersion ?? this.localVersion,
      remoteVersion: remoteVersion ?? this.remoteVersion,
      conflictDetails: conflictDetails ?? this.conflictDetails,
    );
  }
}

/// Details about a sync conflict for side-by-side comparison.
class ConflictDetails {
  const ConflictDetails({
    required this.localSummary,
    required this.remoteSummary,
    required this.conflictFields,
    required this.localModifiedAt,
    required this.remoteModifiedAt,
  });

  final Map<String, dynamic> localSummary;
  final Map<String, dynamic> remoteSummary;
  final List<String> conflictFields;
  final DateTime localModifiedAt;
  final DateTime remoteModifiedAt;
}

/// Overall cloud sync state.
class CloudSyncState {
  const CloudSyncState({
    this.setupStatus = CloudSyncSetupStatus.notConfigured,
    this.isLocalFirstMode = true,
    this.profiles = const [],
    this.isSyncing = false,
    this.error,
    this.lastFullSyncAt,
  });

  final CloudSyncSetupStatus setupStatus;
  final bool isLocalFirstMode;
  final List<ProfileSyncInfo> profiles;
  final bool isSyncing;
  final String? error;
  final DateTime? lastFullSyncAt;

  CloudSyncState copyWith({
    CloudSyncSetupStatus? setupStatus,
    bool? isLocalFirstMode,
    List<ProfileSyncInfo>? profiles,
    bool? isSyncing,
    String? error,
    DateTime? lastFullSyncAt,
  }) {
    return CloudSyncState(
      setupStatus: setupStatus ?? this.setupStatus,
      isLocalFirstMode: isLocalFirstMode ?? this.isLocalFirstMode,
      profiles: profiles ?? this.profiles,
      isSyncing: isSyncing ?? this.isSyncing,
      error: error,
      lastFullSyncAt: lastFullSyncAt ?? this.lastFullSyncAt,
    );
  }
}

/// Passphrase strength level.
enum PassphraseStrength { weak, fair, good, strong, veryStrong }

/// Passphrase validation state.
class PassphraseState {
  const PassphraseState({
    this.passphrase = '',
    this.confirmPassphrase = '',
    this.strength = PassphraseStrength.weak,
    this.isValid = false,
    this.isVisible = false,
  });

  final String passphrase;
  final String confirmPassphrase;
  final PassphraseStrength strength;
  final bool isValid;
  final bool isVisible;

  PassphraseState copyWith({
    String? passphrase,
    String? confirmPassphrase,
    PassphraseStrength? strength,
    bool? isValid,
    bool? isVisible,
  }) {
    return PassphraseState(
      passphrase: passphrase ?? this.passphrase,
      confirmPassphrase: confirmPassphrase ?? this.confirmPassphrase,
      strength: strength ?? this.strength,
      isValid: isValid ?? this.isValid,
      isVisible: isVisible ?? this.isVisible,
    );
  }
}

// ─────────────────────────────────────────────────────────────────────────────
// Providers
// ─────────────────────────────────────────────────────────────────────────────

/// Main cloud sync state provider.
final cloudSyncProvider =
    StateNotifierProvider<CloudSyncNotifier, CloudSyncState>((ref) {
  return CloudSyncNotifier();
});

/// Passphrase setup state provider.
final passphraseProvider =
    StateNotifierProvider<PassphraseNotifier, PassphraseState>((ref) {
  return PassphraseNotifier();
});

// ─────────────────────────────────────────────────────────────────────────────
// Notifiers
// ─────────────────────────────────────────────────────────────────────────────

/// Manages the overall cloud sync state.
class CloudSyncNotifier extends StateNotifier<CloudSyncState> {
  CloudSyncNotifier() : super(const CloudSyncState()) {
    _checkSyncStatus();
  }

  /// Check current sync configuration status on init.
  Future<void> _checkSyncStatus() async {
    try {
      final status = await TigerPlatformBridge.getSystemStatus();
      final cloudSyncConfigured =
          status['cloudSyncConfigured'] as bool? ?? false;

      if (cloudSyncConfigured) {
        state = state.copyWith(
          setupStatus: CloudSyncSetupStatus.configured,
        );
        await refreshSyncStatus();
      }
    } catch (_) {
      // Not configured yet, stay in notConfigured state
    }
  }

  /// Set up cloud sync with the given passphrase.
  Future<bool> setupSync(String passphrase) async {
    state = state.copyWith(
      setupStatus: CloudSyncSetupStatus.configuring,
      error: null,
    );

    try {
      final success = await TigerPlatformBridge.setupCloudSync(passphrase);
      if (success) {
        state = state.copyWith(
          setupStatus: CloudSyncSetupStatus.configured,
        );
        await refreshSyncStatus();
        return true;
      } else {
        state = state.copyWith(
          setupStatus: CloudSyncSetupStatus.error,
          error: 'Failed to set up cloud sync',
        );
        return false;
      }
    } catch (e) {
      state = state.copyWith(
        setupStatus: CloudSyncSetupStatus.error,
        error: e.toString(),
      );
      return false;
    }
  }

  /// Refresh sync status for all profiles.
  Future<void> refreshSyncStatus() async {
    try {
      final profileList = await TigerPlatformBridge.listProfiles();
      final syncInfoList = <ProfileSyncInfo>[];

      for (final profile in profileList) {
        final profileId = profile['id'] as String;
        final profileName = profile['name'] as String;

        // Query sync status per profile from platform
        final syncStatus = await _getProfileSyncStatus(profileId);

        syncInfoList.add(ProfileSyncInfo(
          profileId: profileId,
          profileName: profileName,
          status: syncStatus['status'] as ProfileSyncStatus? ??
              ProfileSyncStatus.notSynced,
          syncEnabled: syncStatus['enabled'] as bool? ?? false,
          lastSyncedAt: syncStatus['lastSyncedAt'] as DateTime?,
          localVersion: syncStatus['localVersion'] as int?,
          remoteVersion: syncStatus['remoteVersion'] as int?,
          conflictDetails: syncStatus['conflictDetails'] as ConflictDetails?,
        ));
      }

      state = state.copyWith(profiles: syncInfoList);
    } catch (e) {
      state = state.copyWith(error: 'Failed to refresh sync status: $e');
    }
  }

  /// Get sync status for a single profile from platform.
  Future<Map<String, dynamic>> _getProfileSyncStatus(String profileId) async {
    try {
      final result = await TigerPlatformBridge.downloadProfile(profileId);
      // Parse sync metadata from result
      // For now, return default status
      return {
        'status': ProfileSyncStatus.notSynced,
        'enabled': false,
      };
    } catch (_) {
      return {
        'status': ProfileSyncStatus.notSynced,
        'enabled': false,
      };
    }
  }

  /// Trigger manual sync for a specific profile.
  Future<bool> syncProfile(String profileId) async {
    // Update the profile's status to syncing
    final updatedProfiles = state.profiles.map((p) {
      if (p.profileId == profileId) {
        return p.copyWith(status: ProfileSyncStatus.syncing);
      }
      return p;
    }).toList();
    state = state.copyWith(profiles: updatedProfiles, error: null);

    try {
      final success = await TigerPlatformBridge.uploadProfile(profileId);
      final finalProfiles = state.profiles.map((p) {
        if (p.profileId == profileId) {
          return p.copyWith(
            status: success
                ? ProfileSyncStatus.synced
                : ProfileSyncStatus.pending,
            lastSyncedAt: success ? DateTime.now() : p.lastSyncedAt,
          );
        }
        return p;
      }).toList();
      state = state.copyWith(profiles: finalProfiles);
      return success;
    } catch (e) {
      final errorProfiles = state.profiles.map((p) {
        if (p.profileId == profileId) {
          return p.copyWith(status: ProfileSyncStatus.pending);
        }
        return p;
      }).toList();
      state = state.copyWith(
        profiles: errorProfiles,
        error: 'Sync failed for profile: $e',
      );
      return false;
    }
  }

  /// Toggle selective sync for a profile.
  void toggleProfileSync(String profileId, bool enabled) {
    final updatedProfiles = state.profiles.map((p) {
      if (p.profileId == profileId) {
        return p.copyWith(
          syncEnabled: enabled,
          status: enabled ? ProfileSyncStatus.pending : ProfileSyncStatus.notSynced,
        );
      }
      return p;
    }).toList();
    state = state.copyWith(profiles: updatedProfiles);
  }

  /// Toggle local-first mode.
  void setLocalFirstMode(bool enabled) {
    state = state.copyWith(isLocalFirstMode: enabled);
  }

  /// Resolve a conflict for a profile.
  Future<bool> resolveConflict(
      String profileId, ConflictResolution resolution) async {
    try {
      // In a real implementation, this would call the platform to resolve
      // For now, mark as synced after resolution
      final updatedProfiles = state.profiles.map((p) {
        if (p.profileId == profileId) {
          return p.copyWith(
            status: ProfileSyncStatus.synced,
            conflictDetails: null,
            lastSyncedAt: DateTime.now(),
          );
        }
        return p;
      }).toList();
      state = state.copyWith(profiles: updatedProfiles);
      return true;
    } catch (e) {
      state = state.copyWith(error: 'Failed to resolve conflict: $e');
      return false;
    }
  }

  /// Clear error state.
  void clearError() {
    state = state.copyWith(error: null);
  }
}

/// Manages passphrase input and validation state.
class PassphraseNotifier extends StateNotifier<PassphraseState> {
  PassphraseNotifier() : super(const PassphraseState());

  /// Update passphrase and recalculate strength.
  void setPassphrase(String value) {
    final strength = _calculateStrength(value);
    final isValid = value.length >= AppConstants.cloudSyncMinPassphraseLength &&
        value == state.confirmPassphrase;
    state = state.copyWith(
      passphrase: value,
      strength: strength,
      isValid: isValid,
    );
  }

  /// Update confirm passphrase.
  void setConfirmPassphrase(String value) {
    final isValid =
        state.passphrase.length >= AppConstants.cloudSyncMinPassphraseLength &&
            state.passphrase == value;
    state = state.copyWith(
      confirmPassphrase: value,
      isValid: isValid,
    );
  }

  /// Toggle passphrase visibility.
  void toggleVisibility() {
    state = state.copyWith(isVisible: !state.isVisible);
  }

  /// Reset passphrase state.
  void reset() {
    state = const PassphraseState();
  }

  /// Calculate passphrase strength based on multiple criteria.
  PassphraseStrength _calculateStrength(String passphrase) {
    if (passphrase.isEmpty) return PassphraseStrength.weak;

    int score = 0;

    // Length scoring
    if (passphrase.length >= 12) score++;
    if (passphrase.length >= 16) score++;
    if (passphrase.length >= 20) score++;
    if (passphrase.length >= 24) score++;

    // Character variety
    if (RegExp(r'[a-z]').hasMatch(passphrase)) score++;
    if (RegExp(r'[A-Z]').hasMatch(passphrase)) score++;
    if (RegExp(r'[0-9]').hasMatch(passphrase)) score++;
    if (RegExp(r'[!@#$%^&*(),.?":{}|<>]').hasMatch(passphrase)) score++;

    // Unicode / CJK characters (extra entropy)
    if (RegExp(r'[\u4e00-\u9fff]').hasMatch(passphrase)) score += 2;

    // Penalize common patterns
    if (RegExp(r'(.)\1{2,}').hasMatch(passphrase)) score--;
    if (RegExp(r'(012|123|234|345|456|567|678|789|890)').hasMatch(passphrase)) {
      score--;
    }
    if (RegExp(r'(abc|bcd|cde|def|efg|fgh|ghi)', caseSensitive: false)
        .hasMatch(passphrase)) {
      score--;
    }

    if (score <= 2) return PassphraseStrength.weak;
    if (score <= 4) return PassphraseStrength.fair;
    if (score <= 6) return PassphraseStrength.good;
    if (score <= 8) return PassphraseStrength.strong;
    return PassphraseStrength.veryStrong;
  }
}
