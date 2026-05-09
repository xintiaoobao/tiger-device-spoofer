import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';

import '../../../core/platform/method_channel.dart';

// ─────────────────────────────────────────────────────────────────────────────
// Models
// ─────────────────────────────────────────────────────────────────────────────

/// Hook status for a target app.
enum HookStatus { active, inactive, error }

/// Daemon running state.
enum DaemonStatus { running, stopped, restarting, unknown }

/// Root framework type detected on device.
enum RootFrameworkType { none, magisk, kernelSu, kernelPatch, aPatch }

/// Spoofing level recommendation based on risk score.
enum SpoofingLevel { minimal, moderate, aggressive, maximum }

/// Represents hook status for a single target app.
class AppHookStatus {
  const AppHookStatus({
    required this.packageName,
    required this.appName,
    required this.status,
    this.hookCount = 0,
    this.lastError,
    this.lastActiveTime,
  });

  final String packageName;
  final String appName;
  final HookStatus status;
  final int hookCount;
  final String? lastError;
  final DateTime? lastActiveTime;
}

/// Active profile summary information.
class ProfileSummary {
  const ProfileSummary({
    this.profileId,
    this.profileName,
    this.deviceModel,
    this.brand,
    this.androidVersion,
    this.imei,
    this.macAddress,
    this.lastApplied,
  });

  final String? profileId;
  final String? profileName;
  final String? deviceModel;
  final String? brand;
  final String? androidVersion;
  final String? imei;
  final String? macAddress;
  final DateTime? lastApplied;

  bool get isEmpty => profileId == null || profileName == null;
}

/// Root framework information with capabilities.
class RootFrameworkInfo {
  const RootFrameworkInfo({
    this.framework = RootFrameworkType.none,
    this.version,
    this.capabilities = const [],
    this.zygiskEnabled = false,
    this.shamikoInstalled = false,
    this.lsposedInstalled = false,
    this.lsposedVersion,
  });

  final RootFrameworkType framework;
  final String? version;
  final List<String> capabilities;
  final bool zygiskEnabled;
  final bool shamikoInstalled;
  final bool lsposedInstalled;
  final String? lsposedVersion;

  String get frameworkName {
    switch (framework) {
      case RootFrameworkType.none:
        return '未检测到';
      case RootFrameworkType.magisk:
        return 'Magisk';
      case RootFrameworkType.kernelSu:
        return 'KernelSU';
      case RootFrameworkType.kernelPatch:
        return 'KernelPatch';
      case RootFrameworkType.aPatch:
        return 'APatch';
    }
  }
}

/// Risk score for a target app.
class AppRiskScore {
  const AppRiskScore({
    required this.packageName,
    required this.appName,
    required this.score,
    required this.level,
    this.lastScanned,
  });

  final String packageName;
  final String appName;
  final int score;
  final SpoofingLevel level;
  final DateTime? lastScanned;

  /// Map score to color for visual indicator.
  Color get levelColor {
    switch (level) {
      case SpoofingLevel.minimal:
        return Colors.green;
      case SpoofingLevel.moderate:
        return Colors.orange;
      case SpoofingLevel.aggressive:
        return Colors.deepOrange;
      case SpoofingLevel.maximum:
        return Colors.red;
    }
  }

  String get levelLabel {
    switch (level) {
      case SpoofingLevel.minimal:
        return '最低';
      case SpoofingLevel.moderate:
        return '中等';
      case SpoofingLevel.aggressive:
        return '激进';
      case SpoofingLevel.maximum:
        return '最高';
    }
  }
}

/// A single crash report entry.
class CrashReportEntry {
  const CrashReportEntry({
    required this.id,
    required this.timestamp,
    required this.type,
    required this.summary,
    this.stackTrace,
    this.targetApp,
    this.hookClass,
    this.uploaded = false,
  });

  final String id;
  final DateTime timestamp;
  final String type; // 'flutter', 'native', 'xposed'
  final String summary;
  final String? stackTrace;
  final String? targetApp;
  final String? hookClass;
  final bool uploaded;
}


/// Full diagnostics state combining all sections.
class DiagnosticsState {
  const DiagnosticsState({
    this.hookStatuses = const [],
    this.profileSummary = const ProfileSummary(),
    this.daemonStatus = DaemonStatus.unknown,
    this.rootInfo = const RootFrameworkInfo(),
    this.riskScores = const [],
    this.crashReports = const [],
    this.isLoading = true,
    this.isRefreshing = false,
    this.error,
  });

  final List<AppHookStatus> hookStatuses;
  final ProfileSummary profileSummary;
  final DaemonStatus daemonStatus;
  final RootFrameworkInfo rootInfo;
  final List<AppRiskScore> riskScores;
  final List<CrashReportEntry> crashReports;
  final bool isLoading;
  final bool isRefreshing;
  final String? error;

  DiagnosticsState copyWith({
    List<AppHookStatus>? hookStatuses,
    ProfileSummary? profileSummary,
    DaemonStatus? daemonStatus,
    RootFrameworkInfo? rootInfo,
    List<AppRiskScore>? riskScores,
    List<CrashReportEntry>? crashReports,
    bool? isLoading,
    bool? isRefreshing,
    String? error,
  }) {
    return DiagnosticsState(
      hookStatuses: hookStatuses ?? this.hookStatuses,
      profileSummary: profileSummary ?? this.profileSummary,
      daemonStatus: daemonStatus ?? this.daemonStatus,
      rootInfo: rootInfo ?? this.rootInfo,
      riskScores: riskScores ?? this.riskScores,
      crashReports: crashReports ?? this.crashReports,
      isLoading: isLoading ?? this.isLoading,
      isRefreshing: isRefreshing ?? this.isRefreshing,
      error: error,
    );
  }
}

// ─────────────────────────────────────────────────────────────────────────────
// Provider / Notifier
// ─────────────────────────────────────────────────────────────────────────────

/// Notifier managing diagnostics state and platform interactions.
class DiagnosticsNotifier extends StateNotifier<DiagnosticsState> {
  DiagnosticsNotifier() : super(const DiagnosticsState()) {
    _loadAll();
  }

  static const _channel = MethodChannel('com.tiger.mask/platform');

  Future<void> _loadAll() async {
    state = state.copyWith(isLoading: true);
    await Future.wait([
      _loadHookStatuses(),
      _loadProfileSummary(),
      _loadDaemonStatus(),
      _loadRootFramework(),
      _loadRiskScores(),
      _loadCrashReports(),
    ]);
    state = state.copyWith(isLoading: false);
  }

  /// Refresh all diagnostics data.
  Future<void> refresh() async {
    state = state.copyWith(isRefreshing: true, error: null);
    await _loadAll();
    state = state.copyWith(isRefreshing: false, isLoading: false);
  }

  /// Load hook status for all target apps.
  Future<void> _loadHookStatuses() async {
    try {
      final result = await _channel.invokeMethod<List>('getHookStatuses');
      final statuses = (result ?? []).map((item) {
        final map = Map<String, dynamic>.from(item as Map);
        return AppHookStatus(
          packageName: map['packageName'] as String? ?? '',
          appName: map['appName'] as String? ?? map['packageName'] as String? ?? '',
          status: _parseHookStatus(map['status'] as String?),
          hookCount: map['hookCount'] as int? ?? 0,
          lastError: map['lastError'] as String?,
          lastActiveTime: map['lastActiveTime'] != null
              ? DateTime.tryParse(map['lastActiveTime'] as String)
              : null,
        );
      }).toList();
      state = state.copyWith(hookStatuses: statuses);
    } on PlatformException catch (e) {
      state = state.copyWith(
        error: '获取 Hook 状态失败: ${e.message}',
      );
    } catch (_) {
      // Silently handle — leave empty list
    }
  }

  /// Load active profile summary.
  Future<void> _loadProfileSummary() async {
    try {
      final result = await _channel.invokeMethod<Map>('getActiveProfileSummary');
      if (result != null) {
        final map = Map<String, dynamic>.from(result);
        state = state.copyWith(
          profileSummary: ProfileSummary(
            profileId: map['profileId'] as String?,
            profileName: map['profileName'] as String?,
            deviceModel: map['deviceModel'] as String?,
            brand: map['brand'] as String?,
            androidVersion: map['androidVersion'] as String?,
            imei: map['imei'] as String?,
            macAddress: map['macAddress'] as String?,
            lastApplied: map['lastApplied'] != null
                ? DateTime.tryParse(map['lastApplied'] as String)
                : null,
          ),
        );
      }
    } catch (_) {
      // Leave default empty profile summary
    }
  }

  /// Load daemon (tigerd) status.
  Future<void> _loadDaemonStatus() async {
    try {
      final alive = await TigerPlatformBridge.isTigerdAlive();
      state = state.copyWith(
        daemonStatus: alive ? DaemonStatus.running : DaemonStatus.stopped,
      );
    } catch (_) {
      state = state.copyWith(daemonStatus: DaemonStatus.unknown);
    }
  }

  /// Detect root framework info.
  Future<void> _loadRootFramework() async {
    try {
      final result = await TigerPlatformBridge.detectRootFramework();
      final frameworkStr = result['framework'] as String? ?? 'none';
      final RootFrameworkType framework;
      switch (frameworkStr.toLowerCase()) {
        case 'magisk':
          framework = RootFrameworkType.magisk;
        case 'kernelsu':
        case 'kernel_su':
          framework = RootFrameworkType.kernelSu;
        case 'kernelpatch':
        case 'kernel_patch':
        case 'kpatch':
          framework = RootFrameworkType.kernelPatch;
        case 'apatch':
        case 'a_patch':
          framework = RootFrameworkType.aPatch;
        default:
          framework = RootFrameworkType.none;
      }

      final capabilities = (result['capabilities'] as List?)
              ?.map((e) => e.toString())
              .toList() ??
          [];

      state = state.copyWith(
        rootInfo: RootFrameworkInfo(
          framework: framework,
          version: result['version'] as String?,
          capabilities: capabilities,
          zygiskEnabled: result['zygiskEnabled'] as bool? ?? false,
          shamikoInstalled: result['shamikoInstalled'] as bool? ?? false,
          lsposedInstalled: result['lsposedInstalled'] as bool? ?? false,
          lsposedVersion: result['lsposedVersion'] as String?,
        ),
      );
    } catch (_) {
      // Leave default
    }
  }

  /// Load risk scores for all scoped apps.
  Future<void> _loadRiskScores() async {
    try {
      final result = await _channel.invokeMethod<List>('getRiskScores');
      final scores = (result ?? []).map((item) {
        final map = Map<String, dynamic>.from(item as Map);
        final score = map['score'] as int? ?? 0;
        return AppRiskScore(
          packageName: map['packageName'] as String? ?? '',
          appName: map['appName'] as String? ?? map['packageName'] as String? ?? '',
          score: score,
          level: _scoreToLevel(score),
          lastScanned: map['lastScanned'] != null
              ? DateTime.tryParse(map['lastScanned'] as String)
              : null,
        );
      }).toList();
      state = state.copyWith(riskScores: scores);
    } catch (_) {
      // Leave empty
    }
  }

  /// Load crash report history.
  Future<void> _loadCrashReports() async {
    try {
      final result = await _channel.invokeMethod<List>('getCrashReports');
      final reports = (result ?? []).map((item) {
        final map = Map<String, dynamic>.from(item as Map);
        return CrashReportEntry(
          id: map['id'] as String? ?? '',
          timestamp: DateTime.tryParse(map['timestamp'] as String? ?? '') ??
              DateTime.now(),
          type: map['type'] as String? ?? 'unknown',
          summary: map['summary'] as String? ?? '',
          stackTrace: map['stackTrace'] as String?,
          targetApp: map['targetApp'] as String?,
          hookClass: map['hookClass'] as String?,
          uploaded: map['uploaded'] as bool? ?? false,
        );
      }).toList();
      state = state.copyWith(crashReports: reports);
    } catch (_) {
      // Leave empty
    }
  }

  /// Clear error message.
  void clearError() {
    state = state.copyWith(error: null);
  }

  HookStatus _parseHookStatus(String? value) {
    switch (value?.toLowerCase()) {
      case 'active':
        return HookStatus.active;
      case 'error':
        return HookStatus.error;
      default:
        return HookStatus.inactive;
    }
  }

  static SpoofingLevel _scoreToLevel(int score) {
    if (score <= 25) return SpoofingLevel.minimal;
    if (score <= 50) return SpoofingLevel.moderate;
    if (score <= 75) return SpoofingLevel.aggressive;
    return SpoofingLevel.maximum;
  }
}

/// Provider for the diagnostics state notifier.
final diagnosticsProvider =
    StateNotifierProvider<DiagnosticsNotifier, DiagnosticsState>((ref) {
  return DiagnosticsNotifier();
});


// ─────────────────────────────────────────────────────────────────────────────
// Page Widget
// ─────────────────────────────────────────────────────────────────────────────

/// Diagnostics page — comprehensive system diagnostics including hook status,
/// active profile, daemon status, root framework, risk scores, and crash history.
///
/// Requirements: 14.7, 14.9, 14.10
class DiagnosticsPage extends ConsumerWidget {
  const DiagnosticsPage({super.key});

  @override
  Widget build(BuildContext context, WidgetRef ref) {
    final theme = Theme.of(context);
    final colorScheme = theme.colorScheme;
    final state = ref.watch(diagnosticsProvider);
    final notifier = ref.read(diagnosticsProvider.notifier);

    // Listen for errors
    ref.listen<DiagnosticsState>(diagnosticsProvider, (prev, next) {
      if (next.error != null && prev?.error != next.error) {
        ScaffoldMessenger.of(context).showSnackBar(
          SnackBar(
            content: Text(next.error!),
            backgroundColor: colorScheme.error,
            action: SnackBarAction(
              label: '关闭',
              textColor: colorScheme.onError,
              onPressed: notifier.clearError,
            ),
          ),
        );
        notifier.clearError();
      }
    });

    return Scaffold(
      appBar: AppBar(
        title: const Text('系统诊断'),
        actions: [
          IconButton(
            icon: state.isRefreshing
                ? SizedBox(
                    width: 20,
                    height: 20,
                    child: CircularProgressIndicator(
                      strokeWidth: 2,
                      color: colorScheme.onSurface,
                    ),
                  )
                : const Icon(Icons.refresh),
            tooltip: '刷新全部',
            onPressed: state.isRefreshing ? null : notifier.refresh,
          ),
        ],
      ),
      body: SafeArea(
        child: state.isLoading
            ? const Center(child: CircularProgressIndicator())
            : RefreshIndicator(
                onRefresh: notifier.refresh,
                child: SingleChildScrollView(
                  physics: const AlwaysScrollableScrollPhysics(),
                  padding: const EdgeInsets.all(16),
                  child: Column(
                    crossAxisAlignment: CrossAxisAlignment.start,
                    children: [
                      // 1. Daemon Status Indicator
                      _DaemonStatusCard(status: state.daemonStatus),
                      const SizedBox(height: 16),

                      // 2. Active Profile Summary
                      _ProfileSummaryCard(profile: state.profileSummary),
                      const SizedBox(height: 16),

                      // 3. Root Framework Info
                      _RootFrameworkCard(rootInfo: state.rootInfo),
                      const SizedBox(height: 16),

                      // 4. Hook Status per Target App
                      _HookStatusSection(hookStatuses: state.hookStatuses),
                      const SizedBox(height: 16),

                      // 5. Risk Scores per App
                      _RiskScoresSection(riskScores: state.riskScores),
                      const SizedBox(height: 16),

                      // 6. Crash Report History
                      _CrashReportSection(crashReports: state.crashReports),
                      const SizedBox(height: 32),
                    ],
                  ),
                ),
              ),
      ),
    );
  }
}


// ─────────────────────────────────────────────────────────────────────────────
// Section 1: Daemon Status Card
// ─────────────────────────────────────────────────────────────────────────────

class _DaemonStatusCard extends StatelessWidget {
  const _DaemonStatusCard({required this.status});

  final DaemonStatus status;

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    final colorScheme = theme.colorScheme;

    final Color statusColor;
    final IconData statusIcon;
    final String statusText;
    final String statusDescription;

    switch (status) {
      case DaemonStatus.running:
        statusColor = Colors.green;
        statusIcon = Icons.check_circle;
        statusText = '运行中';
        statusDescription = 'tigerd 守护进程正常运行';
      case DaemonStatus.stopped:
        statusColor = colorScheme.error;
        statusIcon = Icons.cancel;
        statusText = '已停止';
        statusDescription = 'tigerd 守护进程未运行';
      case DaemonStatus.restarting:
        statusColor = Colors.orange;
        statusIcon = Icons.sync;
        statusText = '重启中';
        statusDescription = 'tigerd 守护进程正在重启...';
      case DaemonStatus.unknown:
        statusColor = colorScheme.onSurfaceVariant;
        statusIcon = Icons.help_outline;
        statusText = '未知';
        statusDescription = '无法获取守护进程状态';
    }

    return Card(
      color: statusColor.withOpacity(0.08),
      child: Padding(
        padding: const EdgeInsets.all(16),
        child: Row(
          children: [
            Container(
              padding: const EdgeInsets.all(10),
              decoration: BoxDecoration(
                color: statusColor.withOpacity(0.15),
                shape: BoxShape.circle,
              ),
              child: Icon(statusIcon, color: statusColor, size: 28),
            ),
            const SizedBox(width: 16),
            Expanded(
              child: Column(
                crossAxisAlignment: CrossAxisAlignment.start,
                children: [
                  Text(
                    '守护进程状态',
                    style: theme.textTheme.titleMedium?.copyWith(
                      fontWeight: FontWeight.w600,
                    ),
                  ),
                  const SizedBox(height: 4),
                  Text(
                    statusDescription,
                    style: theme.textTheme.bodySmall?.copyWith(
                      color: colorScheme.onSurfaceVariant,
                    ),
                  ),
                ],
              ),
            ),
            Container(
              padding: const EdgeInsets.symmetric(horizontal: 12, vertical: 6),
              decoration: BoxDecoration(
                color: statusColor.withOpacity(0.15),
                borderRadius: BorderRadius.circular(16),
                border: Border.all(color: statusColor.withOpacity(0.4)),
              ),
              child: Text(
                statusText,
                style: theme.textTheme.labelMedium?.copyWith(
                  color: statusColor,
                  fontWeight: FontWeight.bold,
                ),
              ),
            ),
          ],
        ),
      ),
    );
  }
}

// ─────────────────────────────────────────────────────────────────────────────
// Section 2: Active Profile Summary Card
// ─────────────────────────────────────────────────────────────────────────────

class _ProfileSummaryCard extends StatelessWidget {
  const _ProfileSummaryCard({required this.profile});

  final ProfileSummary profile;

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    final colorScheme = theme.colorScheme;

    return Card(
      child: Padding(
        padding: const EdgeInsets.all(16),
        child: Column(
          crossAxisAlignment: CrossAxisAlignment.start,
          children: [
            Row(
              children: [
                Icon(Icons.person_outline, color: colorScheme.primary),
                const SizedBox(width: 8),
                Text(
                  '当前 Profile',
                  style: theme.textTheme.titleMedium?.copyWith(
                    fontWeight: FontWeight.w600,
                  ),
                ),
                const Spacer(),
                if (!profile.isEmpty)
                  _StatusBadge(label: '已激活', isPositive: true),
              ],
            ),
            const SizedBox(height: 16),
            if (profile.isEmpty)
              Center(
                child: Padding(
                  padding: const EdgeInsets.symmetric(vertical: 12),
                  child: Text(
                    '暂无激活的 Profile',
                    style: theme.textTheme.bodyMedium?.copyWith(
                      color: colorScheme.onSurfaceVariant,
                    ),
                  ),
                ),
              )
            else ...[
              _InfoRow(
                label: '名称',
                value: profile.profileName ?? '-',
                icon: Icons.label_outline,
              ),
              const SizedBox(height: 8),
              _InfoRow(
                label: '设备',
                value: '${profile.brand ?? ''} ${profile.deviceModel ?? ''}'.trim(),
                icon: Icons.phone_android,
              ),
              if (profile.androidVersion != null) ...[
                const SizedBox(height: 8),
                _InfoRow(
                  label: 'Android',
                  value: profile.androidVersion!,
                  icon: Icons.android,
                ),
              ],
              if (profile.imei != null) ...[
                const SizedBox(height: 8),
                _InfoRow(
                  label: 'IMEI',
                  value: _maskString(profile.imei!),
                  icon: Icons.sim_card_outlined,
                ),
              ],
              if (profile.macAddress != null) ...[
                const SizedBox(height: 8),
                _InfoRow(
                  label: 'MAC',
                  value: profile.macAddress!,
                  icon: Icons.wifi,
                ),
              ],
              if (profile.lastApplied != null) ...[
                const SizedBox(height: 8),
                _InfoRow(
                  label: '应用时间',
                  value: _formatDateTime(profile.lastApplied!),
                  icon: Icons.schedule,
                ),
              ],
            ],
          ],
        ),
      ),
    );
  }

  String _maskString(String value) {
    if (value.length <= 6) return value;
    return '${value.substring(0, 4)}****${value.substring(value.length - 4)}';
  }

  String _formatDateTime(DateTime dt) {
    return '${dt.year}-${dt.month.toString().padLeft(2, '0')}-'
        '${dt.day.toString().padLeft(2, '0')} '
        '${dt.hour.toString().padLeft(2, '0')}:'
        '${dt.minute.toString().padLeft(2, '0')}';
  }
}


// ─────────────────────────────────────────────────────────────────────────────
// Section 3: Root Framework Info Card
// ─────────────────────────────────────────────────────────────────────────────

class _RootFrameworkCard extends StatelessWidget {
  const _RootFrameworkCard({required this.rootInfo});

  final RootFrameworkInfo rootInfo;

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    final colorScheme = theme.colorScheme;

    return Card(
      child: Padding(
        padding: const EdgeInsets.all(16),
        child: Column(
          crossAxisAlignment: CrossAxisAlignment.start,
          children: [
            Row(
              children: [
                Icon(
                  Icons.admin_panel_settings_outlined,
                  color: colorScheme.primary,
                ),
                const SizedBox(width: 8),
                Text(
                  'Root 框架',
                  style: theme.textTheme.titleMedium?.copyWith(
                    fontWeight: FontWeight.w600,
                  ),
                ),
                const Spacer(),
                _StatusBadge(
                  label: rootInfo.framework == RootFrameworkType.none
                      ? '未检测到'
                      : '已检测',
                  isPositive: rootInfo.framework != RootFrameworkType.none,
                ),
              ],
            ),
            const SizedBox(height: 16),
            _InfoRow(
              label: '框架类型',
              value: rootInfo.frameworkName,
              icon: Icons.build_outlined,
            ),
            if (rootInfo.version != null) ...[
              const SizedBox(height: 8),
              _InfoRow(
                label: '版本',
                value: rootInfo.version!,
                icon: Icons.tag,
              ),
            ],
            const SizedBox(height: 8),
            _InfoRow(
              label: 'Zygisk',
              value: rootInfo.zygiskEnabled ? '已启用' : '未启用',
              icon: Icons.memory_outlined,
              valueColor: rootInfo.zygiskEnabled ? Colors.green : null,
            ),
            const SizedBox(height: 8),
            _InfoRow(
              label: 'Shamiko',
              value: rootInfo.shamikoInstalled ? '已安装' : '未安装',
              icon: Icons.visibility_off_outlined,
              valueColor: rootInfo.shamikoInstalled ? Colors.green : null,
            ),
            const SizedBox(height: 8),
            _InfoRow(
              label: 'LSPosed',
              value: rootInfo.lsposedInstalled
                  ? '已安装${rootInfo.lsposedVersion != null ? ' (${rootInfo.lsposedVersion})' : ''}'
                  : '未安装',
              icon: Icons.extension_outlined,
              valueColor: rootInfo.lsposedInstalled ? Colors.green : null,
            ),
            if (rootInfo.capabilities.isNotEmpty) ...[
              const Divider(height: 24),
              Text(
                '能力',
                style: theme.textTheme.labelMedium?.copyWith(
                  color: colorScheme.onSurfaceVariant,
                ),
              ),
              const SizedBox(height: 8),
              Wrap(
                spacing: 6,
                runSpacing: 6,
                children: rootInfo.capabilities.map((cap) {
                  return Chip(
                    label: Text(
                      cap,
                      style: theme.textTheme.labelSmall,
                    ),
                    visualDensity: VisualDensity.compact,
                    materialTapTargetSize: MaterialTapTargetSize.shrinkWrap,
                    padding: EdgeInsets.zero,
                  );
                }).toList(),
              ),
            ],
          ],
        ),
      ),
    );
  }
}

// ─────────────────────────────────────────────────────────────────────────────
// Section 4: Hook Status per Target App
// ─────────────────────────────────────────────────────────────────────────────

class _HookStatusSection extends StatelessWidget {
  const _HookStatusSection({required this.hookStatuses});

  final List<AppHookStatus> hookStatuses;

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    final colorScheme = theme.colorScheme;

    return Card(
      child: Padding(
        padding: const EdgeInsets.all(16),
        child: Column(
          crossAxisAlignment: CrossAxisAlignment.start,
          children: [
            Row(
              children: [
                Icon(Icons.link, color: colorScheme.primary),
                const SizedBox(width: 8),
                Text(
                  'Hook 状态',
                  style: theme.textTheme.titleMedium?.copyWith(
                    fontWeight: FontWeight.w600,
                  ),
                ),
                const Spacer(),
                Text(
                  '${hookStatuses.where((h) => h.status == HookStatus.active).length}/${hookStatuses.length} 活跃',
                  style: theme.textTheme.labelMedium?.copyWith(
                    color: colorScheme.onSurfaceVariant,
                  ),
                ),
              ],
            ),
            const SizedBox(height: 12),
            if (hookStatuses.isEmpty)
              Center(
                child: Padding(
                  padding: const EdgeInsets.symmetric(vertical: 16),
                  child: Column(
                    children: [
                      Icon(
                        Icons.apps_outlined,
                        size: 40,
                        color: colorScheme.onSurfaceVariant.withOpacity(0.5),
                      ),
                      const SizedBox(height: 8),
                      Text(
                        '暂无目标应用',
                        style: theme.textTheme.bodyMedium?.copyWith(
                          color: colorScheme.onSurfaceVariant,
                        ),
                      ),
                    ],
                  ),
                ),
              )
            else
              ...hookStatuses.map((app) => _HookStatusTile(app: app)),
          ],
        ),
      ),
    );
  }
}

class _HookStatusTile extends StatelessWidget {
  const _HookStatusTile({required this.app});

  final AppHookStatus app;

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    final colorScheme = theme.colorScheme;

    final Color statusColor;
    final IconData statusIcon;
    final String statusLabel;

    switch (app.status) {
      case HookStatus.active:
        statusColor = Colors.green;
        statusIcon = Icons.check_circle;
        statusLabel = '活跃';
      case HookStatus.inactive:
        statusColor = colorScheme.onSurfaceVariant;
        statusIcon = Icons.radio_button_unchecked;
        statusLabel = '未激活';
      case HookStatus.error:
        statusColor = colorScheme.error;
        statusIcon = Icons.error_outline;
        statusLabel = '错误';
    }

    return Padding(
      padding: const EdgeInsets.symmetric(vertical: 6),
      child: Row(
        children: [
          Icon(statusIcon, size: 18, color: statusColor),
          const SizedBox(width: 10),
          Expanded(
            child: Column(
              crossAxisAlignment: CrossAxisAlignment.start,
              children: [
                Text(
                  app.appName,
                  style: theme.textTheme.bodyMedium?.copyWith(
                    fontWeight: FontWeight.w500,
                  ),
                  maxLines: 1,
                  overflow: TextOverflow.ellipsis,
                ),
                Text(
                  app.packageName,
                  style: theme.textTheme.bodySmall?.copyWith(
                    color: colorScheme.onSurfaceVariant,
                    fontFamily: 'monospace',
                    fontSize: 11,
                  ),
                  maxLines: 1,
                  overflow: TextOverflow.ellipsis,
                ),
                if (app.status == HookStatus.error && app.lastError != null)
                  Text(
                    app.lastError!,
                    style: theme.textTheme.bodySmall?.copyWith(
                      color: colorScheme.error,
                      fontSize: 11,
                    ),
                    maxLines: 1,
                    overflow: TextOverflow.ellipsis,
                  ),
              ],
            ),
          ),
          const SizedBox(width: 8),
          if (app.hookCount > 0)
            Container(
              padding: const EdgeInsets.symmetric(horizontal: 6, vertical: 2),
              decoration: BoxDecoration(
                color: colorScheme.surfaceContainerHighest,
                borderRadius: BorderRadius.circular(8),
              ),
              child: Text(
                '${app.hookCount} hooks',
                style: theme.textTheme.labelSmall?.copyWith(
                  color: colorScheme.onSurfaceVariant,
                ),
              ),
            ),
          const SizedBox(width: 8),
          Container(
            padding: const EdgeInsets.symmetric(horizontal: 8, vertical: 3),
            decoration: BoxDecoration(
              color: statusColor.withOpacity(0.12),
              borderRadius: BorderRadius.circular(10),
            ),
            child: Text(
              statusLabel,
              style: theme.textTheme.labelSmall?.copyWith(
                color: statusColor,
                fontWeight: FontWeight.w600,
              ),
            ),
          ),
        ],
      ),
    );
  }
}


// ─────────────────────────────────────────────────────────────────────────────
// Section 5: Risk Scores per App
// ─────────────────────────────────────────────────────────────────────────────

class _RiskScoresSection extends StatelessWidget {
  const _RiskScoresSection({required this.riskScores});

  final List<AppRiskScore> riskScores;

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    final colorScheme = theme.colorScheme;

    return Card(
      child: Padding(
        padding: const EdgeInsets.all(16),
        child: Column(
          crossAxisAlignment: CrossAxisAlignment.start,
          children: [
            Row(
              children: [
                Icon(Icons.security_outlined, color: colorScheme.primary),
                const SizedBox(width: 8),
                Text(
                  '风险评分',
                  style: theme.textTheme.titleMedium?.copyWith(
                    fontWeight: FontWeight.w600,
                  ),
                ),
                const Spacer(),
                Text(
                  '${riskScores.length} 个应用',
                  style: theme.textTheme.labelMedium?.copyWith(
                    color: colorScheme.onSurfaceVariant,
                  ),
                ),
              ],
            ),
            const SizedBox(height: 4),
            Text(
              '基于指纹采集激进程度的伪装强度建议',
              style: theme.textTheme.bodySmall?.copyWith(
                color: colorScheme.onSurfaceVariant,
              ),
            ),
            const SizedBox(height: 12),
            if (riskScores.isEmpty)
              Center(
                child: Padding(
                  padding: const EdgeInsets.symmetric(vertical: 16),
                  child: Text(
                    '暂无风险评分数据',
                    style: theme.textTheme.bodyMedium?.copyWith(
                      color: colorScheme.onSurfaceVariant,
                    ),
                  ),
                ),
              )
            else
              ...riskScores.map((score) => _RiskScoreTile(riskScore: score)),
          ],
        ),
      ),
    );
  }
}

class _RiskScoreTile extends StatelessWidget {
  const _RiskScoreTile({required this.riskScore});

  final AppRiskScore riskScore;

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    final colorScheme = theme.colorScheme;

    return Padding(
      padding: const EdgeInsets.symmetric(vertical: 8),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          Row(
            children: [
              Expanded(
                child: Column(
                  crossAxisAlignment: CrossAxisAlignment.start,
                  children: [
                    Text(
                      riskScore.appName,
                      style: theme.textTheme.bodyMedium?.copyWith(
                        fontWeight: FontWeight.w500,
                      ),
                      maxLines: 1,
                      overflow: TextOverflow.ellipsis,
                    ),
                    Text(
                      riskScore.packageName,
                      style: theme.textTheme.bodySmall?.copyWith(
                        color: colorScheme.onSurfaceVariant,
                        fontFamily: 'monospace',
                        fontSize: 11,
                      ),
                      maxLines: 1,
                      overflow: TextOverflow.ellipsis,
                    ),
                  ],
                ),
              ),
              const SizedBox(width: 8),
              // Score badge
              Container(
                padding: const EdgeInsets.symmetric(horizontal: 8, vertical: 4),
                decoration: BoxDecoration(
                  color: riskScore.levelColor.withOpacity(0.12),
                  borderRadius: BorderRadius.circular(8),
                  border: Border.all(
                    color: riskScore.levelColor.withOpacity(0.4),
                  ),
                ),
                child: Row(
                  mainAxisSize: MainAxisSize.min,
                  children: [
                    Text(
                      '${riskScore.score}',
                      style: theme.textTheme.titleSmall?.copyWith(
                        color: riskScore.levelColor,
                        fontWeight: FontWeight.bold,
                      ),
                    ),
                    const SizedBox(width: 4),
                    Text(
                      riskScore.levelLabel,
                      style: theme.textTheme.labelSmall?.copyWith(
                        color: riskScore.levelColor,
                      ),
                    ),
                  ],
                ),
              ),
            ],
          ),
          const SizedBox(height: 6),
          // Progress bar showing score
          ClipRRect(
            borderRadius: BorderRadius.circular(4),
            child: LinearProgressIndicator(
              value: riskScore.score / 100.0,
              backgroundColor: colorScheme.surfaceContainerHighest,
              valueColor: AlwaysStoppedAnimation<Color>(riskScore.levelColor),
              minHeight: 4,
            ),
          ),
          const SizedBox(height: 4),
          Row(
            children: [
              Icon(Icons.shield_outlined, size: 12, color: riskScore.levelColor),
              const SizedBox(width: 4),
              Text(
                '建议伪装等级: ${riskScore.levelLabel}',
                style: theme.textTheme.labelSmall?.copyWith(
                  color: riskScore.levelColor,
                  fontWeight: FontWeight.w500,
                ),
              ),
              const Spacer(),
              if (riskScore.lastScanned != null)
                Text(
                  _formatRelativeTime(riskScore.lastScanned!),
                  style: theme.textTheme.labelSmall?.copyWith(
                    color: colorScheme.onSurfaceVariant,
                  ),
                ),
            ],
          ),
        ],
      ),
    );
  }

  String _formatRelativeTime(DateTime dt) {
    final diff = DateTime.now().difference(dt);
    if (diff.inMinutes < 1) return '刚刚';
    if (diff.inHours < 1) return '${diff.inMinutes}分钟前';
    if (diff.inDays < 1) return '${diff.inHours}小时前';
    if (diff.inDays < 7) return '${diff.inDays}天前';
    return '${dt.month}/${dt.day}';
  }
}


// ─────────────────────────────────────────────────────────────────────────────
// Section 6: Crash Report History Viewer
// ─────────────────────────────────────────────────────────────────────────────

class _CrashReportSection extends StatelessWidget {
  const _CrashReportSection({required this.crashReports});

  final List<CrashReportEntry> crashReports;

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    final colorScheme = theme.colorScheme;

    return Card(
      child: Padding(
        padding: const EdgeInsets.all(16),
        child: Column(
          crossAxisAlignment: CrossAxisAlignment.start,
          children: [
            Row(
              children: [
                Icon(Icons.bug_report_outlined, color: colorScheme.primary),
                const SizedBox(width: 8),
                Text(
                  '崩溃报告',
                  style: theme.textTheme.titleMedium?.copyWith(
                    fontWeight: FontWeight.w600,
                  ),
                ),
                const Spacer(),
                if (crashReports.isNotEmpty)
                  Text(
                    '${crashReports.length} 条记录',
                    style: theme.textTheme.labelMedium?.copyWith(
                      color: colorScheme.onSurfaceVariant,
                    ),
                  ),
              ],
            ),
            const SizedBox(height: 12),
            if (crashReports.isEmpty)
              Center(
                child: Padding(
                  padding: const EdgeInsets.symmetric(vertical: 16),
                  child: Column(
                    children: [
                      Icon(
                        Icons.check_circle_outline,
                        size: 40,
                        color: Colors.green.withOpacity(0.6),
                      ),
                      const SizedBox(height: 8),
                      Text(
                        '暂无崩溃记录',
                        style: theme.textTheme.bodyMedium?.copyWith(
                          color: colorScheme.onSurfaceVariant,
                        ),
                      ),
                    ],
                  ),
                ),
              )
            else
              // Show latest 10 crash reports
              ...crashReports.take(10).map(
                    (report) => _CrashReportTile(report: report),
                  ),
            if (crashReports.length > 10) ...[
              const SizedBox(height: 8),
              Center(
                child: TextButton(
                  onPressed: () => _showAllCrashReports(context),
                  child: Text('查看全部 ${crashReports.length} 条'),
                ),
              ),
            ],
          ],
        ),
      ),
    );
  }

  void _showAllCrashReports(BuildContext context) {
    showModalBottomSheet(
      context: context,
      isScrollControlled: true,
      useSafeArea: true,
      builder: (ctx) => _CrashReportListSheet(crashReports: crashReports),
    );
  }
}

class _CrashReportTile extends StatelessWidget {
  const _CrashReportTile({required this.report});

  final CrashReportEntry report;

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    final colorScheme = theme.colorScheme;

    final Color typeColor;
    final String typeLabel;
    final IconData typeIcon;

    switch (report.type) {
      case 'flutter':
        typeColor = Colors.blue;
        typeLabel = 'Flutter';
        typeIcon = Icons.flutter_dash;
      case 'native':
        typeColor = Colors.deepOrange;
        typeLabel = 'Native';
        typeIcon = Icons.memory;
      case 'xposed':
        typeColor = Colors.purple;
        typeLabel = 'Xposed';
        typeIcon = Icons.extension;
      default:
        typeColor = colorScheme.onSurfaceVariant;
        typeLabel = report.type;
        typeIcon = Icons.error_outline;
    }

    return InkWell(
      onTap: () => _showCrashDetail(context),
      borderRadius: BorderRadius.circular(8),
      child: Padding(
        padding: const EdgeInsets.symmetric(vertical: 8, horizontal: 4),
        child: Row(
          crossAxisAlignment: CrossAxisAlignment.start,
          children: [
            Container(
              padding: const EdgeInsets.all(4),
              decoration: BoxDecoration(
                color: typeColor.withOpacity(0.12),
                borderRadius: BorderRadius.circular(6),
              ),
              child: Icon(typeIcon, size: 16, color: typeColor),
            ),
            const SizedBox(width: 10),
            Expanded(
              child: Column(
                crossAxisAlignment: CrossAxisAlignment.start,
                children: [
                  Text(
                    report.summary,
                    style: theme.textTheme.bodySmall?.copyWith(
                      fontWeight: FontWeight.w500,
                    ),
                    maxLines: 2,
                    overflow: TextOverflow.ellipsis,
                  ),
                  const SizedBox(height: 2),
                  Row(
                    children: [
                      Container(
                        padding: const EdgeInsets.symmetric(
                          horizontal: 4,
                          vertical: 1,
                        ),
                        decoration: BoxDecoration(
                          color: typeColor.withOpacity(0.1),
                          borderRadius: BorderRadius.circular(3),
                        ),
                        child: Text(
                          typeLabel,
                          style: theme.textTheme.labelSmall?.copyWith(
                            color: typeColor,
                            fontSize: 9,
                            fontWeight: FontWeight.w600,
                          ),
                        ),
                      ),
                      if (report.targetApp != null) ...[
                        const SizedBox(width: 6),
                        Flexible(
                          child: Text(
                            report.targetApp!,
                            style: theme.textTheme.labelSmall?.copyWith(
                              color: colorScheme.onSurfaceVariant,
                              fontSize: 10,
                            ),
                            maxLines: 1,
                            overflow: TextOverflow.ellipsis,
                          ),
                        ),
                      ],
                      const Spacer(),
                      Text(
                        _formatTime(report.timestamp),
                        style: theme.textTheme.labelSmall?.copyWith(
                          color: colorScheme.onSurfaceVariant,
                          fontSize: 10,
                        ),
                      ),
                      if (report.uploaded) ...[
                        const SizedBox(width: 4),
                        Icon(
                          Icons.cloud_done_outlined,
                          size: 12,
                          color: Colors.green.withOpacity(0.7),
                        ),
                      ],
                    ],
                  ),
                ],
              ),
            ),
            const SizedBox(width: 4),
            Icon(
              Icons.chevron_right,
              size: 16,
              color: colorScheme.onSurfaceVariant.withOpacity(0.5),
            ),
          ],
        ),
      ),
    );
  }

  void _showCrashDetail(BuildContext context) {
    showModalBottomSheet(
      context: context,
      isScrollControlled: true,
      useSafeArea: true,
      builder: (ctx) => _CrashDetailSheet(report: report),
    );
  }

  String _formatTime(DateTime dt) {
    final diff = DateTime.now().difference(dt);
    if (diff.inMinutes < 1) return '刚刚';
    if (diff.inHours < 1) return '${diff.inMinutes}分钟前';
    if (diff.inDays < 1) return '${diff.inHours}小时前';
    return '${dt.month}/${dt.day} ${dt.hour.toString().padLeft(2, '0')}:${dt.minute.toString().padLeft(2, '0')}';
  }
}


// ─────────────────────────────────────────────────────────────────────────────
// Crash Report Detail Sheet
// ─────────────────────────────────────────────────────────────────────────────

class _CrashDetailSheet extends StatelessWidget {
  const _CrashDetailSheet({required this.report});

  final CrashReportEntry report;

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    final colorScheme = theme.colorScheme;

    return DraggableScrollableSheet(
      initialChildSize: 0.7,
      minChildSize: 0.4,
      maxChildSize: 0.95,
      expand: false,
      builder: (context, scrollController) {
        return Column(
          children: [
            // Handle bar
            Container(
              margin: const EdgeInsets.only(top: 8),
              width: 40,
              height: 4,
              decoration: BoxDecoration(
                color: colorScheme.onSurfaceVariant.withOpacity(0.3),
                borderRadius: BorderRadius.circular(2),
              ),
            ),
            // Header
            Padding(
              padding: const EdgeInsets.all(16),
              child: Row(
                children: [
                  Icon(Icons.bug_report, color: colorScheme.error),
                  const SizedBox(width: 8),
                  Expanded(
                    child: Text(
                      '崩溃详情',
                      style: theme.textTheme.titleMedium,
                    ),
                  ),
                  IconButton(
                    icon: const Icon(Icons.copy),
                    tooltip: '复制堆栈',
                    onPressed: () {
                      final text = _buildCopyText();
                      Clipboard.setData(ClipboardData(text: text));
                      ScaffoldMessenger.of(context).showSnackBar(
                        const SnackBar(content: Text('已复制到剪贴板')),
                      );
                    },
                  ),
                ],
              ),
            ),
            const Divider(height: 1),
            // Content
            Expanded(
              child: ListView(
                controller: scrollController,
                padding: const EdgeInsets.all(16),
                children: [
                  _DetailRow(label: '类型', value: report.type),
                  const SizedBox(height: 8),
                  _DetailRow(
                    label: '时间',
                    value: report.timestamp.toIso8601String(),
                  ),
                  if (report.targetApp != null) ...[
                    const SizedBox(height: 8),
                    _DetailRow(label: '目标应用', value: report.targetApp!),
                  ],
                  if (report.hookClass != null) ...[
                    const SizedBox(height: 8),
                    _DetailRow(label: 'Hook 类', value: report.hookClass!),
                  ],
                  const SizedBox(height: 8),
                  _DetailRow(
                    label: '已上传',
                    value: report.uploaded ? '是' : '否',
                  ),
                  const SizedBox(height: 16),
                  Text(
                    '摘要',
                    style: theme.textTheme.labelMedium?.copyWith(
                      color: colorScheme.onSurfaceVariant,
                    ),
                  ),
                  const SizedBox(height: 4),
                  Container(
                    width: double.infinity,
                    padding: const EdgeInsets.all(12),
                    decoration: BoxDecoration(
                      color: colorScheme.surfaceContainerHighest,
                      borderRadius: BorderRadius.circular(8),
                    ),
                    child: Text(
                      report.summary,
                      style: theme.textTheme.bodySmall?.copyWith(
                        fontFamily: 'monospace',
                      ),
                    ),
                  ),
                  if (report.stackTrace != null) ...[
                    const SizedBox(height: 16),
                    Text(
                      '堆栈跟踪',
                      style: theme.textTheme.labelMedium?.copyWith(
                        color: colorScheme.onSurfaceVariant,
                      ),
                    ),
                    const SizedBox(height: 4),
                    Container(
                      width: double.infinity,
                      padding: const EdgeInsets.all(12),
                      decoration: BoxDecoration(
                        color: colorScheme.surfaceContainerHighest,
                        borderRadius: BorderRadius.circular(8),
                      ),
                      child: SelectableText(
                        report.stackTrace!,
                        style: theme.textTheme.bodySmall?.copyWith(
                          fontFamily: 'monospace',
                          fontSize: 11,
                          height: 1.4,
                        ),
                      ),
                    ),
                  ],
                ],
              ),
            ),
          ],
        );
      },
    );
  }

  String _buildCopyText() {
    final buffer = StringBuffer();
    buffer.writeln('=== Tiger Crash Report ===');
    buffer.writeln('Type: ${report.type}');
    buffer.writeln('Time: ${report.timestamp.toIso8601String()}');
    if (report.targetApp != null) buffer.writeln('Target: ${report.targetApp}');
    if (report.hookClass != null) buffer.writeln('Hook: ${report.hookClass}');
    buffer.writeln('Summary: ${report.summary}');
    if (report.stackTrace != null) {
      buffer.writeln('');
      buffer.writeln('--- Stack Trace ---');
      buffer.writeln(report.stackTrace);
    }
    return buffer.toString();
  }
}

// ─────────────────────────────────────────────────────────────────────────────
// Crash Report List Sheet (full list)
// ─────────────────────────────────────────────────────────────────────────────

class _CrashReportListSheet extends StatelessWidget {
  const _CrashReportListSheet({required this.crashReports});

  final List<CrashReportEntry> crashReports;

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    final colorScheme = theme.colorScheme;

    return DraggableScrollableSheet(
      initialChildSize: 0.85,
      minChildSize: 0.5,
      maxChildSize: 0.95,
      expand: false,
      builder: (context, scrollController) {
        return Column(
          children: [
            Container(
              margin: const EdgeInsets.only(top: 8),
              width: 40,
              height: 4,
              decoration: BoxDecoration(
                color: colorScheme.onSurfaceVariant.withOpacity(0.3),
                borderRadius: BorderRadius.circular(2),
              ),
            ),
            Padding(
              padding: const EdgeInsets.all(16),
              child: Row(
                children: [
                  Icon(Icons.bug_report_outlined, color: colorScheme.primary),
                  const SizedBox(width: 8),
                  Text(
                    '全部崩溃报告 (${crashReports.length})',
                    style: theme.textTheme.titleMedium,
                  ),
                ],
              ),
            ),
            const Divider(height: 1),
            Expanded(
              child: ListView.builder(
                controller: scrollController,
                padding: const EdgeInsets.all(16),
                itemCount: crashReports.length,
                itemBuilder: (context, index) {
                  return _CrashReportTile(report: crashReports[index]);
                },
              ),
            ),
          ],
        );
      },
    );
  }
}


// ─────────────────────────────────────────────────────────────────────────────
// Shared Sub-Widgets
// ─────────────────────────────────────────────────────────────────────────────

/// A row displaying a label-value pair with an icon.
class _InfoRow extends StatelessWidget {
  const _InfoRow({
    required this.label,
    required this.value,
    required this.icon,
    this.valueColor,
  });

  final String label;
  final String value;
  final IconData icon;
  final Color? valueColor;

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    final colorScheme = theme.colorScheme;

    return Row(
      children: [
        Icon(icon, size: 18, color: colorScheme.onSurfaceVariant),
        const SizedBox(width: 8),
        Text(
          label,
          style: theme.textTheme.bodyMedium?.copyWith(
            color: colorScheme.onSurfaceVariant,
          ),
        ),
        const Spacer(),
        Flexible(
          child: Text(
            value,
            style: theme.textTheme.bodyMedium?.copyWith(
              color: valueColor ?? colorScheme.onSurface,
              fontWeight: FontWeight.w500,
            ),
            textAlign: TextAlign.end,
            overflow: TextOverflow.ellipsis,
          ),
        ),
      ],
    );
  }
}

/// A simple label-value detail row for bottom sheets.
class _DetailRow extends StatelessWidget {
  const _DetailRow({required this.label, required this.value});

  final String label;
  final String value;

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    final colorScheme = theme.colorScheme;

    return Row(
      crossAxisAlignment: CrossAxisAlignment.start,
      children: [
        SizedBox(
          width: 80,
          child: Text(
            label,
            style: theme.textTheme.bodySmall?.copyWith(
              color: colorScheme.onSurfaceVariant,
              fontWeight: FontWeight.w500,
            ),
          ),
        ),
        Expanded(
          child: Text(
            value,
            style: theme.textTheme.bodySmall?.copyWith(
              fontFamily: 'monospace',
            ),
          ),
        ),
      ],
    );
  }
}

/// Small status badge showing positive/negative state.
class _StatusBadge extends StatelessWidget {
  const _StatusBadge({
    required this.label,
    required this.isPositive,
  });

  final String label;
  final bool isPositive;

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    final color =
        isPositive ? Colors.green : Theme.of(context).colorScheme.error;

    return Container(
      padding: const EdgeInsets.symmetric(horizontal: 8, vertical: 4),
      decoration: BoxDecoration(
        color: color.withOpacity(0.12),
        borderRadius: BorderRadius.circular(12),
      ),
      child: Text(
        label,
        style: theme.textTheme.labelSmall?.copyWith(
          color: color,
          fontWeight: FontWeight.w600,
        ),
      ),
    );
  }
}
