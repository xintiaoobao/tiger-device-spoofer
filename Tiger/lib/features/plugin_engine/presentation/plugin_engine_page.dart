import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';

import '../../plugins/providers/plugin_providers.dart';

/// 插件引擎页面 — 已安装插件列表、插件市场浏览、启用/禁用开关、
/// 插件配置面板、Ed25519 签名验证状态。
///
/// Requirements: 14.6, 14.9, 14.10
class PluginEnginePage extends ConsumerStatefulWidget {
  const PluginEnginePage({super.key});

  @override
  ConsumerState<PluginEnginePage> createState() => _PluginEnginePageState();
}

class _PluginEnginePageState extends ConsumerState<PluginEnginePage>
    with SingleTickerProviderStateMixin {
  late final TabController _tabController;
  final _searchController = TextEditingController();
  bool _isSearchVisible = false;

  @override
  void initState() {
    super.initState();
    _tabController = TabController(length: 2, vsync: this);
    _tabController.addListener(() {
      if (!_tabController.indexIsChanging) {
        final tab = _tabController.index == 0
            ? PluginTab.installed
            : PluginTab.marketplace;
        ref.read(pluginPageProvider.notifier).setTab(tab);
      }
    });
  }

  @override
  void dispose() {
    _tabController.dispose();
    _searchController.dispose();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    final colorScheme = theme.colorScheme;
    final state = ref.watch(pluginPageProvider);

    // 监听错误
    ref.listen<PluginPageState>(pluginPageProvider, (prev, next) {
      if (next.error != null && prev?.error != next.error) {
        ScaffoldMessenger.of(context).showSnackBar(
          SnackBar(
            content: Text(next.error!),
            backgroundColor: colorScheme.error,
          ),
        );
        ref.read(pluginPageProvider.notifier).clearError();
      }
    });

    return Scaffold(
      appBar: AppBar(
        title: _isSearchVisible
            ? _SearchField(
                controller: _searchController,
                onChanged: (query) {
                  ref.read(pluginPageProvider.notifier).setSearchQuery(query);
                },
              )
            : const Text('插件引擎'),
        actions: [
          IconButton(
            icon: Icon(_isSearchVisible ? Icons.close : Icons.search),
            tooltip: _isSearchVisible ? '关闭搜索' : '搜索插件',
            onPressed: () {
              setState(() {
                _isSearchVisible = !_isSearchVisible;
                if (!_isSearchVisible) {
                  _searchController.clear();
                  ref.read(pluginPageProvider.notifier).setSearchQuery('');
                }
              });
            },
          ),
          PopupMenuButton<_GlobalAction>(
            icon: const Icon(Icons.more_vert),
            tooltip: '更多操作',
            onSelected: (action) => _handleGlobalAction(action),
            itemBuilder: (context) => [
              const PopupMenuItem(
                value: _GlobalAction.installFromFile,
                child: ListTile(
                  leading: Icon(Icons.file_open_outlined),
                  title: Text('从文件安装'),
                  contentPadding: EdgeInsets.zero,
                ),
              ),
              const PopupMenuItem(
                value: _GlobalAction.refresh,
                child: ListTile(
                  leading: Icon(Icons.refresh),
                  title: Text('刷新'),
                  contentPadding: EdgeInsets.zero,
                ),
              ),
            ],
          ),
        ],
        bottom: TabBar(
          controller: _tabController,
          tabs: [
            Tab(
              icon: const Icon(Icons.extension),
              text: '已安装 (${state.installedPlugins.length})',
            ),
            const Tab(
              icon: Icon(Icons.store_outlined),
              text: '插件市场',
            ),
          ],
        ),
      ),
      body: state.isLoading
          ? const Center(child: CircularProgressIndicator())
          : TabBarView(
              controller: _tabController,
              children: [
                _InstalledPluginsTab(
                  plugins: state.filteredInstalled,
                  isHotReloading: state.isHotReloading,
                  onRefresh: () =>
                      ref.read(pluginPageProvider.notifier).refresh(),
                  onToggle: (id, enabled) => ref
                      .read(pluginPageProvider.notifier)
                      .togglePlugin(id, enabled),
                  onUninstall: (id) => _confirmUninstall(context, id),
                  onHotReload: (id) => _hotReloadPlugin(id),
                  onDetails: (plugin) => _showPluginDetails(context, plugin),
                  onConfigure: (plugin) =>
                      _showPluginConfig(context, plugin),
                ),
                _MarketplaceTab(
                  plugins: state.filteredMarketplace,
                  onRefresh: () =>
                      ref.read(pluginPageProvider.notifier).refresh(),
                ),
              ],
            ),
      floatingActionButton: state.currentTab == PluginTab.installed
          ? FloatingActionButton.extended(
              onPressed: () => _installFromFile(),
              icon: const Icon(Icons.add),
              label: const Text('安装插件'),
            )
          : null,
    );
  }

  void _handleGlobalAction(_GlobalAction action) {
    switch (action) {
      case _GlobalAction.installFromFile:
        _installFromFile();
      case _GlobalAction.refresh:
        ref.read(pluginPageProvider.notifier).refresh();
    }
  }

  /// 选择并安装 .tiger-plugin 文件。
  Future<void> _installFromFile() async {
    try {
      const platform = MethodChannel('com.tiger.mask/platform');
      final filePath = await platform.invokeMethod<String>('pickPluginFile');
      if (filePath != null && mounted) {
        final success = await ref
            .read(pluginPageProvider.notifier)
            .installFromFile(filePath);
        if (mounted) {
          ScaffoldMessenger.of(context).showSnackBar(
            SnackBar(
              content: Text(success ? '插件安装成功' : '插件安装失败'),
              backgroundColor:
                  success ? null : Theme.of(context).colorScheme.error,
            ),
          );
        }
      }
    } on PlatformException catch (e) {
      if (mounted) {
        ScaffoldMessenger.of(context).showSnackBar(
          SnackBar(
            content: Text('选择文件失败: ${e.message}'),
            backgroundColor: Theme.of(context).colorScheme.error,
          ),
        );
      }
    }
  }

  /// 确认并卸载插件。
  Future<void> _confirmUninstall(BuildContext context, String pluginId) async {
    final plugin = ref
        .read(pluginPageProvider)
        .installedPlugins
        .where((p) => p.id == pluginId)
        .firstOrNull;

    if (plugin == null) return;

    final confirmed = await showDialog<bool>(
      context: context,
      builder: (ctx) => AlertDialog(
        icon: const Icon(Icons.warning_amber_rounded),
        title: const Text('卸载插件'),
        content: Text(
          '确定要卸载 "${plugin.name}" 吗？\n\n'
          '此操作将终止插件实例、释放所有资源并注销所有 Hook 处理器。',
        ),
        actions: [
          TextButton(
            onPressed: () => Navigator.of(ctx).pop(false),
            child: const Text('取消'),
          ),
          FilledButton(
            onPressed: () => Navigator.of(ctx).pop(true),
            style: FilledButton.styleFrom(
              backgroundColor: Theme.of(ctx).colorScheme.error,
            ),
            child: const Text('卸载'),
          ),
        ],
      ),
    );

    if (confirmed == true && mounted) {
      final success =
          await ref.read(pluginPageProvider.notifier).uninstallPlugin(pluginId);
      if (mounted) {
        ScaffoldMessenger.of(context).showSnackBar(
          SnackBar(
            content: Text(
              success ? '"${plugin.name}" 已卸载' : '卸载 "${plugin.name}" 失败',
            ),
          ),
        );
      }
    }
  }

  /// 热重载插件（开发用）。
  Future<void> _hotReloadPlugin(String pluginId) async {
    try {
      const platform = MethodChannel('com.tiger.mask/platform');
      final newPath = await platform.invokeMethod<String>('pickPluginFile');
      if (newPath != null && mounted) {
        final success = await ref
            .read(pluginPageProvider.notifier)
            .hotReloadPlugin(pluginId, newPath);
        if (mounted) {
          ScaffoldMessenger.of(context).showSnackBar(
            SnackBar(
              content: Text(success ? '插件热重载成功（原子替换）' : '热重载失败'),
              backgroundColor:
                  success ? null : Theme.of(context).colorScheme.error,
            ),
          );
        }
      }
    } on PlatformException catch (e) {
      if (mounted) {
        ScaffoldMessenger.of(context).showSnackBar(
          SnackBar(
            content: Text('热重载失败: ${e.message}'),
            backgroundColor: Theme.of(context).colorScheme.error,
          ),
        );
      }
    }
  }

  /// 显示插件详情底部弹窗。
  void _showPluginDetails(BuildContext context, PluginInfo plugin) {
    showModalBottomSheet(
      context: context,
      isScrollControlled: true,
      useSafeArea: true,
      builder: (ctx) => _PluginDetailsSheet(plugin: plugin),
    );
  }

  /// 显示插件配置面板。
  void _showPluginConfig(BuildContext context, PluginInfo plugin) {
    if (plugin.configEntries.isEmpty) {
      ScaffoldMessenger.of(context).showSnackBar(
        const SnackBar(content: Text('此插件无可配置项')),
      );
      return;
    }
    showModalBottomSheet(
      context: context,
      isScrollControlled: true,
      useSafeArea: true,
      builder: (ctx) => _PluginConfigSheet(
        plugin: plugin,
        onConfigChanged: (key, value) {
          ref
              .read(pluginPageProvider.notifier)
              .updatePluginConfig(plugin.id, key, value);
        },
      ),
    );
  }
}

// ─────────────────────────────────────────────────────────────────────────────
// Enums
// ─────────────────────────────────────────────────────────────────────────────

enum _GlobalAction { installFromFile, refresh }


// ─────────────────────────────────────────────────────────────────────────────
// Installed Plugins Tab
// ─────────────────────────────────────────────────────────────────────────────

/// 已安装插件列表，含启用/禁用开关、签名状态徽章和操作按钮。
class _InstalledPluginsTab extends StatelessWidget {
  const _InstalledPluginsTab({
    required this.plugins,
    required this.isHotReloading,
    required this.onRefresh,
    required this.onToggle,
    required this.onUninstall,
    required this.onHotReload,
    required this.onDetails,
    required this.onConfigure,
  });

  final List<PluginInfo> plugins;
  final bool isHotReloading;
  final Future<void> Function() onRefresh;
  final Future<bool> Function(String id, bool enabled) onToggle;
  final void Function(String id) onUninstall;
  final void Function(String id) onHotReload;
  final void Function(PluginInfo plugin) onDetails;
  final void Function(PluginInfo plugin) onConfigure;

  @override
  Widget build(BuildContext context) {
    if (plugins.isEmpty) {
      return const _EmptyState(
        message: '暂无已安装插件',
        subtitle: '从 .tiger-plugin 文件安装\n或浏览插件市场',
        icon: Icons.extension_off_outlined,
      );
    }

    return RefreshIndicator(
      onRefresh: onRefresh,
      child: ListView.builder(
        padding: const EdgeInsets.only(
          left: 16,
          right: 16,
          top: 8,
          bottom: 88, // FAB clearance
        ),
        itemCount: plugins.length,
        itemBuilder: (context, index) {
          final plugin = plugins[index];
          return _PluginListTile(
            plugin: plugin,
            isHotReloading: isHotReloading,
            onToggle: (enabled) => onToggle(plugin.id, enabled),
            onUninstall: () => onUninstall(plugin.id),
            onHotReload: () => onHotReload(plugin.id),
            onTap: () => onDetails(plugin),
            onConfigure: () => onConfigure(plugin),
          );
        },
      ),
    );
  }
}

/// 单个插件列表项，含启用/禁用开关、签名验证状态和操作菜单。
class _PluginListTile extends StatelessWidget {
  const _PluginListTile({
    required this.plugin,
    required this.isHotReloading,
    required this.onToggle,
    required this.onUninstall,
    required this.onHotReload,
    required this.onTap,
    required this.onConfigure,
  });

  final PluginInfo plugin;
  final bool isHotReloading;
  final void Function(bool enabled) onToggle;
  final VoidCallback onUninstall;
  final VoidCallback onHotReload;
  final VoidCallback onTap;
  final VoidCallback onConfigure;

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    final colorScheme = theme.colorScheme;

    return Padding(
      padding: const EdgeInsets.symmetric(vertical: 4),
      child: Card(
        color: plugin.isEnabled
            ? null
            : colorScheme.surfaceContainerHighest.withOpacity(0.5),
        child: InkWell(
          onTap: onTap,
          borderRadius: BorderRadius.circular(12),
          child: Padding(
            padding:
                const EdgeInsets.symmetric(horizontal: 16, vertical: 12),
            child: Column(
              crossAxisAlignment: CrossAxisAlignment.start,
              children: [
                // 头部行：图标、名称、版本、签名状态、开关
                Row(
                  children: [
                    _PluginIcon(
                      name: plugin.name,
                      isEnabled: plugin.isEnabled,
                    ),
                    const SizedBox(width: 12),
                    Expanded(
                      child: Column(
                        crossAxisAlignment: CrossAxisAlignment.start,
                        children: [
                          Row(
                            children: [
                              Flexible(
                                child: Text(
                                  plugin.name,
                                  style:
                                      theme.textTheme.titleSmall?.copyWith(
                                    fontWeight: FontWeight.w600,
                                    color: plugin.isEnabled
                                        ? null
                                        : colorScheme.onSurfaceVariant,
                                  ),
                                  maxLines: 1,
                                  overflow: TextOverflow.ellipsis,
                                ),
                              ),
                              const SizedBox(width: 6),
                              _VersionBadge(version: plugin.version),
                              const SizedBox(width: 6),
                              _SignatureStatusBadge(
                                status: plugin.signatureStatus,
                              ),
                            ],
                          ),
                          const SizedBox(height: 2),
                          Text(
                            plugin.author,
                            style: theme.textTheme.bodySmall?.copyWith(
                              color: colorScheme.onSurfaceVariant,
                            ),
                          ),
                        ],
                      ),
                    ),
                    // 启用/禁用开关
                    Switch.adaptive(
                      value: plugin.isEnabled,
                      onChanged: (value) => onToggle(value),
                      activeColor: colorScheme.primary,
                    ),
                  ],
                ),

                const SizedBox(height: 8),

                // 描述
                Text(
                  plugin.description,
                  style: theme.textTheme.bodySmall?.copyWith(
                    color: colorScheme.onSurfaceVariant,
                  ),
                  maxLines: 2,
                  overflow: TextOverflow.ellipsis,
                ),

                const SizedBox(height: 8),

                // 能力标签和操作按钮
                Row(
                  children: [
                    Expanded(
                      child: Wrap(
                        spacing: 4,
                        runSpacing: 4,
                        children: plugin.capabilities
                            .take(2)
                            .map((cap) => _CapabilityChip(label: cap))
                            .toList(),
                      ),
                    ),
                    // 大小
                    Text(
                      plugin.formattedSize,
                      style: theme.textTheme.labelSmall?.copyWith(
                        color: colorScheme.onSurfaceVariant,
                      ),
                    ),
                    const SizedBox(width: 4),
                    // 配置按钮
                    if (plugin.configEntries.isNotEmpty)
                      Tooltip(
                        message: '配置',
                        child: InkWell(
                          onTap: onConfigure,
                          borderRadius: BorderRadius.circular(16),
                          child: Padding(
                            padding: const EdgeInsets.all(4),
                            child: Icon(
                              Icons.settings_outlined,
                              size: 20,
                              color: colorScheme.primary,
                            ),
                          ),
                        ),
                      ),
                    // 热重载按钮
                    Tooltip(
                      message: '热重载 (开发)',
                      child: isHotReloading
                          ? const SizedBox(
                              width: 20,
                              height: 20,
                              child: CircularProgressIndicator(
                                  strokeWidth: 2),
                            )
                          : InkWell(
                              onTap: onHotReload,
                              borderRadius: BorderRadius.circular(16),
                              child: Padding(
                                padding: const EdgeInsets.all(4),
                                child: Icon(
                                  Icons.refresh,
                                  size: 20,
                                  color: colorScheme.tertiary,
                                ),
                              ),
                            ),
                    ),
                    // 卸载按钮
                    Tooltip(
                      message: '卸载',
                      child: InkWell(
                        onTap: onUninstall,
                        borderRadius: BorderRadius.circular(16),
                        child: Padding(
                          padding: const EdgeInsets.all(4),
                          child: Icon(
                            Icons.delete_outline,
                            size: 20,
                            color: colorScheme.error,
                          ),
                        ),
                      ),
                    ),
                  ],
                ),
              ],
            ),
          ),
        ),
      ),
    );
  }
}


// ─────────────────────────────────────────────────────────────────────────────
// Marketplace Tab
// ─────────────────────────────────────────────────────────────────────────────

/// 插件市场浏览标签页。
class _MarketplaceTab extends StatelessWidget {
  const _MarketplaceTab({
    required this.plugins,
    required this.onRefresh,
  });

  final List<MarketplacePlugin> plugins;
  final Future<void> Function() onRefresh;

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    final colorScheme = theme.colorScheme;

    return Column(
      children: [
        // 市场提示横幅
        Container(
          width: double.infinity,
          padding: const EdgeInsets.symmetric(horizontal: 16, vertical: 12),
          decoration: BoxDecoration(
            color: colorScheme.tertiaryContainer.withOpacity(0.3),
            border: Border(
              bottom: BorderSide(color: colorScheme.outlineVariant),
            ),
          ),
          child: Row(
            children: [
              Icon(
                Icons.info_outline,
                size: 18,
                color: colorScheme.tertiary,
              ),
              const SizedBox(width: 8),
              Expanded(
                child: Text(
                  '插件市场 — 远程目录即将上线',
                  style: theme.textTheme.bodySmall?.copyWith(
                    color: colorScheme.onTertiaryContainer,
                  ),
                ),
              ),
            ],
          ),
        ),

        // 插件列表
        Expanded(
          child: plugins.isEmpty
              ? const _EmptyState(
                  message: '市场暂无插件',
                  subtitle: '远程插件目录将在后续版本中提供',
                  icon: Icons.store_outlined,
                )
              : RefreshIndicator(
                  onRefresh: onRefresh,
                  child: ListView.builder(
                    padding: const EdgeInsets.all(16),
                    itemCount: plugins.length,
                    itemBuilder: (context, index) {
                      final plugin = plugins[index];
                      return _MarketplacePluginCard(plugin: plugin);
                    },
                  ),
                ),
        ),
      ],
    );
  }
}

/// 市场插件卡片。
class _MarketplacePluginCard extends StatelessWidget {
  const _MarketplacePluginCard({required this.plugin});

  final MarketplacePlugin plugin;

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    final colorScheme = theme.colorScheme;

    return Padding(
      padding: const EdgeInsets.only(bottom: 12),
      child: Card(
        child: Padding(
          padding: const EdgeInsets.all(16),
          child: Column(
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              // 头部：图标、名称、版本、评分
              Row(
                children: [
                  _PluginIcon(name: plugin.name, isEnabled: true),
                  const SizedBox(width: 12),
                  Expanded(
                    child: Column(
                      crossAxisAlignment: CrossAxisAlignment.start,
                      children: [
                        Text(
                          plugin.name,
                          style: theme.textTheme.titleSmall?.copyWith(
                            fontWeight: FontWeight.w600,
                          ),
                        ),
                        const SizedBox(height: 2),
                        Text(
                          '${plugin.author} • v${plugin.version}',
                          style: theme.textTheme.bodySmall?.copyWith(
                            color: colorScheme.onSurfaceVariant,
                          ),
                        ),
                      ],
                    ),
                  ),
                  // 评分
                  Column(
                    crossAxisAlignment: CrossAxisAlignment.end,
                    children: [
                      Row(
                        mainAxisSize: MainAxisSize.min,
                        children: [
                          Icon(Icons.star,
                              size: 14, color: Colors.amber.shade700),
                          const SizedBox(width: 2),
                          Text(
                            plugin.rating.toStringAsFixed(1),
                            style: theme.textTheme.labelMedium?.copyWith(
                              fontWeight: FontWeight.w600,
                            ),
                          ),
                        ],
                      ),
                      const SizedBox(height: 2),
                      Text(
                        '${_formatDownloads(plugin.downloads)} 次下载',
                        style: theme.textTheme.labelSmall?.copyWith(
                          color: colorScheme.onSurfaceVariant,
                        ),
                      ),
                    ],
                  ),
                ],
              ),

              const SizedBox(height: 8),

              // 描述
              Text(
                plugin.description,
                style: theme.textTheme.bodySmall?.copyWith(
                  color: colorScheme.onSurfaceVariant,
                ),
                maxLines: 2,
                overflow: TextOverflow.ellipsis,
              ),

              const SizedBox(height: 12),

              // 能力标签和安装按钮
              Row(
                children: [
                  Expanded(
                    child: Wrap(
                      spacing: 4,
                      runSpacing: 4,
                      children: plugin.capabilities
                          .take(3)
                          .map((cap) => _CapabilityChip(label: cap))
                          .toList(),
                    ),
                  ),
                  Text(
                    plugin.formattedSize,
                    style: theme.textTheme.labelSmall?.copyWith(
                      color: colorScheme.onSurfaceVariant,
                    ),
                  ),
                  const SizedBox(width: 12),
                  plugin.isInstalled
                      ? const OutlinedButton(
                          onPressed: null,
                          child: Text('已安装'),
                        )
                      : FilledButton.tonal(
                          onPressed: () {
                            ScaffoldMessenger.of(context).showSnackBar(
                              const SnackBar(
                                content: Text(
                                  '远程安装即将上线，请先使用"从文件安装"。',
                                ),
                              ),
                            );
                          },
                          child: const Text('安装'),
                        ),
                ],
              ),
            ],
          ),
        ),
      ),
    );
  }

  String _formatDownloads(int count) {
    if (count >= 10000) {
      return '${(count / 10000).toStringAsFixed(1)}万';
    }
    if (count >= 1000) {
      return '${(count / 1000).toStringAsFixed(1)}K';
    }
    return count.toString();
  }
}


// ─────────────────────────────────────────────────────────────────────────────
// Plugin Details Sheet
// ─────────────────────────────────────────────────────────────────────────────

/// 插件详情底部弹窗 — 显示完整信息、权限、签名验证详情。
class _PluginDetailsSheet extends StatelessWidget {
  const _PluginDetailsSheet({required this.plugin});

  final PluginInfo plugin;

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
        return Container(
          decoration: BoxDecoration(
            color: colorScheme.surface,
            borderRadius:
                const BorderRadius.vertical(top: Radius.circular(20)),
          ),
          child: ListView(
            controller: scrollController,
            padding: const EdgeInsets.all(24),
            children: [
              // 拖拽指示器
              Center(
                child: Container(
                  width: 40,
                  height: 4,
                  decoration: BoxDecoration(
                    color: colorScheme.onSurfaceVariant.withOpacity(0.4),
                    borderRadius: BorderRadius.circular(2),
                  ),
                ),
              ),
              const SizedBox(height: 20),

              // 插件头部
              Row(
                children: [
                  _PluginIcon(
                    name: plugin.name,
                    isEnabled: plugin.isEnabled,
                    size: 48,
                  ),
                  const SizedBox(width: 16),
                  Expanded(
                    child: Column(
                      crossAxisAlignment: CrossAxisAlignment.start,
                      children: [
                        Text(
                          plugin.name,
                          style: theme.textTheme.titleLarge?.copyWith(
                            fontWeight: FontWeight.w600,
                          ),
                        ),
                        const SizedBox(height: 4),
                        Text(
                          '${plugin.author} • v${plugin.version}',
                          style: theme.textTheme.bodyMedium?.copyWith(
                            color: colorScheme.onSurfaceVariant,
                          ),
                        ),
                      ],
                    ),
                  ),
                ],
              ),

              const SizedBox(height: 16),

              // Ed25519 签名验证状态卡片
              _SignatureDetailCard(
                status: plugin.signatureStatus,
                fingerprint: plugin.signatureFingerprint,
              ),

              const SizedBox(height: 16),

              // 描述
              Text(
                plugin.description,
                style: theme.textTheme.bodyMedium,
              ),

              const SizedBox(height: 20),

              // 信息网格
              _InfoSection(
                title: '基本信息',
                entries: [
                  _InfoEntry('插件 ID', plugin.id),
                  _InfoEntry('大小', plugin.formattedSize),
                  _InfoEntry(
                    '安装时间',
                    plugin.installedAt != null
                        ? _formatDate(plugin.installedAt!)
                        : '未知',
                  ),
                  _InfoEntry(
                    '最低 Tiger 版本',
                    plugin.minTigerVersion ?? '无要求',
                  ),
                  _InfoEntry(
                    '状态',
                    plugin.isEnabled ? '已启用' : '已禁用',
                  ),
                ],
              ),

              const SizedBox(height: 16),

              // 能力
              _InfoSection(
                title: '能力声明',
                child: Wrap(
                  spacing: 6,
                  runSpacing: 6,
                  children: plugin.capabilities
                      .map((cap) => _CapabilityChip(label: cap))
                      .toList(),
                ),
              ),

              const SizedBox(height: 16),

              // 权限
              _InfoSection(
                title: '权限要求',
                child: plugin.permissions.isEmpty
                    ? Text(
                        '无额外权限',
                        style: theme.textTheme.bodySmall?.copyWith(
                          color: colorScheme.onSurfaceVariant,
                        ),
                      )
                    : Column(
                        crossAxisAlignment: CrossAxisAlignment.start,
                        children: plugin.permissions
                            .map((perm) => Padding(
                                  padding:
                                      const EdgeInsets.symmetric(vertical: 2),
                                  child: Row(
                                    children: [
                                      Icon(
                                        Icons.security,
                                        size: 14,
                                        color: colorScheme.tertiary,
                                      ),
                                      const SizedBox(width: 8),
                                      Text(
                                        perm,
                                        style: theme.textTheme.bodySmall,
                                      ),
                                    ],
                                  ),
                                ))
                            .toList(),
                      ),
              ),

              const SizedBox(height: 16),

              // 配置项预览
              if (plugin.configEntries.isNotEmpty) ...[
                _InfoSection(
                  title: '配置项 (${plugin.configEntries.length})',
                  child: Column(
                    crossAxisAlignment: CrossAxisAlignment.start,
                    children: plugin.configEntries
                        .map((entry) => Padding(
                              padding:
                                  const EdgeInsets.symmetric(vertical: 4),
                              child: Row(
                                children: [
                                  Icon(
                                    Icons.tune,
                                    size: 14,
                                    color: colorScheme.primary,
                                  ),
                                  const SizedBox(width: 8),
                                  Expanded(
                                    child: Text(
                                      '${entry.label}: ${entry.value ?? entry.defaultValue ?? "—"}',
                                      style: theme.textTheme.bodySmall,
                                    ),
                                  ),
                                ],
                              ),
                            ))
                        .toList(),
                  ),
                ),
              ],
            ],
          ),
        );
      },
    );
  }

  String _formatDate(DateTime date) {
    return '${date.year}-${date.month.toString().padLeft(2, '0')}-${date.day.toString().padLeft(2, '0')}';
  }
}


// ─────────────────────────────────────────────────────────────────────────────
// Plugin Configuration Sheet
// ─────────────────────────────────────────────────────────────────────────────

/// 插件配置面板 — 每个插件的可配置参数编辑界面。
class _PluginConfigSheet extends StatefulWidget {
  const _PluginConfigSheet({
    required this.plugin,
    required this.onConfigChanged,
  });

  final PluginInfo plugin;
  final void Function(String key, dynamic value) onConfigChanged;

  @override
  State<_PluginConfigSheet> createState() => _PluginConfigSheetState();
}

class _PluginConfigSheetState extends State<_PluginConfigSheet> {
  late final Map<String, dynamic> _localValues;

  @override
  void initState() {
    super.initState();
    _localValues = {
      for (final entry in widget.plugin.configEntries)
        entry.key: entry.value ?? entry.defaultValue,
    };
  }

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    final colorScheme = theme.colorScheme;

    return DraggableScrollableSheet(
      initialChildSize: 0.6,
      minChildSize: 0.3,
      maxChildSize: 0.9,
      expand: false,
      builder: (context, scrollController) {
        return Container(
          decoration: BoxDecoration(
            color: colorScheme.surface,
            borderRadius:
                const BorderRadius.vertical(top: Radius.circular(20)),
          ),
          child: ListView(
            controller: scrollController,
            padding: const EdgeInsets.all(24),
            children: [
              // 拖拽指示器
              Center(
                child: Container(
                  width: 40,
                  height: 4,
                  decoration: BoxDecoration(
                    color: colorScheme.onSurfaceVariant.withOpacity(0.4),
                    borderRadius: BorderRadius.circular(2),
                  ),
                ),
              ),
              const SizedBox(height: 20),

              // 标题
              Row(
                children: [
                  Icon(Icons.tune, color: colorScheme.primary),
                  const SizedBox(width: 12),
                  Expanded(
                    child: Text(
                      '${widget.plugin.name} — 配置',
                      style: theme.textTheme.titleMedium?.copyWith(
                        fontWeight: FontWeight.w600,
                      ),
                    ),
                  ),
                  // 重置按钮
                  TextButton.icon(
                    onPressed: _resetToDefaults,
                    icon: const Icon(Icons.restore, size: 18),
                    label: const Text('重置'),
                  ),
                ],
              ),

              const SizedBox(height: 16),
              const Divider(),
              const SizedBox(height: 8),

              // 配置项列表
              ...widget.plugin.configEntries.map((entry) {
                return Padding(
                  padding: const EdgeInsets.symmetric(vertical: 8),
                  child: _buildConfigWidget(entry, theme, colorScheme),
                );
              }),

              const SizedBox(height: 24),

              // 保存按钮
              FilledButton.icon(
                onPressed: _saveConfig,
                icon: const Icon(Icons.save_outlined),
                label: const Text('保存配置'),
              ),
            ],
          ),
        );
      },
    );
  }

  Widget _buildConfigWidget(
    PluginConfigEntry entry,
    ThemeData theme,
    ColorScheme colorScheme,
  ) {
    switch (entry.type) {
      case PluginConfigType.boolean:
        return SwitchListTile(
          title: Text(entry.label),
          subtitle: entry.description != null
              ? Text(
                  entry.description!,
                  style: theme.textTheme.bodySmall?.copyWith(
                    color: colorScheme.onSurfaceVariant,
                  ),
                )
              : null,
          value: _localValues[entry.key] as bool? ?? false,
          onChanged: (value) {
            setState(() => _localValues[entry.key] = value);
          },
          contentPadding: EdgeInsets.zero,
        );

      case PluginConfigType.select:
        return Column(
          crossAxisAlignment: CrossAxisAlignment.start,
          children: [
            Text(entry.label, style: theme.textTheme.bodyMedium),
            if (entry.description != null)
              Padding(
                padding: const EdgeInsets.only(top: 2, bottom: 8),
                child: Text(
                  entry.description!,
                  style: theme.textTheme.bodySmall?.copyWith(
                    color: colorScheme.onSurfaceVariant,
                  ),
                ),
              ),
            const SizedBox(height: 4),
            DropdownButtonFormField<String>(
              value: _localValues[entry.key] as String?,
              decoration: InputDecoration(
                border: const OutlineInputBorder(),
                contentPadding: const EdgeInsets.symmetric(
                    horizontal: 12, vertical: 8),
                isDense: true,
                filled: true,
                fillColor: colorScheme.surfaceContainerHighest,
              ),
              items: (entry.options ?? [])
                  .map((opt) => DropdownMenuItem(
                        value: opt,
                        child: Text(opt),
                      ))
                  .toList(),
              onChanged: (value) {
                if (value != null) {
                  setState(() => _localValues[entry.key] = value);
                }
              },
            ),
          ],
        );

      case PluginConfigType.number:
        return Column(
          crossAxisAlignment: CrossAxisAlignment.start,
          children: [
            Text(entry.label, style: theme.textTheme.bodyMedium),
            if (entry.description != null)
              Padding(
                padding: const EdgeInsets.only(top: 2, bottom: 8),
                child: Text(
                  entry.description!,
                  style: theme.textTheme.bodySmall?.copyWith(
                    color: colorScheme.onSurfaceVariant,
                  ),
                ),
              ),
            const SizedBox(height: 4),
            TextFormField(
              initialValue: _localValues[entry.key]?.toString() ?? '',
              keyboardType: TextInputType.number,
              inputFormatters: [FilteringTextInputFormatter.digitsOnly],
              decoration: InputDecoration(
                border: const OutlineInputBorder(),
                contentPadding: const EdgeInsets.symmetric(
                    horizontal: 12, vertical: 8),
                isDense: true,
                filled: true,
                fillColor: colorScheme.surfaceContainerHighest,
                hintText: '默认: ${entry.defaultValue ?? "—"}',
              ),
              onChanged: (value) {
                final parsed = int.tryParse(value);
                if (parsed != null) {
                  _localValues[entry.key] = parsed;
                }
              },
            ),
          ],
        );

      case PluginConfigType.string:
        return Column(
          crossAxisAlignment: CrossAxisAlignment.start,
          children: [
            Text(entry.label, style: theme.textTheme.bodyMedium),
            if (entry.description != null)
              Padding(
                padding: const EdgeInsets.only(top: 2, bottom: 8),
                child: Text(
                  entry.description!,
                  style: theme.textTheme.bodySmall?.copyWith(
                    color: colorScheme.onSurfaceVariant,
                  ),
                ),
              ),
            const SizedBox(height: 4),
            TextFormField(
              initialValue: _localValues[entry.key]?.toString() ?? '',
              decoration: InputDecoration(
                border: const OutlineInputBorder(),
                contentPadding: const EdgeInsets.symmetric(
                    horizontal: 12, vertical: 8),
                isDense: true,
                filled: true,
                fillColor: colorScheme.surfaceContainerHighest,
                hintText: '默认: ${entry.defaultValue ?? "—"}',
              ),
              onChanged: (value) {
                _localValues[entry.key] = value;
              },
            ),
          ],
        );
    }
  }

  void _resetToDefaults() {
    setState(() {
      for (final entry in widget.plugin.configEntries) {
        _localValues[entry.key] = entry.defaultValue;
      }
    });
    ScaffoldMessenger.of(context).showSnackBar(
      const SnackBar(content: Text('已重置为默认值')),
    );
  }

  void _saveConfig() {
    for (final entry in _localValues.entries) {
      widget.onConfigChanged(entry.key, entry.value);
    }
    Navigator.of(context).pop();
    ScaffoldMessenger.of(context).showSnackBar(
      const SnackBar(content: Text('配置已保存')),
    );
  }
}


// ─────────────────────────────────────────────────────────────────────────────
// Signature Verification Widgets
// ─────────────────────────────────────────────────────────────────────────────

/// Ed25519 签名验证状态徽章（紧凑版，用于列表项）。
class _SignatureStatusBadge extends StatelessWidget {
  const _SignatureStatusBadge({required this.status});

  final PluginSignatureStatus status;

  @override
  Widget build(BuildContext context) {
    final (icon, color, label) = switch (status) {
      PluginSignatureStatus.verified => (
          Icons.verified,
          Colors.green.shade700,
          '已验证',
        ),
      PluginSignatureStatus.unverified => (
          Icons.help_outline,
          Colors.orange.shade700,
          '未验证',
        ),
      PluginSignatureStatus.invalid => (
          Icons.dangerous_outlined,
          Colors.red.shade700,
          '无效签名',
        ),
    };

    return Tooltip(
      message: 'Ed25519 签名: $label',
      child: Container(
        padding: const EdgeInsets.symmetric(horizontal: 5, vertical: 1),
        decoration: BoxDecoration(
          color: color.withOpacity(0.12),
          borderRadius: BorderRadius.circular(4),
          border: Border.all(color: color.withOpacity(0.3)),
        ),
        child: Row(
          mainAxisSize: MainAxisSize.min,
          children: [
            Icon(icon, size: 12, color: color),
            const SizedBox(width: 3),
            Text(
              label,
              style: TextStyle(
                fontSize: 9,
                fontWeight: FontWeight.w600,
                color: color,
              ),
            ),
          ],
        ),
      ),
    );
  }
}

/// Ed25519 签名验证详情卡片（用于详情弹窗）。
class _SignatureDetailCard extends StatelessWidget {
  const _SignatureDetailCard({
    required this.status,
    this.fingerprint,
  });

  final PluginSignatureStatus status;
  final String? fingerprint;

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    final colorScheme = theme.colorScheme;

    final (icon, bgColor, fgColor, title, subtitle) = switch (status) {
      PluginSignatureStatus.verified => (
          Icons.verified_user,
          Colors.green.shade50,
          Colors.green.shade700,
          'Ed25519 签名已验证',
          fingerprint != null
              ? '公钥指纹: $fingerprint'
              : '签名验证通过，插件来源可信',
        ),
      PluginSignatureStatus.unverified => (
          Icons.help_outline,
          Colors.orange.shade50,
          Colors.orange.shade700,
          'Ed25519 签名未验证',
          '此插件未包含签名或签名无法校验，请谨慎使用',
        ),
      PluginSignatureStatus.invalid => (
          Icons.gpp_bad,
          Colors.red.shade50,
          Colors.red.shade700,
          'Ed25519 签名无效',
          '签名校验失败！插件可能已被篡改，强烈建议卸载',
        ),
    };

    return Container(
      padding: const EdgeInsets.all(12),
      decoration: BoxDecoration(
        color: bgColor,
        borderRadius: BorderRadius.circular(12),
        border: Border.all(color: fgColor.withOpacity(0.3)),
      ),
      child: Row(
        children: [
          Icon(icon, color: fgColor, size: 28),
          const SizedBox(width: 12),
          Expanded(
            child: Column(
              crossAxisAlignment: CrossAxisAlignment.start,
              children: [
                Text(
                  title,
                  style: theme.textTheme.titleSmall?.copyWith(
                    color: fgColor,
                    fontWeight: FontWeight.w600,
                  ),
                ),
                const SizedBox(height: 2),
                Text(
                  subtitle,
                  style: theme.textTheme.bodySmall?.copyWith(
                    color: fgColor.withOpacity(0.8),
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


// ─────────────────────────────────────────────────────────────────────────────
// Shared Helper Widgets
// ─────────────────────────────────────────────────────────────────────────────

/// 搜索输入框。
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
        hintText: '搜索插件名称、作者...',
        border: InputBorder.none,
      ),
      onChanged: onChanged,
    );
  }
}

/// 插件图标（基于名称首字母生成颜色）。
class _PluginIcon extends StatelessWidget {
  const _PluginIcon({
    required this.name,
    required this.isEnabled,
    this.size = 36,
  });

  final String name;
  final bool isEnabled;
  final double size;

  @override
  Widget build(BuildContext context) {
    final colorScheme = Theme.of(context).colorScheme;
    final hash = name.hashCode;
    final hue = (hash % 360).abs().toDouble();
    final bgColor = isEnabled
        ? HSLColor.fromAHSL(1.0, hue, 0.5, 0.85).toColor()
        : colorScheme.surfaceContainerHighest;
    final fgColor = isEnabled
        ? HSLColor.fromAHSL(1.0, hue, 0.7, 0.35).toColor()
        : colorScheme.onSurfaceVariant;

    return Container(
      width: size,
      height: size,
      decoration: BoxDecoration(
        color: bgColor,
        borderRadius: BorderRadius.circular(size * 0.25),
      ),
      alignment: Alignment.center,
      child: Text(
        name.isNotEmpty ? name[0].toUpperCase() : '?',
        style: TextStyle(
          fontSize: size * 0.45,
          fontWeight: FontWeight.w700,
          color: fgColor,
        ),
      ),
    );
  }
}

/// 能力标签芯片。
class _CapabilityChip extends StatelessWidget {
  const _CapabilityChip({required this.label});

  final String label;

  @override
  Widget build(BuildContext context) {
    final colorScheme = Theme.of(context).colorScheme;
    return Container(
      padding: const EdgeInsets.symmetric(horizontal: 6, vertical: 2),
      decoration: BoxDecoration(
        color: colorScheme.primaryContainer.withOpacity(0.5),
        borderRadius: BorderRadius.circular(4),
      ),
      child: Text(
        label,
        style: TextStyle(
          fontSize: 10,
          color: colorScheme.onPrimaryContainer,
          fontWeight: FontWeight.w500,
        ),
      ),
    );
  }
}

/// 版本号徽章。
class _VersionBadge extends StatelessWidget {
  const _VersionBadge({required this.version});

  final String version;

  @override
  Widget build(BuildContext context) {
    final colorScheme = Theme.of(context).colorScheme;
    return Container(
      padding: const EdgeInsets.symmetric(horizontal: 6, vertical: 2),
      decoration: BoxDecoration(
        color: colorScheme.secondaryContainer,
        borderRadius: BorderRadius.circular(4),
      ),
      child: Text(
        'v$version',
        style: TextStyle(
          fontSize: 10,
          color: colorScheme.onSecondaryContainer,
        ),
      ),
    );
  }
}

/// 空状态占位组件。
class _EmptyState extends StatelessWidget {
  const _EmptyState({
    required this.message,
    required this.subtitle,
    required this.icon,
  });

  final String message;
  final String subtitle;
  final IconData icon;

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    final colorScheme = theme.colorScheme;

    return Center(
      child: Padding(
        padding: const EdgeInsets.all(48),
        child: Column(
          mainAxisSize: MainAxisSize.min,
          children: [
            Icon(
              icon,
              size: 64,
              color: colorScheme.onSurfaceVariant.withOpacity(0.4),
            ),
            const SizedBox(height: 16),
            Text(
              message,
              style: theme.textTheme.titleMedium?.copyWith(
                color: colorScheme.onSurfaceVariant,
              ),
            ),
            const SizedBox(height: 8),
            Text(
              subtitle,
              textAlign: TextAlign.center,
              style: theme.textTheme.bodySmall?.copyWith(
                color: colorScheme.onSurfaceVariant.withOpacity(0.7),
              ),
            ),
          ],
        ),
      ),
    );
  }
}

/// 信息区块（用于详情弹窗）。
class _InfoSection extends StatelessWidget {
  const _InfoSection({
    required this.title,
    this.entries,
    this.child,
  });

  final String title;
  final List<_InfoEntry>? entries;
  final Widget? child;

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    final colorScheme = theme.colorScheme;

    return Column(
      crossAxisAlignment: CrossAxisAlignment.start,
      children: [
        Text(
          title,
          style: theme.textTheme.titleSmall?.copyWith(
            fontWeight: FontWeight.w600,
            color: colorScheme.primary,
          ),
        ),
        const SizedBox(height: 8),
        if (entries != null)
          ...entries!.map((entry) => Padding(
                padding: const EdgeInsets.symmetric(vertical: 3),
                child: Row(
                  crossAxisAlignment: CrossAxisAlignment.start,
                  children: [
                    SizedBox(
                      width: 120,
                      child: Text(
                        entry.label,
                        style: theme.textTheme.bodySmall?.copyWith(
                          color: colorScheme.onSurfaceVariant,
                        ),
                      ),
                    ),
                    Expanded(
                      child: Text(
                        entry.value,
                        style: theme.textTheme.bodySmall?.copyWith(
                          fontWeight: FontWeight.w500,
                        ),
                      ),
                    ),
                  ],
                ),
              )),
        if (child != null) child!,
      ],
    );
  }
}

/// 信息条目（标签-值对）。
class _InfoEntry {
  const _InfoEntry(this.label, this.value);
  final String label;
  final String value;
}
