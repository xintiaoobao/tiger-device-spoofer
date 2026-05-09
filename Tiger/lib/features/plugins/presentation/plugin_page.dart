import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';

import '../providers/plugin_providers.dart';

/// Plugin Management Page — browse installed plugins, install/uninstall,
/// enable/disable, hot-reload for development, and marketplace browser.
///
/// Requirements: 8.1, 8.2, 8.5, 8.7
class PluginPage extends ConsumerStatefulWidget {
  const PluginPage({super.key});

  @override
  ConsumerState<PluginPage> createState() => _PluginPageState();
}

class _PluginPageState extends ConsumerState<PluginPage>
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
        final tab =
            _tabController.index == 0 ? PluginTab.installed : PluginTab.marketplace;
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

    // Listen for errors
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
            : const Text('Plugins'),
        actions: [
          IconButton(
            icon: Icon(_isSearchVisible ? Icons.close : Icons.search),
            tooltip: _isSearchVisible ? 'Close search' : 'Search plugins',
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
            tooltip: 'More actions',
            onSelected: (action) => _handleGlobalAction(action),
            itemBuilder: (context) => [
              const PopupMenuItem(
                value: _GlobalAction.installFromFile,
                child: ListTile(
                  leading: Icon(Icons.file_open_outlined),
                  title: Text('Install from file'),
                  contentPadding: EdgeInsets.zero,
                ),
              ),
              const PopupMenuItem(
                value: _GlobalAction.refresh,
                child: ListTile(
                  leading: Icon(Icons.refresh),
                  title: Text('Refresh'),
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
              text: 'Installed (${state.installedPlugins.length})',
            ),
            const Tab(
              icon: Icon(Icons.store_outlined),
              text: 'Marketplace',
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
              label: const Text('Install Plugin'),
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

  /// Pick and install a .tiger-plugin file.
  Future<void> _installFromFile() async {
    try {
      const platform = MethodChannel('com.tiger.mask/platform');
      final filePath = await platform.invokeMethod<String>(
        'pickPluginFile',
      );
      if (filePath != null && mounted) {
        final success = await ref
            .read(pluginPageProvider.notifier)
            .installFromFile(filePath);
        if (mounted) {
          ScaffoldMessenger.of(context).showSnackBar(
            SnackBar(
              content: Text(
                success
                    ? 'Plugin installed successfully'
                    : 'Plugin installation failed',
              ),
              backgroundColor: success ? null : Theme.of(context).colorScheme.error,
            ),
          );
        }
      }
    } on PlatformException catch (e) {
      if (mounted) {
        ScaffoldMessenger.of(context).showSnackBar(
          SnackBar(
            content: Text('Failed to pick file: ${e.message}'),
            backgroundColor: Theme.of(context).colorScheme.error,
          ),
        );
      }
    }
  }

  /// Confirm and uninstall a plugin.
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
        title: const Text('Uninstall Plugin'),
        content: Text(
          'Are you sure you want to uninstall "${plugin.name}"?\n\n'
          'This will terminate the plugin instance, release all resources, '
          'and unregister all Hook handlers.',
        ),
        actions: [
          TextButton(
            onPressed: () => Navigator.of(ctx).pop(false),
            child: const Text('Cancel'),
          ),
          FilledButton(
            onPressed: () => Navigator.of(ctx).pop(true),
            style: FilledButton.styleFrom(
              backgroundColor: Theme.of(ctx).colorScheme.error,
            ),
            child: const Text('Uninstall'),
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
              success
                  ? '"${plugin.name}" uninstalled'
                  : 'Failed to uninstall "${plugin.name}"',
            ),
          ),
        );
      }
    }
  }

  /// Hot-reload a plugin for development.
  Future<void> _hotReloadPlugin(String pluginId) async {
    try {
      const platform = MethodChannel('com.tiger.mask/platform');
      final newPath = await platform.invokeMethod<String>(
        'pickPluginFile',
      );
      if (newPath != null && mounted) {
        final success = await ref
            .read(pluginPageProvider.notifier)
            .hotReloadPlugin(pluginId, newPath);
        if (mounted) {
          ScaffoldMessenger.of(context).showSnackBar(
            SnackBar(
              content: Text(
                success
                    ? 'Plugin hot-reloaded successfully (atomic swap)'
                    : 'Hot-reload failed',
              ),
              backgroundColor: success ? null : Theme.of(context).colorScheme.error,
            ),
          );
        }
      }
    } on PlatformException catch (e) {
      if (mounted) {
        ScaffoldMessenger.of(context).showSnackBar(
          SnackBar(
            content: Text('Hot-reload failed: ${e.message}'),
            backgroundColor: Theme.of(context).colorScheme.error,
          ),
        );
      }
    }
  }

  /// Show plugin details in a bottom sheet.
  void _showPluginDetails(BuildContext context, PluginInfo plugin) {
    showModalBottomSheet(
      context: context,
      isScrollControlled: true,
      useSafeArea: true,
      builder: (ctx) => _PluginDetailsSheet(plugin: plugin),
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

/// Tab showing all installed plugins with enable/disable toggles and actions.
class _InstalledPluginsTab extends StatelessWidget {
  const _InstalledPluginsTab({
    required this.plugins,
    required this.isHotReloading,
    required this.onRefresh,
    required this.onToggle,
    required this.onUninstall,
    required this.onHotReload,
    required this.onDetails,
  });

  final List<PluginInfo> plugins;
  final bool isHotReloading;
  final Future<void> Function() onRefresh;
  final Future<bool> Function(String id, bool enabled) onToggle;
  final void Function(String id) onUninstall;
  final void Function(String id) onHotReload;
  final void Function(PluginInfo plugin) onDetails;

  @override
  Widget build(BuildContext context) {
    if (plugins.isEmpty) {
      return _EmptyPluginsState(
        message: 'No plugins installed',
        subtitle: 'Install plugins from .tiger-plugin files\nor browse the marketplace',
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
          );
        },
      ),
    );
  }
}

/// Individual plugin list tile with enable/disable toggle and action menu.
class _PluginListTile extends StatelessWidget {
  const _PluginListTile({
    required this.plugin,
    required this.isHotReloading,
    required this.onToggle,
    required this.onUninstall,
    required this.onHotReload,
    required this.onTap,
  });

  final PluginInfo plugin;
  final bool isHotReloading;
  final void Function(bool enabled) onToggle;
  final VoidCallback onUninstall;
  final VoidCallback onHotReload;
  final VoidCallback onTap;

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
            padding: const EdgeInsets.symmetric(horizontal: 16, vertical: 12),
            child: Column(
              crossAxisAlignment: CrossAxisAlignment.start,
              children: [
                // Header row: icon, name, version, toggle
                Row(
                  children: [
                    // Plugin icon
                    _PluginIcon(
                      name: plugin.name,
                      isEnabled: plugin.isEnabled,
                    ),
                    const SizedBox(width: 12),

                    // Name and version
                    Expanded(
                      child: Column(
                        crossAxisAlignment: CrossAxisAlignment.start,
                        children: [
                          Row(
                            children: [
                              Flexible(
                                child: Text(
                                  plugin.name,
                                  style: theme.textTheme.titleSmall?.copyWith(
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
                              Container(
                                padding: const EdgeInsets.symmetric(
                                    horizontal: 6, vertical: 2),
                                decoration: BoxDecoration(
                                  color: colorScheme.secondaryContainer,
                                  borderRadius: BorderRadius.circular(4),
                                ),
                                child: Text(
                                  'v${plugin.version}',
                                  style: theme.textTheme.labelSmall?.copyWith(
                                    color: colorScheme.onSecondaryContainer,
                                    fontSize: 10,
                                  ),
                                ),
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

                    // Enable/disable toggle
                    Switch.adaptive(
                      value: plugin.isEnabled,
                      onChanged: (value) => onToggle(value),
                      activeColor: colorScheme.primary,
                    ),
                  ],
                ),

                const SizedBox(height: 8),

                // Description
                Text(
                  plugin.description,
                  style: theme.textTheme.bodySmall?.copyWith(
                    color: colorScheme.onSurfaceVariant,
                  ),
                  maxLines: 2,
                  overflow: TextOverflow.ellipsis,
                ),

                const SizedBox(height: 8),

                // Capabilities chips and action buttons
                Row(
                  children: [
                    // Capability chips (show first 2)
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

                    // Size
                    Text(
                      plugin.formattedSize,
                      style: theme.textTheme.labelSmall?.copyWith(
                        color: colorScheme.onSurfaceVariant,
                      ),
                    ),

                    const SizedBox(width: 8),

                    // Hot-reload button (development)
                    Tooltip(
                      message: 'Hot-reload (dev)',
                      child: isHotReloading
                          ? const SizedBox(
                              width: 20,
                              height: 20,
                              child: CircularProgressIndicator(strokeWidth: 2),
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

                    // Uninstall button
                    Tooltip(
                      message: 'Uninstall',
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

/// Tab showing available plugins from the marketplace catalog.
/// Future: will fetch from remote catalog API.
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
        // Marketplace notice banner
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
                  'Plugin marketplace — remote catalog coming soon',
                  style: theme.textTheme.bodySmall?.copyWith(
                    color: colorScheme.onTertiaryContainer,
                  ),
                ),
              ),
            ],
          ),
        ),

        // Plugin list
        Expanded(
          child: plugins.isEmpty
              ? _EmptyPluginsState(
                  message: 'Marketplace is empty',
                  subtitle: 'Remote plugin catalog will be available in a future update',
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

/// Card for a marketplace plugin entry.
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
              // Header: icon, name, version, rating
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
                  // Rating
                  Column(
                    crossAxisAlignment: CrossAxisAlignment.end,
                    children: [
                      Row(
                        mainAxisSize: MainAxisSize.min,
                        children: [
                          Icon(Icons.star, size: 14, color: Colors.amber.shade700),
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
                        '${_formatDownloads(plugin.downloads)} downloads',
                        style: theme.textTheme.labelSmall?.copyWith(
                          color: colorScheme.onSurfaceVariant,
                        ),
                      ),
                    ],
                  ),
                ],
              ),

              const SizedBox(height: 8),

              // Description
              Text(
                plugin.description,
                style: theme.textTheme.bodySmall?.copyWith(
                  color: colorScheme.onSurfaceVariant,
                ),
                maxLines: 2,
                overflow: TextOverflow.ellipsis,
              ),

              const SizedBox(height: 12),

              // Capabilities and install button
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
                      ? OutlinedButton(
                          onPressed: null,
                          child: const Text('Installed'),
                        )
                      : FilledButton.tonal(
                          onPressed: () {
                            // Future: download and install from marketplace
                            ScaffoldMessenger.of(context).showSnackBar(
                              const SnackBar(
                                content: Text(
                                  'Remote install coming soon. '
                                  'Use "Install from file" for now.',
                                ),
                              ),
                            );
                          },
                          child: const Text('Install'),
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
    if (count >= 1000) {
      return '${(count / 1000).toStringAsFixed(1)}K';
    }
    return count.toString();
  }
}
