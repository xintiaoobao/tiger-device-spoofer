import 'package:flutter/material.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';

import '../../../core/platform/method_channel.dart';

// ─────────────────────────────────────────────────────────────────────────────
// Enums & State Models
// ─────────────────────────────────────────────────────────────────────────────

/// Supported crypto modes.
enum CryptoMode {
  /// AES-256-GCM (International standard).
  international,

  /// SM4-GCM (Chinese national standard / 国密).
  chinese,
}

/// Supported app languages.
enum AppLanguage {
  zhCN('zh_CN', '简体中文'),
  zhTW('zh_TW', '繁體中文'),
  en('en', 'English'),
  ja('ja', '日本語'),
  ko('ko', '한국어');

  const AppLanguage(this.code, this.displayName);

  final String code;
  final String displayName;

  Locale get locale {
    final parts = code.split('_');
    return parts.length > 1 ? Locale(parts[0], parts[1]) : Locale(parts[0]);
  }
}

/// Settings state holding all user preferences.
class SettingsState {
  const SettingsState({
    this.themeMode = ThemeMode.system,
    this.language = AppLanguage.zhCN,
    this.cryptoMode = CryptoMode.international,
    this.hookTracerEnabled = false,
    this.verboseLogging = false,
    this.autoStartOnBoot = true,
    this.showFloatingWindow = false,
    this.notificationsEnabled = true,
    this.appVersion = '1.0.0',
    this.buildNumber = '1',
    this.rustCoreVersion = '',
    this.isLoading = false,
  });

  final ThemeMode themeMode;
  final AppLanguage language;
  final CryptoMode cryptoMode;
  final bool hookTracerEnabled;
  final bool verboseLogging;
  final bool autoStartOnBoot;
  final bool showFloatingWindow;
  final bool notificationsEnabled;
  final String appVersion;
  final String buildNumber;
  final String rustCoreVersion;
  final bool isLoading;

  SettingsState copyWith({
    ThemeMode? themeMode,
    AppLanguage? language,
    CryptoMode? cryptoMode,
    bool? hookTracerEnabled,
    bool? verboseLogging,
    bool? autoStartOnBoot,
    bool? showFloatingWindow,
    bool? notificationsEnabled,
    String? appVersion,
    String? buildNumber,
    String? rustCoreVersion,
    bool? isLoading,
  }) {
    return SettingsState(
      themeMode: themeMode ?? this.themeMode,
      language: language ?? this.language,
      cryptoMode: cryptoMode ?? this.cryptoMode,
      hookTracerEnabled: hookTracerEnabled ?? this.hookTracerEnabled,
      verboseLogging: verboseLogging ?? this.verboseLogging,
      autoStartOnBoot: autoStartOnBoot ?? this.autoStartOnBoot,
      showFloatingWindow: showFloatingWindow ?? this.showFloatingWindow,
      notificationsEnabled: notificationsEnabled ?? this.notificationsEnabled,
      appVersion: appVersion ?? this.appVersion,
      buildNumber: buildNumber ?? this.buildNumber,
      rustCoreVersion: rustCoreVersion ?? this.rustCoreVersion,
      isLoading: isLoading ?? this.isLoading,
    );
  }
}

// ─────────────────────────────────────────────────────────────────────────────
// Provider
// ─────────────────────────────────────────────────────────────────────────────

/// Global settings state provider.
final settingsProvider =
    StateNotifierProvider<SettingsNotifier, SettingsState>((ref) {
  return SettingsNotifier();
});

/// Settings state notifier managing theme, language, crypto mode, and dev options.
class SettingsNotifier extends StateNotifier<SettingsState> {
  SettingsNotifier() : super(const SettingsState());

  /// Set the app theme mode (light / dark / system).
  void setThemeMode(ThemeMode mode) {
    state = state.copyWith(themeMode: mode);
  }

  /// Set the app language.
  void setLanguage(AppLanguage language) {
    state = state.copyWith(language: language);
  }

  /// Switch crypto mode between International (AES) and Chinese (SM4).
  Future<void> setCryptoMode(CryptoMode mode) async {
    state = state.copyWith(isLoading: true);
    try {
      final modeStr =
          mode == CryptoMode.international ? 'international' : 'chinese';
      await TigerPlatformBridge.setCryptoMode(modeStr);
      state = state.copyWith(cryptoMode: mode, isLoading: false);
    } catch (_) {
      // Revert on failure
      state = state.copyWith(isLoading: false);
    }
  }

  /// Toggle HookTracer on/off.
  Future<void> setHookTracerEnabled(bool enabled) async {
    try {
      await TigerPlatformBridge.setHookTracerEnabled(enabled);
      state = state.copyWith(hookTracerEnabled: enabled);
    } catch (_) {
      // Silently fail - state unchanged
    }
  }

  /// Toggle verbose logging.
  void setVerboseLogging(bool enabled) {
    state = state.copyWith(verboseLogging: enabled);
  }

  /// Toggle auto-start on boot.
  void setAutoStartOnBoot(bool enabled) {
    state = state.copyWith(autoStartOnBoot: enabled);
  }

  /// Toggle floating window display.
  void setShowFloatingWindow(bool enabled) {
    state = state.copyWith(showFloatingWindow: enabled);
  }

  /// Toggle notifications.
  void setNotificationsEnabled(bool enabled) {
    state = state.copyWith(notificationsEnabled: enabled);
  }

  /// Reset all settings to defaults.
  void resetToDefaults() {
    state = const SettingsState();
  }
}
