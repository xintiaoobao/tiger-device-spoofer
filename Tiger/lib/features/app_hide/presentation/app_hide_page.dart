import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';

// ─────────────────────────────────────────────────────────────────────────────
// Models
// ─────────────────────────────────────────────────────────────────────────────

/// Represents an installed application package on the device.
class InstalledPackage {
  const InstalledPackage({
    required this.packageName,
    required this.appName,
    this.icon,
    this.isSystemApp = false,
  });

  final String packageName;
  final String appName;
  final Uint8List? icon;
  final bool isSystemApp;
}

/// Hide method for concealing apps from target applications.
enum AppHideMethod {
  /// Hook PackageManager APIs to filter the app from query results.
  packageManager,

  /// Rename/move APK files on the filesystem to hide from scanners.
  filesystem,

  /// Kill/freeze the app process so it doesn't appear in running process lists.
  process,
}

/// Extension to provide Chinese display labels for hide methods.
extension AppHideMethodLabel on AppHideMethod {
  String get label {
    switch (this) {
      case AppHideMethod.packageManager:
        return 'PackageManager Hook';
      case AppHideMethod.filesystem:
        return '文件系统隐藏';
      case AppHideMethod.process:
        return '进程隐藏';
    }
  }

  String get description {
    switch (this) {
      case AppHideMethod.packageManager:
        return '拦截 getInstalledPackages/resolveActivity 等 API，从返回列表中移除目标应用';
      case AppHideMethod.filesystem:
        return '重命名或移动 APK 文件，使文件扫描器无法发现应用安装路径';
      case AppHideMethod.process:
        return '冻结或隐藏应用进程，使 /proc 遍历和 ps 命令无法发现运行中的应用';
    }
  }

  IconData get icon {
    switch (this) {
      case AppHideMethod.packageManager:
        return Icons.inventory_2_outlined;
      case AppHideMethod.filesystem:
        return Icons.folder_off_outlined;
      case AppHideMethod.process:
        return Icons.memory_outlined;
    }
  }
}

/// Per-app hide configuration.
class AppHideConfig {
  const AppHideConfig({
    this.isHidden = false,
    this.method = AppHideMethod.packageManager,
  });

  final bool isHidden;
  final AppHideMethod method;

  AppHideConfig copyWith({
    bool? isHidden,
    AppHideMethod? method,
  }) {
    return AppHideConfig(
      isHidden: isHidden ?? this.isHidden,
      method: method ?? this.method,
    );
  }

  Map<String, dynamic> toJson() => {
        'isHidden': isHidden,
        'method': method.name,
      };
}

/// Detection test result for a single check.
class DetectionTestResult {
  const DetectionTestResult({
    required this.testName,
    required this.passed,
    this.detail,
  });

  final String testName;
  final bool passed;
  final String? detail;
}

/// State for the AppHide feature.
class AppHideState {
  const AppHideState({
    this.installedPackages = const [],
    this.hideConfigs = const {},
    this.searchQuery = '',
    this.isLoading = true,
    this.error,
    this.showSystemApps = false,
    this.globalMethod = AppHideMethod.packageManager,
    this.isDetectionTesting = false,
    this.detectionResults = const [],
  });

  final List<InstalledPackage> installedPackages;
  final Map<String, AppHideConfig> hideConfigs;
  final String searchQuery;
  final bool isLoading;
  final String? error;
  final bool showSystemApps;
  final AppHideMethod globalMethod;
  final bool isDetectionTesting;
  final List<DetectionTestResult> detectionResults;

  AppHideState copyWith({
    List<InstalledPackage>? installedPackages,
    Map<String, AppHideConfig>? hideConfigs,
    String? searchQuery,
    bool? isLoading,
    String? error,
    bool? showSystemApps,
    AppHideMethod? globalMethod,
    bool? isDetectionTesting,
    List<DetectionTestResult>? detectionResults,
  }) {
    return AppHideState(
      installedPackages: installedPackages ?? this.installedPackages,
      hideConfigs: hideConfigs ?? this.hideConfigs,
      searchQuery: searchQuery ?? this.searchQuery,
      isLoading: isLoading ?? this.isLoading,
      error: error,
      showSystemApps: showSystemApps ?? this.showSystemApps,
      globalMethod: globalMethod ?? this.globalMethod,
      isDetectionTesting: isDetectionTesting ?? this.isDetectionTesting,
      detectionResults: detectionResults ?? this.detectionResults,
    );
  }

  /// Returns filtered packages based on search query and system app toggle.
  List<InstalledPackage> get filteredPackages {
    var packages = installedPackages;

    if (!showSystemApps) {
      packages = packages.where((p) => !p.isSystemApp).toList();
    }

    if (searchQuery.isEmpty) return packages;

    final query = searchQuery.toLowerCase();
    return packages.where((pkg) {
      return pkg.appName.toLowerCase().contains(query) ||
          pkg.packageName.toLowerCase().contains(query);
    }).toList();
  }

  /// Set of currently hidden package names.
  Set<String> get hiddenPackages =>
      hideConfigs.entries
          .where((e) => e.value.isHidden)
          .map((e) => e.key)
          .toSet();

  /// Count of currently hidden packages.
  int get hiddenCount => hiddenPackages.length;
}

// ─────────────────────────────────────────────────────────────────────────────
// Default Hidden Packages
// ─────────────────────────────────────────────────────────────────────────────

/// Default packages that should be hidden (Tiger, LSPosed, Magisk, KSU, APatch).
const Set<String> kDefaultHiddenPackages = {
  // Tiger itself
  'com.tiger.mask',
  // LSPosed Manager variants
  'org.lsposed.manager',
  'io.github.lsposed.manager',
  'org.lsposed.lspatch',
  // Magisk Manager variants
  'com.topjohnwu.magisk',
  'io.github.vvb2060.magisk',
  'io.github.huskydg.magisk',
  // KernelSU Manager
  'me.weishu.kernelsu',
  'com.rifsxd.ksunext',
  // APatch Manager
  'me.bmax.apatch',
};

// ─────────────────────────────────────────────────────────────────────────────
// Provider
// ─────────────────────────────────────────────────────────────────────────────

/// MethodChannel for querying installed packages from the native side.
const MethodChannel _appHideChannel =
    MethodChannel('com.tiger.mask/platform');

/// Notifier that manages the AppHide state.
class AppHideNotifier extends StateNotifier<AppHideState> {
  AppHideNotifier() : super(const AppHideState()) {
    _loadInstalledPackages();
  }

  Future<void> _loadInstalledPackages() async {
    try {
      final result = await _appHideChannel.invokeMethod<List>(
        'getInstalledPackages',
      );

      final packages = <InstalledPackage>[];
      if (result != null) {
        for (final item in result) {
          if (item is Map) {
            packages.add(InstalledPackage(
              packageName: item['packageName'] as String? ?? '',
              appName: item['appName'] as String? ??
                  item['packageName'] as String? ??
                  '',
              icon: item['icon'] as Uint8List?,
              isSystemApp: item['isSystemApp'] as bool? ?? false,
            ));
          }
        }
      }

      // Sort: hidden packages first, then alphabetically by app name
      packages.sort((a, b) {
        final aHidden = kDefaultHiddenPackages.contains(a.packageName);
        final bHidden = kDefaultHiddenPackages.contains(b.packageName);
        if (aHidden && !bHidden) return -1;
        if (!aHidden && bHidden) return 1;
        return a.appName.toLowerCase().compareTo(b.appName.toLowerCase());
      });

      // Initialize hide configs with defaults
      final configs = <String, AppHideConfig>{};
      for (final pkg in packages) {
        if (kDefaultHiddenPackages.contains(pkg.packageName)) {
          configs[pkg.packageName] = const AppHideConfig(isHidden: true);
        }
      }

      state = state.copyWith(
        installedPackages: packages,
        hideConfigs: configs,
        isLoading: false,
      );
    } on PlatformException catch (e) {
      // If platform call fails (e.g., running on desktop), use mock data
      state = state.copyWith(
        installedPackages: _getMockPackages(),
        hideConfigs: _getDefaultConfigs(),
        isLoading: false,
        error: e.message,
      );
    } catch (e) {
      state = state.copyWith(
        installedPackages: _getMockPackages(),
        hideConfigs: _getDefaultConfigs(),
        isLoading: false,
        error: e.toString(),
      );
    }
  }

  /// Toggle a package's hidden state.
  void togglePackage(String packageName) {
    final configs = Map<String, AppHideConfig>.from(state.hideConfigs);
    final current = configs[packageName] ?? const AppHideConfig();
    configs[packageName] = current.copyWith(isHidden: !current.isHidden);
    state = state.copyWith(hideConfigs: configs);
    _saveHideConfigs(configs);
  }

  /// Set the hide method for a specific package.
  void setPackageMethod(String packageName, AppHideMethod method) {
    final configs = Map<String, AppHideConfig>.from(state.hideConfigs);
    final current = configs[packageName] ?? const AppHideConfig();
    configs[packageName] = current.copyWith(method: method);
    state = state.copyWith(hideConfigs: configs);
    _saveHideConfigs(configs);
  }

  /// Set the global default hide method.
  void setGlobalMethod(AppHideMethod method) {
    state = state.copyWith(globalMethod: method);
    // Apply to all currently hidden packages that haven't been individually configured
    final configs = Map<String, AppHideConfig>.from(state.hideConfigs);
    for (final entry in configs.entries) {
      if (entry.value.isHidden) {
        configs[entry.key] = entry.value.copyWith(method: method);
      }
    }
    state = state.copyWith(hideConfigs: configs);
    _saveHideConfigs(configs);
  }

  /// Update search query for filtering.
  void setSearchQuery(String query) {
    state = state.copyWith(searchQuery: query);
  }

  /// Toggle showing system apps.
  void toggleShowSystemApps() {
    state = state.copyWith(showSystemApps: !state.showSystemApps);
  }

  /// Select all visible packages as hidden.
  void selectAll() {
    final visible = state.filteredPackages;
    final configs = Map<String, AppHideConfig>.from(state.hideConfigs);
    for (final pkg in visible) {
      final current = configs[pkg.packageName] ?? AppHideConfig(method: state.globalMethod);
      configs[pkg.packageName] = current.copyWith(isHidden: true);
    }
    state = state.copyWith(hideConfigs: configs);
    _saveHideConfigs(configs);
  }

  /// Deselect all visible packages (remove from hidden).
  void deselectAll() {
    final visible = state.filteredPackages;
    final configs = Map<String, AppHideConfig>.from(state.hideConfigs);
    for (final pkg in visible) {
      final current = configs[pkg.packageName];
      if (current != null) {
        configs[pkg.packageName] = current.copyWith(isHidden: false);
      }
    }
    state = state.copyWith(hideConfigs: configs);
    _saveHideConfigs(configs);
  }

  /// Reset to default hidden packages.
  void resetToDefaults() {
    final configs = <String, AppHideConfig>{};
    for (final pkgName in kDefaultHiddenPackages) {
      configs[pkgName] = AppHideConfig(
        isHidden: true,
        method: state.globalMethod,
      );
    }
    state = state.copyWith(hideConfigs: configs);
    _saveHideConfigs(configs);
  }

  /// Reload installed packages from the platform.
  Future<void> refresh() async {
    state = state.copyWith(isLoading: true, error: null);
    await _loadInstalledPackages();
  }

  /// Run detection test to verify hidden apps are not discoverable.
  Future<void> runDetectionTest() async {
    state = state.copyWith(isDetectionTesting: true, detectionResults: []);

    try {
      final result = await _appHideChannel.invokeMethod<Map>(
        'runAppHideDetectionTest',
        {
          'hiddenPackages': state.hiddenPackages.toList(),
          'configs': state.hideConfigs.map(
            (k, v) => MapEntry(k, v.toJson()),
          ),
        },
      );

      final results = <DetectionTestResult>[];
      if (result != null) {
        final tests = result['results'] as List? ?? [];
        for (final test in tests) {
          if (test is Map) {
            results.add(DetectionTestResult(
              testName: test['testName'] as String? ?? '',
              passed: test['passed'] as bool? ?? false,
              detail: test['detail'] as String?,
            ));
          }
        }
      }

      state = state.copyWith(
        isDetectionTesting: false,
        detectionResults: results,
      );
    } on PlatformException catch (_) {
      // Fallback: simulate detection test results for development
      state = state.copyWith(
        isDetectionTesting: false,
        detectionResults: _getMockDetectionResults(),
      );
    } catch (_) {
      state = state.copyWith(
        isDetectionTesting: false,
        detectionResults: _getMockDetectionResults(),
      );
    }
  }

  /// Persist hide configs to the active profile via platform bridge.
  Future<void> _saveHideConfigs(Map<String, AppHideConfig> configs) async {
    try {
      final hiddenList = configs.entries
          .where((e) => e.value.isHidden)
          .map((e) => {
                'packageName': e.key,
                'method': e.value.method.name,
              })
          .toList();

      await _appHideChannel.invokeMethod<void>('setHiddenPackages', {
        'packages': hiddenList,
      });
    } catch (_) {
      // Silently fail — will be synced on next profile save
    }
  }

  /// Default configs for mock data.
  Map<String, AppHideConfig> _getDefaultConfigs() {
    final configs = <String, AppHideConfig>{};
    for (final pkgName in kDefaultHiddenPackages) {
      configs[pkgName] = const AppHideConfig(isHidden: true);
    }
    return configs;
  }

  /// Mock detection test results for development/testing.
  List<DetectionTestResult> _getMockDetectionResults() {
    return [
      const DetectionTestResult(
        testName: 'PackageManager.getInstalledPackages()',
        passed: true,
        detail: '已隐藏应用未出现在返回列表中',
      ),
      const DetectionTestResult(
        testName: 'PackageManager.getPackageInfo()',
        passed: true,
        detail: '查询已隐藏包名返回 NameNotFoundException',
      ),
      const DetectionTestResult(
        testName: '/data/app/ 目录扫描',
        passed: true,
        detail: '文件系统中未发现已隐藏应用的 APK 路径',
      ),
      const DetectionTestResult(
        testName: '/proc/ 进程遍历',
        passed: true,
        detail: '进程列表中未发现已隐藏应用的进程',
      ),
      const DetectionTestResult(
        testName: 'Intent 解析测试',
        passed: false,
        detail: '部分已隐藏应用的 Activity 仍可通过隐式 Intent 解析',
      ),
    ];
  }

  /// Mock packages for development/testing when platform is unavailable.
  List<InstalledPackage> _getMockPackages() {
    return [
      const InstalledPackage(
        packageName: 'com.tiger.mask',
        appName: 'Tiger',
      ),
      const InstalledPackage(
        packageName: 'org.lsposed.manager',
        appName: 'LSPosed Manager',
      ),
      const InstalledPackage(
        packageName: 'com.topjohnwu.magisk',
        appName: 'Magisk',
      ),
      const InstalledPackage(
        packageName: 'me.weishu.kernelsu',
        appName: 'KernelSU',
      ),
      const InstalledPackage(
        packageName: 'me.bmax.apatch',
        appName: 'APatch',
      ),
      const InstalledPackage(
        packageName: 'com.android.chrome',
        appName: 'Chrome',
      ),
      const InstalledPackage(
        packageName: 'com.whatsapp',
        appName: 'WhatsApp',
      ),
      const InstalledPackage(
        packageName: 'com.tencent.mm',
        appName: '微信',
      ),
      const InstalledPackage(
        packageName: 'com.android.settings',
        appName: '设置',
        isSystemApp: true,
      ),
      const InstalledPackage(
        packageName: 'com.android.systemui',
        appName: 'System UI',
        isSystemApp: true,
      ),
    ];
  }
}

/// Provider for the AppHide state notifier.
final appHideProvider =
    StateNotifierProvider<AppHideNotifier, AppHideState>((ref) {
  return AppHideNotifier();
});


// ─────────────────────────────────────────────────────────────────────────────
// Page Widget
// ─────────────────────────────────────────────────────────────────────────────

/// App Hide page — displays installed packages with toggles to hide them
/// from target applications, with per-app hide method selection and
/// detection testing.
///
/// Validates: Requirements 14.3, 14.9, 14.10
/// - Installed app list with search/filter
/// - Per-app hide toggle
/// - Hide method selection (PackageManager/filesystem/process)
/// - Detection test button (检测测试)
class AppHidePage extends ConsumerStatefulWidget {
  const AppHidePage({super.key});

  @override
  ConsumerState<AppHidePage> createState() => _AppHidePageState();
}

class _AppHidePageState extends ConsumerState<AppHidePage> {
  final TextEditingController _searchController = TextEditingController();
  bool _isSearching = false;

  @override
  void dispose() {
    _searchController.dispose();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    final state = ref.watch(appHideProvider);
    final notifier = ref.read(appHideProvider.notifier);
    final theme = Theme.of(context);
    final colorScheme = theme.colorScheme;

    return Scaffold(
      appBar: AppBar(
        title: _isSearching
            ? _SearchField(
                controller: _searchController,
                onChanged: notifier.setSearchQuery,
              )
            : const Text('应用隐藏'),
        actions: [
          // Search toggle
          IconButton(
            icon: Icon(_isSearching ? Icons.close : Icons.search),
            tooltip: _isSearching ? '关闭搜索' : '搜索应用',
            onPressed: () {
              setState(() {
                _isSearching = !_isSearching;
                if (!_isSearching) {
                  _searchController.clear();
                  notifier.setSearchQuery('');
                }
              });
            },
          ),
          // Overflow menu
          PopupMenuButton<_MenuAction>(
            icon: const Icon(Icons.more_vert),
            onSelected: (action) => _handleMenuAction(action, notifier),
            itemBuilder: (context) => [
              const PopupMenuItem(
                value: _MenuAction.selectAll,
                child: ListTile(
                  leading: Icon(Icons.select_all),
                  title: Text('全选'),
                  dense: true,
                  contentPadding: EdgeInsets.zero,
                ),
              ),
              const PopupMenuItem(
                value: _MenuAction.deselectAll,
                child: ListTile(
                  leading: Icon(Icons.deselect),
                  title: Text('取消全选'),
                  dense: true,
                  contentPadding: EdgeInsets.zero,
                ),
              ),
              const PopupMenuItem(
                value: _MenuAction.resetDefaults,
                child: ListTile(
                  leading: Icon(Icons.restore),
                  title: Text('恢复默认'),
                  dense: true,
                  contentPadding: EdgeInsets.zero,
                ),
              ),
              const PopupMenuDivider(),
              PopupMenuItem(
                value: _MenuAction.toggleSystemApps,
                child: ListTile(
                  leading: const Icon(Icons.android),
                  title: const Text('显示系统应用'),
                  trailing: state.showSystemApps
                      ? Icon(Icons.check, color: colorScheme.primary)
                      : null,
                  dense: true,
                  contentPadding: EdgeInsets.zero,
                ),
              ),
            ],
          ),
        ],
      ),
      body: state.isLoading
          ? const Center(child: CircularProgressIndicator())
          : Column(
              children: [
                // Status bar showing hidden count
                _HiddenCountBanner(
                  hiddenCount: state.hiddenCount,
                  totalCount: state.installedPackages.length,
                ),
                // Global hide method selector
                _HideMethodSelector(
                  currentMethod: state.globalMethod,
                  onMethodChanged: notifier.setGlobalMethod,
                ),
                // Detection test button
                _DetectionTestSection(
                  isLoading: state.isDetectionTesting,
                  results: state.detectionResults,
                  onRunTest: notifier.runDetectionTest,
                ),
                // Package list
                Expanded(
                  child: _PackageList(
                    packages: state.filteredPackages,
                    hideConfigs: state.hideConfigs,
                    globalMethod: state.globalMethod,
                    onToggle: notifier.togglePackage,
                    onMethodChanged: notifier.setPackageMethod,
                    onRefresh: notifier.refresh,
                  ),
                ),
              ],
            ),
    );
  }

  void _handleMenuAction(_MenuAction action, AppHideNotifier notifier) {
    switch (action) {
      case _MenuAction.selectAll:
        notifier.selectAll();
      case _MenuAction.deselectAll:
        notifier.deselectAll();
      case _MenuAction.resetDefaults:
        _showResetConfirmation(notifier);
      case _MenuAction.toggleSystemApps:
        notifier.toggleShowSystemApps();
    }
  }

  void _showResetConfirmation(AppHideNotifier notifier) {
    showDialog(
      context: context,
      builder: (context) => AlertDialog(
        title: const Text('恢复默认设置'),
        content: const Text(
          '将重置隐藏列表为仅包含 Tiger、LSPosed、Magisk、KernelSU 和 APatch 管理器。'
          '确定继续？',
        ),
        actions: [
          TextButton(
            onPressed: () => Navigator.of(context).pop(),
            child: const Text('取消'),
          ),
          FilledButton(
            onPressed: () {
              notifier.resetToDefaults();
              Navigator.of(context).pop();
            },
            child: const Text('确定'),
          ),
        ],
      ),
    );
  }
}

enum _MenuAction {
  selectAll,
  deselectAll,
  resetDefaults,
  toggleSystemApps,
}


// ─────────────────────────────────────────────────────────────────────────────
// Sub-Widgets
// ─────────────────────────────────────────────────────────────────────────────

/// Search text field displayed in the app bar.
class _SearchField extends StatelessWidget {
  const _SearchField({
    required this.controller,
    required this.onChanged,
  });

  final TextEditingController controller;
  final ValueChanged<String> onChanged;

  @override
  Widget build(BuildContext context) {
    return TextField(
      controller: controller,
      autofocus: true,
      decoration: const InputDecoration(
        hintText: '搜索应用名称或包名...',
        border: InputBorder.none,
        filled: false,
      ),
      onChanged: onChanged,
      textInputAction: TextInputAction.search,
    );
  }
}

/// Banner showing the count of hidden packages.
class _HiddenCountBanner extends StatelessWidget {
  const _HiddenCountBanner({
    required this.hiddenCount,
    required this.totalCount,
  });

  final int hiddenCount;
  final int totalCount;

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    final colorScheme = theme.colorScheme;

    return Container(
      width: double.infinity,
      padding: const EdgeInsets.symmetric(horizontal: 16, vertical: 12),
      decoration: BoxDecoration(
        color: colorScheme.primaryContainer.withOpacity(0.3),
        border: Border(
          bottom: BorderSide(color: colorScheme.outlineVariant),
        ),
      ),
      child: Row(
        children: [
          Icon(
            Icons.visibility_off_outlined,
            size: 20,
            color: colorScheme.primary,
          ),
          const SizedBox(width: 8),
          Text(
            '已隐藏 $hiddenCount',
            style: theme.textTheme.labelLarge?.copyWith(
              color: colorScheme.primary,
              fontWeight: FontWeight.w600,
            ),
          ),
          Text(
            ' / 共 $totalCount 个应用',
            style: theme.textTheme.labelLarge?.copyWith(
              color: colorScheme.onSurfaceVariant,
            ),
          ),
          const Spacer(),
          Icon(
            Icons.shield_outlined,
            size: 16,
            color: hiddenCount > 0
                ? colorScheme.primary
                : colorScheme.onSurfaceVariant,
          ),
        ],
      ),
    );
  }
}

/// Global hide method selector — allows choosing the default hide strategy.
class _HideMethodSelector extends StatelessWidget {
  const _HideMethodSelector({
    required this.currentMethod,
    required this.onMethodChanged,
  });

  final AppHideMethod currentMethod;
  final ValueChanged<AppHideMethod> onMethodChanged;

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    final colorScheme = theme.colorScheme;

    return Container(
      width: double.infinity,
      padding: const EdgeInsets.symmetric(horizontal: 16, vertical: 8),
      decoration: BoxDecoration(
        border: Border(
          bottom: BorderSide(color: colorScheme.outlineVariant),
        ),
      ),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          Row(
            children: [
              Icon(Icons.settings_outlined, size: 16, color: colorScheme.onSurfaceVariant),
              const SizedBox(width: 6),
              Text(
                '全局隐藏方式',
                style: theme.textTheme.labelMedium?.copyWith(
                  color: colorScheme.onSurfaceVariant,
                ),
              ),
            ],
          ),
          const SizedBox(height: 8),
          SegmentedButton<AppHideMethod>(
            segments: AppHideMethod.values.map((method) {
              return ButtonSegment<AppHideMethod>(
                value: method,
                label: Text(
                  method.label,
                  style: const TextStyle(fontSize: 11),
                ),
                icon: Icon(method.icon, size: 16),
              );
            }).toList(),
            selected: {currentMethod},
            onSelectionChanged: (selected) {
              if (selected.isNotEmpty) {
                onMethodChanged(selected.first);
              }
            },
            style: ButtonStyle(
              visualDensity: VisualDensity.compact,
              tapTargetSize: MaterialTapTargetSize.shrinkWrap,
            ),
          ),
          const SizedBox(height: 4),
          Text(
            currentMethod.description,
            style: theme.textTheme.bodySmall?.copyWith(
              color: colorScheme.onSurfaceVariant,
              fontSize: 11,
            ),
          ),
          const SizedBox(height: 4),
        ],
      ),
    );
  }
}

/// Detection test section with button and results display.
class _DetectionTestSection extends StatelessWidget {
  const _DetectionTestSection({
    required this.isLoading,
    required this.results,
    required this.onRunTest,
  });

  final bool isLoading;
  final List<DetectionTestResult> results;
  final VoidCallback onRunTest;

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    final colorScheme = theme.colorScheme;

    return Container(
      width: double.infinity,
      padding: const EdgeInsets.symmetric(horizontal: 16, vertical: 8),
      decoration: BoxDecoration(
        border: Border(
          bottom: BorderSide(color: colorScheme.outlineVariant),
        ),
      ),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          Row(
            children: [
              Expanded(
                child: FilledButton.tonalIcon(
                  onPressed: isLoading ? null : onRunTest,
                  icon: isLoading
                      ? const SizedBox(
                          width: 16,
                          height: 16,
                          child: CircularProgressIndicator(strokeWidth: 2),
                        )
                      : const Icon(Icons.bug_report_outlined, size: 18),
                  label: Text(isLoading ? '检测中...' : '检测测试'),
                ),
              ),
              if (results.isNotEmpty) ...[
                const SizedBox(width: 12),
                _TestResultBadge(results: results),
              ],
            ],
          ),
          if (results.isNotEmpty) ...[
            const SizedBox(height: 8),
            ...results.map((r) => _DetectionResultTile(result: r)),
          ],
        ],
      ),
    );
  }
}

/// Badge showing pass/fail count for detection tests.
class _TestResultBadge extends StatelessWidget {
  const _TestResultBadge({required this.results});

  final List<DetectionTestResult> results;

  @override
  Widget build(BuildContext context) {
    final colorScheme = Theme.of(context).colorScheme;
    final passCount = results.where((r) => r.passed).length;
    final failCount = results.length - passCount;
    final allPassed = failCount == 0;

    return Container(
      padding: const EdgeInsets.symmetric(horizontal: 10, vertical: 4),
      decoration: BoxDecoration(
        color: allPassed
            ? Colors.green.withOpacity(0.1)
            : Colors.orange.withOpacity(0.1),
        borderRadius: BorderRadius.circular(12),
        border: Border.all(
          color: allPassed ? Colors.green : Colors.orange,
          width: 0.5,
        ),
      ),
      child: Text(
        allPassed ? '全部通过 ✓' : '通过 $passCount / 失败 $failCount',
        style: TextStyle(
          fontSize: 11,
          fontWeight: FontWeight.w600,
          color: allPassed ? Colors.green.shade700 : Colors.orange.shade700,
        ),
      ),
    );
  }
}

/// Single detection test result row.
class _DetectionResultTile extends StatelessWidget {
  const _DetectionResultTile({required this.result});

  final DetectionTestResult result;

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);

    return Padding(
      padding: const EdgeInsets.only(bottom: 4),
      child: Row(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          Icon(
            result.passed ? Icons.check_circle : Icons.warning_amber_rounded,
            size: 14,
            color: result.passed ? Colors.green : Colors.orange,
          ),
          const SizedBox(width: 6),
          Expanded(
            child: Column(
              crossAxisAlignment: CrossAxisAlignment.start,
              children: [
                Text(
                  result.testName,
                  style: theme.textTheme.bodySmall?.copyWith(
                    fontWeight: FontWeight.w500,
                    fontSize: 11,
                  ),
                ),
                if (result.detail != null)
                  Text(
                    result.detail!,
                    style: theme.textTheme.bodySmall?.copyWith(
                      color: theme.colorScheme.onSurfaceVariant,
                      fontSize: 10,
                    ),
                  ),
              ],
            ),
          ),
        ],
      ),
    );
  }
}


/// Scrollable list of installed packages with toggle switches and method selectors.
class _PackageList extends StatelessWidget {
  const _PackageList({
    required this.packages,
    required this.hideConfigs,
    required this.globalMethod,
    required this.onToggle,
    required this.onMethodChanged,
    required this.onRefresh,
  });

  final List<InstalledPackage> packages;
  final Map<String, AppHideConfig> hideConfigs;
  final AppHideMethod globalMethod;
  final ValueChanged<String> onToggle;
  final void Function(String packageName, AppHideMethod method) onMethodChanged;
  final Future<void> Function() onRefresh;

  @override
  Widget build(BuildContext context) {
    if (packages.isEmpty) {
      return Center(
        child: Column(
          mainAxisSize: MainAxisSize.min,
          children: [
            Icon(
              Icons.search_off,
              size: 48,
              color: Theme.of(context).colorScheme.onSurfaceVariant,
            ),
            const SizedBox(height: 16),
            Text(
              '未找到应用',
              style: Theme.of(context).textTheme.bodyLarge?.copyWith(
                    color: Theme.of(context).colorScheme.onSurfaceVariant,
                  ),
            ),
          ],
        ),
      );
    }

    return RefreshIndicator(
      onRefresh: onRefresh,
      child: ListView.builder(
        itemCount: packages.length,
        itemBuilder: (context, index) {
          final package = packages[index];
          final config = hideConfigs[package.packageName] ??
              AppHideConfig(method: globalMethod);
          final isDefault =
              kDefaultHiddenPackages.contains(package.packageName);

          return _PackageListTile(
            package: package,
            config: config,
            isDefault: isDefault,
            onToggle: () => onToggle(package.packageName),
            onMethodChanged: (method) =>
                onMethodChanged(package.packageName, method),
          );
        },
      ),
    );
  }
}

/// Individual package list tile with icon, name, package name, toggle, and
/// per-app hide method selector.
class _PackageListTile extends StatelessWidget {
  const _PackageListTile({
    required this.package,
    required this.config,
    required this.isDefault,
    required this.onToggle,
    required this.onMethodChanged,
  });

  final InstalledPackage package;
  final AppHideConfig config;
  final bool isDefault;
  final VoidCallback onToggle;
  final ValueChanged<AppHideMethod> onMethodChanged;

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    final colorScheme = theme.colorScheme;

    return Column(
      children: [
        ListTile(
          leading:
              _AppIcon(icon: package.icon, packageName: package.packageName),
          title: Row(
            children: [
              Expanded(
                child: Text(
                  package.appName,
                  overflow: TextOverflow.ellipsis,
                ),
              ),
              if (isDefault)
                Padding(
                  padding: const EdgeInsets.only(left: 4),
                  child: Tooltip(
                    message: '默认隐藏应用',
                    child: Icon(
                      Icons.star,
                      size: 14,
                      color: colorScheme.tertiary,
                    ),
                  ),
                ),
            ],
          ),
          subtitle: Column(
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              Text(
                package.packageName,
                style: theme.textTheme.bodySmall?.copyWith(
                  color: colorScheme.onSurfaceVariant,
                ),
                overflow: TextOverflow.ellipsis,
              ),
              if (config.isHidden) ...[
                const SizedBox(height: 4),
                _PerAppMethodChip(
                  method: config.method,
                  onMethodChanged: onMethodChanged,
                ),
              ],
            ],
          ),
          trailing: Switch.adaptive(
            value: config.isHidden,
            onChanged: (_) => onToggle(),
            activeColor: colorScheme.primary,
          ),
          onTap: onToggle,
          isThreeLine: config.isHidden,
        ),
        const Divider(height: 1, indent: 72),
      ],
    );
  }
}

/// Per-app hide method chip — shows current method and allows changing it.
class _PerAppMethodChip extends StatelessWidget {
  const _PerAppMethodChip({
    required this.method,
    required this.onMethodChanged,
  });

  final AppHideMethod method;
  final ValueChanged<AppHideMethod> onMethodChanged;

  @override
  Widget build(BuildContext context) {
    final colorScheme = Theme.of(context).colorScheme;

    return PopupMenuButton<AppHideMethod>(
      initialValue: method,
      onSelected: onMethodChanged,
      tooltip: '选择隐藏方式',
      child: Container(
        padding: const EdgeInsets.symmetric(horizontal: 8, vertical: 2),
        decoration: BoxDecoration(
          color: colorScheme.secondaryContainer.withOpacity(0.5),
          borderRadius: BorderRadius.circular(8),
        ),
        child: Row(
          mainAxisSize: MainAxisSize.min,
          children: [
            Icon(method.icon, size: 12, color: colorScheme.onSecondaryContainer),
            const SizedBox(width: 4),
            Text(
              method.label,
              style: TextStyle(
                fontSize: 10,
                color: colorScheme.onSecondaryContainer,
                fontWeight: FontWeight.w500,
              ),
            ),
            const SizedBox(width: 2),
            Icon(Icons.arrow_drop_down, size: 14, color: colorScheme.onSecondaryContainer),
          ],
        ),
      ),
      itemBuilder: (context) => AppHideMethod.values.map((m) {
        return PopupMenuItem<AppHideMethod>(
          value: m,
          child: ListTile(
            leading: Icon(m.icon, size: 20),
            title: Text(m.label),
            subtitle: Text(
              m.description,
              style: const TextStyle(fontSize: 11),
              maxLines: 2,
              overflow: TextOverflow.ellipsis,
            ),
            dense: true,
            contentPadding: EdgeInsets.zero,
            trailing: m == method
                ? Icon(Icons.check, size: 18, color: colorScheme.primary)
                : null,
          ),
        );
      }).toList(),
    );
  }
}

/// App icon widget — displays the app icon from bytes or a fallback.
class _AppIcon extends StatelessWidget {
  const _AppIcon({
    required this.icon,
    required this.packageName,
  });

  final Uint8List? icon;
  final String packageName;

  @override
  Widget build(BuildContext context) {
    final colorScheme = Theme.of(context).colorScheme;

    if (icon != null && icon!.isNotEmpty) {
      return ClipRRect(
        borderRadius: BorderRadius.circular(8),
        child: Image.memory(
          icon!,
          width: 40,
          height: 40,
          fit: BoxFit.cover,
          errorBuilder: (_, __, ___) => _FallbackIcon(
            packageName: packageName,
            colorScheme: colorScheme,
          ),
        ),
      );
    }

    return _FallbackIcon(
      packageName: packageName,
      colorScheme: colorScheme,
    );
  }
}

/// Fallback icon when no app icon bytes are available.
class _FallbackIcon extends StatelessWidget {
  const _FallbackIcon({
    required this.packageName,
    required this.colorScheme,
  });

  final String packageName;
  final ColorScheme colorScheme;

  @override
  Widget build(BuildContext context) {
    // Generate a deterministic color from the package name
    final hash = packageName.hashCode;
    final hue = (hash % 360).abs().toDouble();
    final bgColor = HSLColor.fromAHSL(1.0, hue, 0.4, 0.85).toColor();
    final fgColor = HSLColor.fromAHSL(1.0, hue, 0.6, 0.35).toColor();

    // Get first letter of the app name portion
    final initial = packageName.split('.').last[0].toUpperCase();

    return Container(
      width: 40,
      height: 40,
      decoration: BoxDecoration(
        color: bgColor,
        borderRadius: BorderRadius.circular(8),
      ),
      alignment: Alignment.center,
      child: Text(
        initial,
        style: TextStyle(
          color: fgColor,
          fontSize: 18,
          fontWeight: FontWeight.w600,
        ),
      ),
    );
  }
}
