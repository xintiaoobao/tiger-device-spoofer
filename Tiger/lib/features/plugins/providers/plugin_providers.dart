import 'dart:async';

import 'package:flutter/services.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';

import '../../../core/platform/method_channel.dart';

// ─────────────────────────────────────────────────────────────────────────────
// Models
// ─────────────────────────────────────────────────────────────────────────────

/// Ed25519 signature verification status for a WASM plugin.
enum PluginSignatureStatus {
  /// Signature verified successfully against known public key.
  verified,
  /// Plugin has no signature or signature could not be checked.
  unverified,
  /// Signature check failed — possible tampering.
  invalid,
}

/// Plugin configuration entry (key-value with type info).
class PluginConfigEntry {
  const PluginConfigEntry({
    required this.key,
    required this.label,
    required this.type,
    this.value,
    this.defaultValue,
    this.description,
    this.options,
  });

  final String key;
  final String label;
  final PluginConfigType type;
  final dynamic value;
  final dynamic defaultValue;
  final String? description;
  /// For [PluginConfigType.select] — available options.
  final List<String>? options;

  factory PluginConfigEntry.fromJson(Map<String, dynamic> json) {
    return PluginConfigEntry(
      key: json['key'] as String? ?? '',
      label: json['label'] as String? ?? '',
      type: PluginConfigType.values.firstWhere(
        (t) => t.name == (json['type'] as String? ?? 'string'),
        orElse: () => PluginConfigType.string,
      ),
      value: json['value'],
      defaultValue: json['defaultValue'],
      description: json['description'] as String?,
      options: (json['options'] as List?)?.cast<String>(),
    );
  }
}

/// Supported plugin configuration value types.
enum PluginConfigType { string, number, boolean, select }

/// Represents an installed WASM plugin.
class PluginInfo {
  const PluginInfo({
    required this.id,
    required this.name,
    required this.version,
    required this.author,
    required this.description,
    required this.capabilities,
    required this.permissions,
    required this.sizeBytes,
    required this.isEnabled,
    this.minTigerVersion,
    this.installedAt,
    this.signatureStatus = PluginSignatureStatus.unverified,
    this.signatureFingerprint,
    this.configEntries = const [],
  });

  final String id;
  final String name;
  final String version;
  final String author;
  final String description;
  final List<String> capabilities;
  final List<String> permissions;
  final int sizeBytes;
  final bool isEnabled;
  final String? minTigerVersion;
  final DateTime? installedAt;
  /// Ed25519 signature verification status.
  final PluginSignatureStatus signatureStatus;
  /// Short fingerprint of the signing public key (hex, first 8 bytes).
  final String? signatureFingerprint;
  /// Per-plugin configuration entries.
  final List<PluginConfigEntry> configEntries;

  /// Human-readable file size.
  String get formattedSize {
    if (sizeBytes < 1024) return '$sizeBytes B';
    if (sizeBytes < 1024 * 1024) {
      return '${(sizeBytes / 1024).toStringAsFixed(1)} KB';
    }
    return '${(sizeBytes / (1024 * 1024)).toStringAsFixed(1)} MB';
  }

  factory PluginInfo.fromJson(Map<String, dynamic> json) {
    return PluginInfo(
      id: json['id'] as String? ?? '',
      name: json['name'] as String? ?? 'Unknown Plugin',
      version: json['version'] as String? ?? '0.0.0',
      author: json['author'] as String? ?? 'Unknown',
      description: json['description'] as String? ?? '',
      capabilities: (json['capabilities'] as List?)?.cast<String>() ?? [],
      permissions: (json['permissions'] as List?)?.cast<String>() ?? [],
      sizeBytes: json['sizeBytes'] as int? ?? 0,
      isEnabled: json['isEnabled'] as bool? ?? true,
      minTigerVersion: json['minTigerVersion'] as String?,
      installedAt: json['installedAt'] != null
          ? DateTime.tryParse(json['installedAt'] as String)
          : null,
      signatureStatus: PluginSignatureStatus.values.firstWhere(
        (s) => s.name == (json['signatureStatus'] as String? ?? 'unverified'),
        orElse: () => PluginSignatureStatus.unverified,
      ),
      signatureFingerprint: json['signatureFingerprint'] as String?,
      configEntries: (json['configEntries'] as List?)
              ?.map((e) => PluginConfigEntry.fromJson(e as Map<String, dynamic>))
              .toList() ??
          [],
    );
  }
}

/// Represents a plugin available in the marketplace catalog.
class MarketplacePlugin {
  const MarketplacePlugin({
    required this.id,
    required this.name,
    required this.version,
    required this.author,
    required this.description,
    required this.capabilities,
    required this.sizeBytes,
    this.downloads = 0,
    this.rating = 0.0,
    this.isInstalled = false,
  });

  final String id;
  final String name;
  final String version;
  final String author;
  final String description;
  final List<String> capabilities;
  final int sizeBytes;
  final int downloads;
  final double rating;
  final bool isInstalled;

  /// Human-readable file size.
  String get formattedSize {
    if (sizeBytes < 1024) return '$sizeBytes B';
    if (sizeBytes < 1024 * 1024) {
      return '${(sizeBytes / 1024).toStringAsFixed(1)} KB';
    }
    return '${(sizeBytes / (1024 * 1024)).toStringAsFixed(1)} MB';
  }
}

// ─────────────────────────────────────────────────────────────────────────────
// State
// ─────────────────────────────────────────────────────────────────────────────

/// Tab selection for the plugin page.
enum PluginTab { installed, marketplace }

/// State for the plugin management page.
class PluginPageState {
  const PluginPageState({
    this.installedPlugins = const [],
    this.marketplacePlugins = const [],
    this.currentTab = PluginTab.installed,
    this.isLoading = true,
    this.isInstalling = false,
    this.isHotReloading = false,
    this.error,
    this.searchQuery = '',
  });

  final List<PluginInfo> installedPlugins;
  final List<MarketplacePlugin> marketplacePlugins;
  final PluginTab currentTab;
  final bool isLoading;
  final bool isInstalling;
  final bool isHotReloading;
  final String? error;
  final String searchQuery;

  /// Filtered installed plugins based on search query.
  List<PluginInfo> get filteredInstalled {
    if (searchQuery.isEmpty) return installedPlugins;
    final query = searchQuery.toLowerCase();
    return installedPlugins.where((p) {
      return p.name.toLowerCase().contains(query) ||
          p.author.toLowerCase().contains(query) ||
          p.description.toLowerCase().contains(query);
    }).toList();
  }

  /// Filtered marketplace plugins based on search query.
  List<MarketplacePlugin> get filteredMarketplace {
    if (searchQuery.isEmpty) return marketplacePlugins;
    final query = searchQuery.toLowerCase();
    return marketplacePlugins.where((p) {
      return p.name.toLowerCase().contains(query) ||
          p.author.toLowerCase().contains(query) ||
          p.description.toLowerCase().contains(query);
    }).toList();
  }

  PluginPageState copyWith({
    List<PluginInfo>? installedPlugins,
    List<MarketplacePlugin>? marketplacePlugins,
    PluginTab? currentTab,
    bool? isLoading,
    bool? isInstalling,
    bool? isHotReloading,
    String? error,
    String? searchQuery,
  }) {
    return PluginPageState(
      installedPlugins: installedPlugins ?? this.installedPlugins,
      marketplacePlugins: marketplacePlugins ?? this.marketplacePlugins,
      currentTab: currentTab ?? this.currentTab,
      isLoading: isLoading ?? this.isLoading,
      isInstalling: isInstalling ?? this.isInstalling,
      isHotReloading: isHotReloading ?? this.isHotReloading,
      error: error,
      searchQuery: searchQuery ?? this.searchQuery,
    );
  }
}

// ─────────────────────────────────────────────────────────────────────────────
// Notifier
// ─────────────────────────────────────────────────────────────────────────────

/// Manages plugin page state: listing, install, uninstall, enable/disable, hot-reload.
class PluginPageNotifier extends StateNotifier<PluginPageState> {
  PluginPageNotifier() : super(const PluginPageState()) {
    _loadPlugins();
  }

  /// Load installed plugins from the platform layer.
  Future<void> _loadPlugins() async {
    state = state.copyWith(isLoading: true, error: null);
    try {
      final rawPlugins = await TigerPlatformBridge.listPlugins();
      final plugins = rawPlugins.map((json) => PluginInfo.fromJson(json)).toList();

      state = state.copyWith(
        installedPlugins: plugins,
        isLoading: false,
      );
    } on PlatformException catch (e) {
      state = state.copyWith(
        installedPlugins: _getMockPlugins(),
        isLoading: false,
        error: e.message,
      );
    } catch (e) {
      state = state.copyWith(
        installedPlugins: _getMockPlugins(),
        isLoading: false,
        error: e.toString(),
      );
    }

    // Also load marketplace (future: remote catalog)
    _loadMarketplace();
  }

  /// Load marketplace catalog (currently local/mock, future: remote).
  Future<void> _loadMarketplace() async {
    // Future: fetch from remote catalog API
    // For now, provide placeholder marketplace entries
    state = state.copyWith(
      marketplacePlugins: _getMockMarketplace(),
    );
  }

  /// Refresh the plugin list.
  Future<void> refresh() async {
    await _loadPlugins();
  }

  /// Switch between installed and marketplace tabs.
  void setTab(PluginTab tab) {
    state = state.copyWith(currentTab: tab);
  }

  /// Update search query.
  void setSearchQuery(String query) {
    state = state.copyWith(searchQuery: query);
  }

  /// Enable or disable a plugin.
  Future<bool> togglePlugin(String pluginId, bool enabled) async {
    try {
      if (enabled) {
        final success = await TigerPlatformBridge.loadPlugin(pluginId);
        if (!success) return false;
      } else {
        final success = await TigerPlatformBridge.unloadPlugin(pluginId);
        if (!success) return false;
      }

      // Update local state
      final updated = state.installedPlugins.map((p) {
        if (p.id == pluginId) {
          return PluginInfo(
            id: p.id,
            name: p.name,
            version: p.version,
            author: p.author,
            description: p.description,
            capabilities: p.capabilities,
            permissions: p.permissions,
            sizeBytes: p.sizeBytes,
            isEnabled: enabled,
            minTigerVersion: p.minTigerVersion,
            installedAt: p.installedAt,
            signatureStatus: p.signatureStatus,
            signatureFingerprint: p.signatureFingerprint,
            configEntries: p.configEntries,
          );
        }
        return p;
      }).toList();

      state = state.copyWith(installedPlugins: updated);
      return true;
    } catch (e) {
      state = state.copyWith(error: 'Failed to toggle plugin: $e');
      return false;
    }
  }

  /// Install a plugin from a .tiger-plugin file path.
  Future<bool> installFromFile(String filePath) async {
    state = state.copyWith(isInstalling: true, error: null);
    try {
      final success = await TigerPlatformBridge.loadPlugin(filePath);
      if (success) {
        await _loadPlugins();
      }
      state = state.copyWith(isInstalling: false);
      return success;
    } catch (e) {
      state = state.copyWith(
        isInstalling: false,
        error: 'Install failed: $e',
      );
      return false;
    }
  }

  /// Uninstall a plugin by ID.
  Future<bool> uninstallPlugin(String pluginId) async {
    try {
      final success = await TigerPlatformBridge.unloadPlugin(pluginId);
      if (success) {
        final updated = state.installedPlugins
            .where((p) => p.id != pluginId)
            .toList();
        state = state.copyWith(installedPlugins: updated);
      }
      return success;
    } catch (e) {
      state = state.copyWith(error: 'Uninstall failed: $e');
      return false;
    }
  }

  /// Hot-reload a plugin (development feature).
  Future<bool> hotReloadPlugin(String pluginId, String newPath) async {
    state = state.copyWith(isHotReloading: true, error: null);
    try {
      final success = await TigerPlatformBridge.hotSwapPlugin(pluginId, newPath);
      state = state.copyWith(isHotReloading: false);
      if (success) {
        await _loadPlugins();
      }
      return success;
    } catch (e) {
      state = state.copyWith(
        isHotReloading: false,
        error: 'Hot-reload failed: $e',
      );
      return false;
    }
  }

  /// Clear error state.
  void clearError() {
    state = state.copyWith(error: null);
  }

  /// Update a plugin's configuration entry.
  Future<bool> updatePluginConfig(
      String pluginId, String key, dynamic value) async {
    try {
      final success = await TigerPlatformBridge.invokeMethod<bool>(
        'updatePluginConfig',
        {'pluginId': pluginId, 'key': key, 'value': value},
      );
      if (success == true) {
        // Update local state
        final updated = state.installedPlugins.map((p) {
          if (p.id == pluginId) {
            final updatedEntries = p.configEntries.map((entry) {
              if (entry.key == key) {
                return PluginConfigEntry(
                  key: entry.key,
                  label: entry.label,
                  type: entry.type,
                  value: value,
                  defaultValue: entry.defaultValue,
                  description: entry.description,
                  options: entry.options,
                );
              }
              return entry;
            }).toList();
            return PluginInfo(
              id: p.id,
              name: p.name,
              version: p.version,
              author: p.author,
              description: p.description,
              capabilities: p.capabilities,
              permissions: p.permissions,
              sizeBytes: p.sizeBytes,
              isEnabled: p.isEnabled,
              minTigerVersion: p.minTigerVersion,
              installedAt: p.installedAt,
              signatureStatus: p.signatureStatus,
              signatureFingerprint: p.signatureFingerprint,
              configEntries: updatedEntries,
            );
          }
          return p;
        }).toList();
        state = state.copyWith(installedPlugins: updated);
        return true;
      }
      return false;
    } catch (e) {
      state = state.copyWith(error: '配置更新失败: $e');
      return false;
    }
  }

  /// Mock plugins for development/testing when platform is unavailable.
  List<PluginInfo> _getMockPlugins() {
    return [
      PluginInfo(
        id: 'plugin-custom-build',
        name: 'Custom Build Hook',
        version: '1.2.0',
        author: 'tiger-dev',
        description: 'Custom Build.MODEL replacement with advanced pattern matching',
        capabilities: ['hook_java_method', 'read_profile'],
        permissions: ['modify_build_fields'],
        sizeBytes: 45056,
        isEnabled: true,
        minTigerVersion: '1.0.0',
        installedAt: DateTime.now().subtract(const Duration(days: 7)),
        signatureStatus: PluginSignatureStatus.verified,
        signatureFingerprint: 'a1b2c3d4e5f6',
        configEntries: [
          const PluginConfigEntry(
            key: 'match_pattern',
            label: '匹配模式',
            type: PluginConfigType.string,
            value: '.*',
            defaultValue: '.*',
            description: '正则表达式匹配目标字段',
          ),
          const PluginConfigEntry(
            key: 'replace_mode',
            label: '替换模式',
            type: PluginConfigType.select,
            value: 'exact',
            defaultValue: 'exact',
            options: ['exact', 'regex', 'prefix'],
          ),
        ],
      ),
      PluginInfo(
        id: 'plugin-anti-detect',
        name: 'Advanced Anti-Detection',
        version: '2.0.1',
        author: 'security-lab',
        description: 'Enhanced detection evasion for banking apps with runtime class hiding',
        capabilities: ['hook_java_method', 'hook_native', 'read_profile'],
        permissions: ['modify_build_fields', 'intercept_file_read', 'modify_proc'],
        sizeBytes: 128000,
        isEnabled: true,
        minTigerVersion: '1.0.0',
        installedAt: DateTime.now().subtract(const Duration(days: 3)),
        signatureStatus: PluginSignatureStatus.verified,
        signatureFingerprint: 'f7e8d9c0b1a2',
        configEntries: [
          const PluginConfigEntry(
            key: 'evasion_level',
            label: '规避等级',
            type: PluginConfigType.select,
            value: 'high',
            defaultValue: 'medium',
            options: ['low', 'medium', 'high', 'paranoid'],
            description: '越高越安全但性能开销越大',
          ),
          const PluginConfigEntry(
            key: 'hide_root',
            label: '隐藏Root',
            type: PluginConfigType.boolean,
            value: true,
            defaultValue: true,
          ),
          const PluginConfigEntry(
            key: 'max_retries',
            label: '最大重试次数',
            type: PluginConfigType.number,
            value: 3,
            defaultValue: 3,
          ),
        ],
      ),
      PluginInfo(
        id: 'plugin-gps-noise',
        name: 'GPS Noise Injector',
        version: '1.0.0',
        author: 'location-tools',
        description: 'Adds realistic GPS noise patterns to spoofed locations',
        capabilities: ['read_profile', 'hook_java_method'],
        permissions: ['modify_location'],
        sizeBytes: 32768,
        isEnabled: false,
        minTigerVersion: '1.0.0',
        installedAt: DateTime.now().subtract(const Duration(days: 14)),
        signatureStatus: PluginSignatureStatus.unverified,
        configEntries: [
          const PluginConfigEntry(
            key: 'noise_radius',
            label: '噪声半径(米)',
            type: PluginConfigType.number,
            value: 10,
            defaultValue: 5,
            description: 'GPS坐标随机偏移的最大半径',
          ),
        ],
      ),
      PluginInfo(
        id: 'plugin-tampered-example',
        name: 'Suspicious Plugin',
        version: '0.9.0',
        author: 'unknown-source',
        description: 'Example of a plugin with invalid signature for testing',
        capabilities: ['hook_java_method'],
        permissions: ['modify_build_fields'],
        sizeBytes: 22000,
        isEnabled: false,
        minTigerVersion: '1.0.0',
        installedAt: DateTime.now().subtract(const Duration(days: 1)),
        signatureStatus: PluginSignatureStatus.invalid,
        configEntries: [],
      ),
    ];
  }

  /// Mock marketplace entries (future: fetched from remote catalog).
  List<MarketplacePlugin> _getMockMarketplace() {
    return [
      const MarketplacePlugin(
        id: 'market-fingerprint-pro',
        name: 'Fingerprint Pro',
        version: '3.1.0',
        author: 'fp-team',
        description: 'Advanced Canvas/WebGL fingerprint defense with per-site noise seeds',
        capabilities: ['hook_java_method', 'inject_js', 'read_profile'],
        sizeBytes: 256000,
        downloads: 12500,
        rating: 4.8,
      ),
      const MarketplacePlugin(
        id: 'market-battery-sim',
        name: 'Battery Simulator',
        version: '1.5.0',
        author: 'hw-spoof',
        description: 'Realistic battery drain simulation with temperature correlation',
        capabilities: ['hook_java_method', 'read_profile'],
        sizeBytes: 64000,
        downloads: 8200,
        rating: 4.5,
      ),
      const MarketplacePlugin(
        id: 'market-network-shape',
        name: 'Network Shaper',
        version: '2.0.0',
        author: 'net-tools',
        description: 'Traffic shaping and latency simulation for realistic network behavior',
        capabilities: ['hook_java_method', 'hook_native', 'network_access'],
        sizeBytes: 192000,
        downloads: 5600,
        rating: 4.3,
      ),
      const MarketplacePlugin(
        id: 'market-sensor-replay',
        name: 'Sensor Replay',
        version: '1.2.0',
        author: 'sensor-lab',
        description: 'Record and replay real sensor data for perfect device emulation',
        capabilities: ['hook_java_method', 'read_profile', 'file_access'],
        sizeBytes: 96000,
        downloads: 3400,
        rating: 4.6,
      ),
    ];
  }
}

// ─────────────────────────────────────────────────────────────────────────────
// Provider
// ─────────────────────────────────────────────────────────────────────────────

/// Provider for the plugin page state notifier.
final pluginPageProvider =
    StateNotifierProvider<PluginPageNotifier, PluginPageState>((ref) {
  return PluginPageNotifier();
});
