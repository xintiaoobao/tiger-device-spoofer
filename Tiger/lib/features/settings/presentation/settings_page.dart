import 'dart:io';

import 'package:flutter/material.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:go_router/go_router.dart';

import '../../../core/platform/method_channel.dart';
import '../providers/settings_providers.dart';

/// Settings Page — 主题、语言、云同步、自启动、通知、数据导出/导入。
///
/// Features:
/// - Language selection dropdown (语言选择)
/// - Theme toggle (light/dark/system) with Material 3 dynamic color (主题切换)
/// - Cloud sync configuration (云同步配置)
/// - Auto-start toggle (开机自启)
/// - Notification preferences (通知偏好)
/// - Data export/import functionality (数据导出/导入)
///
/// Requirements: 14.8, 14.9, 14.10
class SettingsPage extends ConsumerWidget {
  const SettingsPage({super.key});

  @override
  Widget build(BuildContext context, WidgetRef ref) {
    final theme = Theme.of(context);
    final colorScheme = theme.colorScheme;
    final settings = ref.watch(settingsProvider);

    return Scaffold(
      appBar: AppBar(
        title: const Text('设置'),
      ),
      body: ListView(
        padding: const EdgeInsets.symmetric(vertical: 8),
        children: [
          // ─── Appearance Section (外观) ─────────────────────────────────
          _SectionHeader(title: '外观', icon: Icons.palette_outlined),
          _ThemeTile(
            currentMode: settings.themeMode,
            onChanged: (mode) {
              ref.read(settingsProvider.notifier).setThemeMode(mode);
            },
          ),
          _LanguageTile(
            currentLanguage: settings.language,
            onChanged: (lang) {
              ref.read(settingsProvider.notifier).setLanguage(lang);
            },
          ),
          const _SectionDivider(),

          // ─── Security Section (安全) ──────────────────────────────────
          _SectionHeader(title: '安全', icon: Icons.shield_outlined),
          _CryptoModeTile(
            currentMode: settings.cryptoMode,
            isLoading: settings.isLoading,
            onChanged: (mode) {
              ref.read(settingsProvider.notifier).setCryptoMode(mode);
            },
          ),
          const _SectionDivider(),

          // ─── General Configuration Section (通用) ─────────────────────
          _SectionHeader(title: '通用', icon: Icons.tune_outlined),
          SwitchListTile(
            secondary: const Icon(Icons.power_settings_new_outlined),
            title: const Text('开机自启'),
            subtitle: const Text('设备重启后自动启动 Tiger 服务'),
            value: settings.autoStartOnBoot,
            onChanged: (enabled) {
              ref.read(settingsProvider.notifier).setAutoStartOnBoot(enabled);
            },
          ),
          SwitchListTile(
            secondary: const Icon(Icons.picture_in_picture_alt_outlined),
            title: const Text('悬浮窗'),
            subtitle: const Text('在屏幕上显示伪装位置悬浮窗'),
            value: settings.showFloatingWindow,
            onChanged: (enabled) {
              ref
                  .read(settingsProvider.notifier)
                  .setShowFloatingWindow(enabled);
            },
          ),
          SwitchListTile(
            secondary: const Icon(Icons.notifications_outlined),
            title: const Text('通知'),
            subtitle: const Text('显示当前活跃 Profile 的状态通知'),
            value: settings.notificationsEnabled,
            onChanged: (enabled) {
              ref
                  .read(settingsProvider.notifier)
                  .setNotificationsEnabled(enabled);
            },
          ),
          const _SectionDivider(),

          // ─── Cloud Sync Section (云同步) ──────────────────────────────
          _SectionHeader(title: '云同步', icon: Icons.cloud_outlined),
          ListTile(
            leading: const Icon(Icons.cloud_sync_outlined),
            title: const Text('云同步配置'),
            subtitle: const Text('端到端加密 Profile 同步'),
            trailing: const Icon(Icons.chevron_right),
            onTap: () => context.push('/cloud-sync'),
          ),
          const _SectionDivider(),

          // ─── Data Export/Import Section (数据管理) ─────────────────────
          _SectionHeader(title: '数据管理', icon: Icons.storage_outlined),
          const _DataExportImportSection(),
          const _SectionDivider(),

          // ─── Developer Options Section (开发者选项) ───────────────────
          _SectionHeader(
            title: '开发者选项',
            icon: Icons.developer_mode_outlined,
          ),
          SwitchListTile(
            secondary: const Icon(Icons.bug_report_outlined),
            title: const Text('HookTracer'),
            subtitle: const Text('实时记录所有 Xposed Hook 调用'),
            value: settings.hookTracerEnabled,
            onChanged: (enabled) {
              ref
                  .read(settingsProvider.notifier)
                  .setHookTracerEnabled(enabled);
            },
          ),
          SwitchListTile(
            secondary: const Icon(Icons.terminal_outlined),
            title: const Text('详细日志'),
            subtitle: const Text('启用调试详细日志（可能影响性能）'),
            value: settings.verboseLogging,
            onChanged: (enabled) {
              ref.read(settingsProvider.notifier).setVerboseLogging(enabled);
            },
          ),
          ListTile(
            leading: const Icon(Icons.analytics_outlined),
            title: const Text('Hook 追踪查看器'),
            subtitle: const Text('查看实时 Hook 调用追踪'),
            trailing: const Icon(Icons.chevron_right),
            onTap: () => context.push('/hook-tracer'),
          ),
          const _SectionDivider(),

          // ─── About Section (关于) ─────────────────────────────────────
          _SectionHeader(title: '关于', icon: Icons.info_outline),
          _AboutTile(settings: settings, colorScheme: colorScheme),
          ListTile(
            leading: const Icon(Icons.description_outlined),
            title: const Text('开源许可'),
            trailing: const Icon(Icons.chevron_right),
            onTap: () {
              showLicensePage(
                context: context,
                applicationName: 'Tiger',
                applicationVersion: settings.appVersion,
                applicationIcon: Padding(
                  padding: const EdgeInsets.all(8),
                  child: Icon(
                    Icons.shield,
                    size: 48,
                    color: colorScheme.primary,
                  ),
                ),
              );
            },
          ),
          const SizedBox(height: 32),
        ],
      ),
    );
  }
}


// ─────────────────────────────────────────────────────────────────────────────
// Section Header
// ─────────────────────────────────────────────────────────────────────────────

class _SectionHeader extends StatelessWidget {
  const _SectionHeader({required this.title, this.icon});

  final String title;
  final IconData? icon;

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    return Padding(
      padding: const EdgeInsets.fromLTRB(16, 12, 16, 4),
      child: Row(
        children: [
          if (icon != null) ...[
            Icon(
              icon,
              size: 18,
              color: theme.colorScheme.primary,
            ),
            const SizedBox(width: 8),
          ],
          Text(
            title,
            style: theme.textTheme.titleSmall?.copyWith(
              color: theme.colorScheme.primary,
              fontWeight: FontWeight.w600,
            ),
          ),
        ],
      ),
    );
  }
}

// ─────────────────────────────────────────────────────────────────────────────
// Section Divider
// ─────────────────────────────────────────────────────────────────────────────

class _SectionDivider extends StatelessWidget {
  const _SectionDivider();

  @override
  Widget build(BuildContext context) {
    return const Divider(height: 32, indent: 16, endIndent: 16);
  }
}

// ─────────────────────────────────────────────────────────────────────────────
// About Tile
// ─────────────────────────────────────────────────────────────────────────────

class _AboutTile extends StatelessWidget {
  const _AboutTile({
    required this.settings,
    required this.colorScheme,
  });

  final SettingsState settings;
  final ColorScheme colorScheme;

  @override
  Widget build(BuildContext context) {
    return ListTile(
      leading: Icon(Icons.shield, color: colorScheme.primary),
      title: const Text('Tiger Device Spoofer'),
      subtitle: Text(
        'v${settings.appVersion} (build ${settings.buildNumber})\n'
        'Flutter 3.22+ • Dart 3.4+ • libtiger_core.so',
      ),
      isThreeLine: true,
    );
  }
}

// ─────────────────────────────────────────────────────────────────────────────
// Theme Tile (主题切换 — light/dark/system with Material 3 dynamic color)
// ─────────────────────────────────────────────────────────────────────────────

class _ThemeTile extends StatelessWidget {
  const _ThemeTile({
    required this.currentMode,
    required this.onChanged,
  });

  final ThemeMode currentMode;
  final ValueChanged<ThemeMode> onChanged;

  @override
  Widget build(BuildContext context) {
    return ListTile(
      leading: Icon(_iconForThemeMode(currentMode)),
      title: const Text('主题'),
      subtitle: Text(_labelForThemeMode(currentMode)),
      onTap: () => _showThemeDialog(context),
    );
  }

  IconData _iconForThemeMode(ThemeMode mode) {
    switch (mode) {
      case ThemeMode.light:
        return Icons.light_mode_outlined;
      case ThemeMode.dark:
        return Icons.dark_mode_outlined;
      case ThemeMode.system:
        return Icons.brightness_auto_outlined;
    }
  }

  String _labelForThemeMode(ThemeMode mode) {
    switch (mode) {
      case ThemeMode.light:
        return '浅色';
      case ThemeMode.dark:
        return '深色';
      case ThemeMode.system:
        return '跟随系统';
    }
  }

  void _showThemeDialog(BuildContext context) {
    showDialog(
      context: context,
      builder: (ctx) => SimpleDialog(
        title: const Text('选择主题'),
        children: [
          _ThemeOption(
            icon: Icons.light_mode_outlined,
            label: '浅色',
            isSelected: currentMode == ThemeMode.light,
            onTap: () {
              onChanged(ThemeMode.light);
              Navigator.of(ctx).pop();
            },
          ),
          _ThemeOption(
            icon: Icons.dark_mode_outlined,
            label: '深色',
            isSelected: currentMode == ThemeMode.dark,
            onTap: () {
              onChanged(ThemeMode.dark);
              Navigator.of(ctx).pop();
            },
          ),
          _ThemeOption(
            icon: Icons.brightness_auto_outlined,
            label: '跟随系统',
            isSelected: currentMode == ThemeMode.system,
            onTap: () {
              onChanged(ThemeMode.system);
              Navigator.of(ctx).pop();
            },
          ),
        ],
      ),
    );
  }
}

class _ThemeOption extends StatelessWidget {
  const _ThemeOption({
    required this.icon,
    required this.label,
    required this.isSelected,
    required this.onTap,
  });

  final IconData icon;
  final String label;
  final bool isSelected;
  final VoidCallback onTap;

  @override
  Widget build(BuildContext context) {
    final colorScheme = Theme.of(context).colorScheme;

    return ListTile(
      leading: Icon(
        icon,
        color: isSelected ? colorScheme.primary : null,
      ),
      title: Text(
        label,
        style: TextStyle(
          color: isSelected ? colorScheme.primary : null,
          fontWeight: isSelected ? FontWeight.w600 : null,
        ),
      ),
      trailing:
          isSelected ? Icon(Icons.check, color: colorScheme.primary) : null,
      onTap: onTap,
    );
  }
}

// ─────────────────────────────────────────────────────────────────────────────
// Language Tile (语言选择)
// ─────────────────────────────────────────────────────────────────────────────

class _LanguageTile extends StatelessWidget {
  const _LanguageTile({
    required this.currentLanguage,
    required this.onChanged,
  });

  final AppLanguage currentLanguage;
  final ValueChanged<AppLanguage> onChanged;

  @override
  Widget build(BuildContext context) {
    return ListTile(
      leading: const Icon(Icons.language_outlined),
      title: const Text('语言'),
      subtitle: Text(currentLanguage.displayName),
      onTap: () => _showLanguageDialog(context),
    );
  }

  void _showLanguageDialog(BuildContext context) {
    showDialog(
      context: context,
      builder: (ctx) => SimpleDialog(
        title: const Text('选择语言'),
        children: AppLanguage.values.map((lang) {
          final isSelected = lang == currentLanguage;
          return ListTile(
            title: Text(
              lang.displayName,
              style: TextStyle(
                color:
                    isSelected ? Theme.of(ctx).colorScheme.primary : null,
                fontWeight: isSelected ? FontWeight.w600 : null,
              ),
            ),
            subtitle: Text(lang.code),
            trailing: isSelected
                ? Icon(Icons.check,
                    color: Theme.of(ctx).colorScheme.primary)
                : null,
            onTap: () {
              onChanged(lang);
              Navigator.of(ctx).pop();
            },
          );
        }).toList(),
      ),
    );
  }
}

// ─────────────────────────────────────────────────────────────────────────────
// Crypto Mode Tile (加密模式)
// ─────────────────────────────────────────────────────────────────────────────

class _CryptoModeTile extends StatelessWidget {
  const _CryptoModeTile({
    required this.currentMode,
    required this.isLoading,
    required this.onChanged,
  });

  final CryptoMode currentMode;
  final bool isLoading;
  final ValueChanged<CryptoMode> onChanged;

  @override
  Widget build(BuildContext context) {
    return ListTile(
      leading: const Icon(Icons.lock_outline),
      title: const Text('加密模式'),
      subtitle: Text(
        currentMode == CryptoMode.international
            ? '国际标准 (AES-256-GCM)'
            : '国密 (SM4-GCM)',
      ),
      trailing: isLoading
          ? const SizedBox(
              width: 24,
              height: 24,
              child: CircularProgressIndicator(strokeWidth: 2),
            )
          : null,
      onTap: isLoading ? null : () => _showCryptoModeDialog(context),
    );
  }

  void _showCryptoModeDialog(BuildContext context) {
    showDialog(
      context: context,
      builder: (ctx) => AlertDialog(
        icon: const Icon(Icons.security_outlined),
        title: const Text('加密模式'),
        content: Column(
          mainAxisSize: MainAxisSize.min,
          children: [
            Text(
              '切换加密模式将重新加密所有本地数据，可能需要一些时间。',
              style: Theme.of(ctx).textTheme.bodyMedium?.copyWith(
                    color: Theme.of(ctx).colorScheme.onSurfaceVariant,
                  ),
            ),
            const SizedBox(height: 16),
            _CryptoModeOption(
              title: '国际标准',
              subtitle: 'AES-256-GCM + HMAC-SHA256 + Ed25519',
              isSelected: currentMode == CryptoMode.international,
              onTap: () {
                onChanged(CryptoMode.international);
                Navigator.of(ctx).pop();
              },
            ),
            const SizedBox(height: 8),
            _CryptoModeOption(
              title: '国密 (SM)',
              subtitle: 'SM4-GCM + HMAC-SM3 + SM2',
              isSelected: currentMode == CryptoMode.chinese,
              onTap: () {
                onChanged(CryptoMode.chinese);
                Navigator.of(ctx).pop();
              },
            ),
          ],
        ),
        actions: [
          TextButton(
            onPressed: () => Navigator.of(ctx).pop(),
            child: const Text('取消'),
          ),
        ],
      ),
    );
  }
}

class _CryptoModeOption extends StatelessWidget {
  const _CryptoModeOption({
    required this.title,
    required this.subtitle,
    required this.isSelected,
    required this.onTap,
  });

  final String title;
  final String subtitle;
  final bool isSelected;
  final VoidCallback onTap;

  @override
  Widget build(BuildContext context) {
    final colorScheme = Theme.of(context).colorScheme;

    return Material(
      color: isSelected
          ? colorScheme.primaryContainer.withValues(alpha: 0.4)
          : colorScheme.surfaceContainerHighest.withValues(alpha: 0.3),
      borderRadius: BorderRadius.circular(12),
      child: InkWell(
        onTap: onTap,
        borderRadius: BorderRadius.circular(12),
        child: Padding(
          padding:
              const EdgeInsets.symmetric(horizontal: 16, vertical: 12),
          child: Row(
            children: [
              Expanded(
                child: Column(
                  crossAxisAlignment: CrossAxisAlignment.start,
                  children: [
                    Text(
                      title,
                      style:
                          Theme.of(context).textTheme.titleSmall?.copyWith(
                                fontWeight: isSelected
                                    ? FontWeight.w600
                                    : FontWeight.w500,
                                color:
                                    isSelected ? colorScheme.primary : null,
                              ),
                    ),
                    const SizedBox(height: 2),
                    Text(
                      subtitle,
                      style:
                          Theme.of(context).textTheme.bodySmall?.copyWith(
                                color: colorScheme.onSurfaceVariant,
                              ),
                    ),
                  ],
                ),
              ),
              if (isSelected)
                Icon(Icons.check_circle,
                    color: colorScheme.primary, size: 20),
            ],
          ),
        ),
      ),
    );
  }
}


// ─────────────────────────────────────────────────────────────────────────────
// Data Export/Import Section (数据导出/导入)
// ─────────────────────────────────────────────────────────────────────────────

class _DataExportImportSection extends ConsumerStatefulWidget {
  const _DataExportImportSection();

  @override
  ConsumerState<_DataExportImportSection> createState() =>
      _DataExportImportSectionState();
}

class _DataExportImportSectionState
    extends ConsumerState<_DataExportImportSection> {
  bool _isExporting = false;
  bool _isImporting = false;

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    final colorScheme = theme.colorScheme;

    return Column(
      children: [
        // Export all data
        ListTile(
          leading: Icon(
            Icons.upload_outlined,
            color: colorScheme.primary,
          ),
          title: const Text('导出全部数据'),
          subtitle: const Text('将所有 Profile 和配置导出为加密备份文件'),
          trailing: _isExporting
              ? const SizedBox(
                  width: 24,
                  height: 24,
                  child: CircularProgressIndicator(strokeWidth: 2),
                )
              : const Icon(Icons.chevron_right),
          onTap: _isExporting ? null : () => _handleExportAll(context),
        ),
        // Import data
        ListTile(
          leading: Icon(
            Icons.download_outlined,
            color: colorScheme.secondary,
          ),
          title: const Text('导入数据'),
          subtitle: const Text('从备份文件恢复 Profile 和配置'),
          trailing: _isImporting
              ? const SizedBox(
                  width: 24,
                  height: 24,
                  child: CircularProgressIndicator(strokeWidth: 2),
                )
              : const Icon(Icons.chevron_right),
          onTap: _isImporting ? null : () => _handleImport(context),
        ),
        // Export single profile
        ListTile(
          leading: Icon(
            Icons.person_outline,
            color: colorScheme.tertiary,
          ),
          title: const Text('导出当前 Profile'),
          subtitle: const Text('仅导出当前活跃的 Profile 配置'),
          trailing: const Icon(Icons.chevron_right),
          onTap: () => _handleExportCurrentProfile(context),
        ),
        // Reset all settings
        ListTile(
          leading: Icon(
            Icons.restore_outlined,
            color: colorScheme.error,
          ),
          title: Text(
            '重置所有设置',
            style: TextStyle(color: colorScheme.error),
          ),
          subtitle: const Text('恢复所有设置为默认值（不影响 Profile 数据）'),
          onTap: () => _handleResetSettings(context),
        ),
      ],
    );
  }

  Future<void> _handleExportAll(BuildContext context) async {
    final colorScheme = Theme.of(context).colorScheme;

    setState(() => _isExporting = true);
    try {
      final outputPath = await TigerPlatformBridge.exportAllData();
      if (!mounted) return;
      ScaffoldMessenger.of(context).showSnackBar(
        SnackBar(
          content: Text('数据已导出至: $outputPath'),
          behavior: SnackBarBehavior.floating,
          action: SnackBarAction(
            label: '分享',
            onPressed: () => TigerPlatformBridge.shareFile(outputPath),
          ),
        ),
      );
    } catch (e) {
      if (!mounted) return;
      ScaffoldMessenger.of(context).showSnackBar(
        SnackBar(
          content: Text('导出失败: $e'),
          backgroundColor: colorScheme.error,
          behavior: SnackBarBehavior.floating,
        ),
      );
    } finally {
      if (mounted) setState(() => _isExporting = false);
    }
  }

  Future<void> _handleImport(BuildContext context) async {
    final colorScheme = Theme.of(context).colorScheme;

    // Show confirmation dialog before import
    final confirmed = await showDialog<bool>(
      context: context,
      builder: (ctx) => AlertDialog(
        icon: Icon(Icons.warning_amber_outlined, color: colorScheme.error),
        title: const Text('导入数据'),
        content: const Text(
          '导入将覆盖现有配置。建议先导出当前数据作为备份。\n\n确定要继续吗？',
        ),
        actions: [
          TextButton(
            onPressed: () => Navigator.of(ctx).pop(false),
            child: const Text('取消'),
          ),
          FilledButton(
            onPressed: () => Navigator.of(ctx).pop(true),
            child: const Text('继续导入'),
          ),
        ],
      ),
    );

    if (confirmed != true || !mounted) return;

    setState(() => _isImporting = true);
    try {
      final result = await TigerPlatformBridge.importAllData();
      if (!mounted) return;
      if (result) {
        ScaffoldMessenger.of(context).showSnackBar(
          const SnackBar(
            content: Text('数据导入成功'),
            behavior: SnackBarBehavior.floating,
          ),
        );
      } else {
        ScaffoldMessenger.of(context).showSnackBar(
          SnackBar(
            content: const Text('导入已取消或文件无效'),
            backgroundColor: colorScheme.error,
            behavior: SnackBarBehavior.floating,
          ),
        );
      }
    } catch (e) {
      if (!mounted) return;
      ScaffoldMessenger.of(context).showSnackBar(
        SnackBar(
          content: Text('导入失败: $e'),
          backgroundColor: colorScheme.error,
          behavior: SnackBarBehavior.floating,
        ),
      );
    } finally {
      if (mounted) setState(() => _isImporting = false);
    }
  }

  Future<void> _handleExportCurrentProfile(BuildContext context) async {
    final colorScheme = Theme.of(context).colorScheme;

    try {
      final activeProfileId = await TigerPlatformBridge.getActiveProfileId();
      if (activeProfileId == null) {
        if (!mounted) return;
        ScaffoldMessenger.of(context).showSnackBar(
          SnackBar(
            content: const Text('当前没有活跃的 Profile'),
            backgroundColor: colorScheme.error,
            behavior: SnackBarBehavior.floating,
          ),
        );
        return;
      }

      final outputPath = await TigerPlatformBridge.exportProfile(
        activeProfileId,
        '', // Let platform choose default path
      );
      if (!mounted) return;
      ScaffoldMessenger.of(context).showSnackBar(
        SnackBar(
          content: Text('Profile 已导出至: $outputPath'),
          behavior: SnackBarBehavior.floating,
          action: SnackBarAction(
            label: '分享',
            onPressed: () => TigerPlatformBridge.shareFile(outputPath),
          ),
        ),
      );
    } catch (e) {
      if (!mounted) return;
      ScaffoldMessenger.of(context).showSnackBar(
        SnackBar(
          content: Text('导出失败: $e'),
          backgroundColor: colorScheme.error,
          behavior: SnackBarBehavior.floating,
        ),
      );
    }
  }

  Future<void> _handleResetSettings(BuildContext context) async {
    final colorScheme = Theme.of(context).colorScheme;

    final confirmed = await showDialog<bool>(
      context: context,
      builder: (ctx) => AlertDialog(
        icon: Icon(Icons.warning_amber_outlined, color: colorScheme.error),
        title: const Text('重置所有设置'),
        content: const Text(
          '此操作将恢复所有设置为默认值，包括主题、语言、通知偏好等。\n\n'
          'Profile 数据不会受到影响。\n\n'
          '确定要继续吗？',
        ),
        actions: [
          TextButton(
            onPressed: () => Navigator.of(ctx).pop(false),
            child: const Text('取消'),
          ),
          FilledButton(
            style: FilledButton.styleFrom(
              backgroundColor: colorScheme.error,
            ),
            onPressed: () => Navigator.of(ctx).pop(true),
            child: const Text('重置'),
          ),
        ],
      ),
    );

    if (confirmed != true || !mounted) return;

    ref.read(settingsProvider.notifier).resetToDefaults();
    if (!mounted) return;
    ScaffoldMessenger.of(context).showSnackBar(
      const SnackBar(
        content: Text('设置已重置为默认值'),
        behavior: SnackBarBehavior.floating,
      ),
    );
  }
}
