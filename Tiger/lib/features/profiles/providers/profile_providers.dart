import 'dart:async';
import 'dart:convert';

import 'package:flutter_riverpod/flutter_riverpod.dart';

import '../../../core/platform/method_channel.dart';
import '../../../shared/constants/app_constants.dart';
import '../../../shared/models/profile.dart';

// ─────────────────────────────────────────────────────────────────────────────
// State Models
// ─────────────────────────────────────────────────────────────────────────────

/// Sort options for profile list.
enum ProfileSortField { name, createdAt, updatedAt, naturalScore }

/// Sort direction.
enum SortDirection { ascending, descending }

/// Profile list filter/sort state.
class ProfileListState {
  const ProfileListState({
    this.profiles = const [],
    this.searchQuery = '',
    this.sortField = ProfileSortField.updatedAt,
    this.sortDirection = SortDirection.descending,
    this.isLoading = false,
    this.error,
    this.activeProfileId,
  });

  final List<ProfileSummary> profiles;
  final String searchQuery;
  final ProfileSortField sortField;
  final SortDirection sortDirection;
  final bool isLoading;
  final String? error;
  final String? activeProfileId;

  /// Filtered and sorted profiles for display.
  List<ProfileSummary> get filteredProfiles {
    var result = profiles.toList();

    // Apply search filter
    if (searchQuery.isNotEmpty) {
      final query = searchQuery.toLowerCase();
      result = result.where((p) {
        return p.name.toLowerCase().contains(query) ||
            (p.sourceDeviceModel?.toLowerCase().contains(query) ?? false);
      }).toList();
    }

    // Apply sort
    result.sort((a, b) {
      int cmp;
      switch (sortField) {
        case ProfileSortField.name:
          cmp = a.name.compareTo(b.name);
        case ProfileSortField.createdAt:
          cmp = a.createdAt.compareTo(b.createdAt);
        case ProfileSortField.updatedAt:
          cmp = a.updatedAt.compareTo(b.updatedAt);
        case ProfileSortField.naturalScore:
          cmp = (a.naturalScore ?? 0).compareTo(b.naturalScore ?? 0);
      }
      return sortDirection == SortDirection.ascending ? cmp : -cmp;
    });

    return result;
  }

  ProfileListState copyWith({
    List<ProfileSummary>? profiles,
    String? searchQuery,
    ProfileSortField? sortField,
    SortDirection? sortDirection,
    bool? isLoading,
    String? error,
    String? activeProfileId,
  }) {
    return ProfileListState(
      profiles: profiles ?? this.profiles,
      searchQuery: searchQuery ?? this.searchQuery,
      sortField: sortField ?? this.sortField,
      sortDirection: sortDirection ?? this.sortDirection,
      isLoading: isLoading ?? this.isLoading,
      error: error,
      activeProfileId: activeProfileId ?? this.activeProfileId,
    );
  }
}

/// Profile activation state.
enum ActivationStatus { idle, activating, success, timeout, error }

class ProfileActivationState {
  const ProfileActivationState({
    this.status = ActivationStatus.idle,
    this.activatingProfileId,
    this.error,
  });

  final ActivationStatus status;
  final String? activatingProfileId;
  final String? error;

  ProfileActivationState copyWith({
    ActivationStatus? status,
    String? activatingProfileId,
    String? error,
  }) {
    return ProfileActivationState(
      status: status ?? this.status,
      activatingProfileId: activatingProfileId ?? this.activatingProfileId,
      error: error,
    );
  }
}

// ─────────────────────────────────────────────────────────────────────────────
// Providers
// ─────────────────────────────────────────────────────────────────────────────

/// Main profile list state provider.
final profileListProvider =
    StateNotifierProvider<ProfileListNotifier, ProfileListState>((ref) {
  return ProfileListNotifier();
});

/// Profile activation state provider.
final profileActivationProvider =
    StateNotifierProvider<ProfileActivationNotifier, ProfileActivationState>(
        (ref) {
  return ProfileActivationNotifier(ref);
});

// ─────────────────────────────────────────────────────────────────────────────
// Notifiers
// ─────────────────────────────────────────────────────────────────────────────

/// Manages the profile list state including CRUD, search, and sort.
class ProfileListNotifier extends StateNotifier<ProfileListState> {
  ProfileListNotifier() : super(const ProfileListState()) {
    loadProfiles();
  }

  /// Load all profiles from the platform layer.
  Future<void> loadProfiles() async {
    state = state.copyWith(isLoading: true, error: null);
    try {
      final rawProfiles = await TigerPlatformBridge.listProfiles();
      final profiles = rawProfiles.map((json) {
        return ProfileSummary(
          id: json['id'] as String,
          name: json['name'] as String,
          isActive: json['isActive'] as bool? ?? false,
          createdAt: DateTime.parse(
              json['createdAt'] as String? ?? DateTime.now().toIso8601String()),
          updatedAt: DateTime.parse(
              json['updatedAt'] as String? ?? DateTime.now().toIso8601String()),
          sourceDeviceModel: json['sourceDeviceModel'] as String?,
          naturalScore: json['naturalScore'] as int?,
        );
      }).toList();

      final activeId = profiles.where((p) => p.isActive).firstOrNull?.id;

      state = state.copyWith(
        profiles: profiles,
        isLoading: false,
        activeProfileId: activeId,
      );
    } catch (e) {
      state = state.copyWith(
        isLoading: false,
        error: e.toString(),
      );
    }
  }

  /// Update search query.
  void setSearchQuery(String query) {
    state = state.copyWith(searchQuery: query);
  }

  /// Update sort field and direction.
  void setSort(ProfileSortField field, SortDirection direction) {
    state = state.copyWith(sortField: field, sortDirection: direction);
  }

  /// Create a new profile.
  Future<String?> createProfile(String name, Map<String, dynamic> config) async {
    try {
      final configJson = jsonEncode(config);
      final newId = await TigerPlatformBridge.createProfile(name, configJson);
      await loadProfiles();
      return newId;
    } catch (e) {
      state = state.copyWith(error: 'Failed to create profile: $e');
      return null;
    }
  }

  /// Delete a profile by ID.
  Future<bool> deleteProfile(String profileId) async {
    try {
      final success = await TigerPlatformBridge.deleteProfile(profileId);
      if (success) {
        await loadProfiles();
      }
      return success;
    } catch (e) {
      state = state.copyWith(error: 'Failed to delete profile: $e');
      return false;
    }
  }

  /// Duplicate a profile.
  Future<String?> duplicateProfile(String profileId) async {
    try {
      final newId = await TigerPlatformBridge.duplicateProfile(profileId);
      await loadProfiles();
      return newId;
    } catch (e) {
      state = state.copyWith(error: 'Failed to duplicate profile: $e');
      return null;
    }
  }

  /// Import a profile from .tiger file.
  Future<String?> importProfile(String filePath) async {
    try {
      final newId = await TigerPlatformBridge.importProfile(filePath);
      await loadProfiles();
      return newId;
    } catch (e) {
      state = state.copyWith(error: 'Failed to import profile: $e');
      return null;
    }
  }

  /// Export a profile to .tiger file.
  Future<String?> exportProfile(String profileId, String outputPath) async {
    try {
      final path =
          await TigerPlatformBridge.exportProfile(profileId, outputPath);
      return path;
    } catch (e) {
      state = state.copyWith(error: 'Failed to export profile: $e');
      return null;
    }
  }

  /// Clear error state.
  void clearError() {
    state = state.copyWith(error: null);
  }
}

/// Manages profile activation with timeout handling.
class ProfileActivationNotifier extends StateNotifier<ProfileActivationState> {
  ProfileActivationNotifier(this._ref)
      : super(const ProfileActivationState());

  final Ref _ref;
  Timer? _timeoutTimer;

  /// Activate a profile with 2-second timeout indicator.
  Future<void> activateProfile(String profileId) async {
    // Cancel any existing timeout timer
    _timeoutTimer?.cancel();

    state = ProfileActivationState(
      status: ActivationStatus.activating,
      activatingProfileId: profileId,
    );

    // Start timeout timer
    _timeoutTimer = Timer(
      Duration(milliseconds: AppConstants.profileActivationTimeout),
      () {
        if (state.status == ActivationStatus.activating) {
          state = state.copyWith(status: ActivationStatus.timeout);
        }
      },
    );

    try {
      final success = await TigerPlatformBridge.activateProfile(profileId);
      _timeoutTimer?.cancel();

      if (success) {
        state = const ProfileActivationState(status: ActivationStatus.success);
        // Refresh profile list to update active indicator
        _ref.read(profileListProvider.notifier).loadProfiles();
      } else {
        state = const ProfileActivationState(
          status: ActivationStatus.error,
          error: 'Activation failed',
        );
      }
    } catch (e) {
      _timeoutTimer?.cancel();
      state = ProfileActivationState(
        status: ActivationStatus.error,
        error: e.toString(),
      );
    }
  }

  /// Reset activation state to idle.
  void reset() {
    _timeoutTimer?.cancel();
    state = const ProfileActivationState();
  }

  @override
  void dispose() {
    _timeoutTimer?.cancel();
    super.dispose();
  }
}
