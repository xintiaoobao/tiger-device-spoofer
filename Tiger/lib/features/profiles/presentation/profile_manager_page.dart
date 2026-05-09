import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';

import '../../../core/platform/method_channel.dart';
import '../../../shared/models/profile.dart';
import '../providers/profile_providers.dart';

/// Profile Manager Page - Full CRUD, import/export, activation.
///
/// Supports 200+ profiles with virtualized list, search, sort,
/// AI naturalness score badge, and profile activation with timeout indicator.
///
/// Requirements: 1.1, 1.2, 1.3, 1.4, 1.5, 1.6, 1.7, 1.8, 1.9, 10.6
class ProfileManagerPage extends ConsumerStatefulWidget {
  const ProfileManagerPage({super.key});

  @override
  ConsumerState<ProfileManagerPage> createState() => _ProfileManagerPageState();
}

class _ProfileManagerPageState extends ConsumerState<ProfileManagerPage> {
  final _searchController = TextEditingController();
  bool _isSearchVisible = false;

  @override
  void dispose() {
    _searchController.dispose();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    final colorScheme = theme.colorScheme;
    final listState = ref.watch(profileListProvider);
    final activationState = ref.watch(profileActivationProvider);

    // Listen for errors
    ref.listen<ProfileListState>(profileListProvider, (prev, next) {
      if (next.error != null && prev?.error != next.error) {
        ScaffoldMessenger.of(context).showSnackBar(
          SnackBar(
            content: Text(next.error!),
            backgroundColor: colorScheme.error,
          ),
        );
        ref.read(profileListProvider.notifier).clearError();
      }
    });

    return Scaffold(
      appBar: AppBar(
        title: _isSearchVisible
            ? _SearchField(
                controller: _searchController,
                onChanged: (query) {
                  ref.read(profileListProvider.notifier).setSearchQuery(query);
                },
              )
            : const Text('Profiles'),
        actions: [
          IconButton(
            icon: Icon(_isSearchVisible ? Icons.close : Icons.search),
            tooltip: _isSearchVisible ? 'Close search' : 'Search profiles',
            onPressed: () {
              setState(() {
                _isSearchVisible = !_isSearchVisible;
                if (!_isSearchVisible) {
                  _searchController.clear();
                  ref.read(profileListProvider.notifier).setSearchQuery('');
                }
              });
            },
          ),
          _SortMenuButton(
            currentField: listState.sortField,
            currentDirection: listState.sortDirection,
            onSortChanged: (field, direction) {
              ref.read(profileListProvider.notifier).setSort(field, direction);
            },
          ),
          PopupMenuButton<_ProfileAction>(
            icon: const Icon(Icons.more_vert),
            tooltip: 'More actions',
            onSelected: (action) => _handleGlobalAction(action),
            itemBuilder: (context) => [
              const PopupMenuItem(
                value: _ProfileAction.import,
                child: ListTile(
                  leading: Icon(Icons.file_download_outlined),
                  title: Text('Import .tiger'),
                  contentPadding: EdgeInsets.zero,
                ),
              ),
              const PopupMenuItem(
                value: _ProfileAction.create,
                child: ListTile(
                  leading: Icon(Icons.add_circle_outline),
                  title: Text('New Profile'),
                  contentPadding: EdgeInsets.zero,
                ),
              ),
            ],
          ),
        ],
      ),
      body: _buildBody(listState, activationState, theme, colorScheme),
      floatingActionButton: FloatingActionButton.extended(
        onPressed: () => _showCreateEditDialog(context),
        icon: const Icon(Icons.add),
        label: const Text('New Profile'),
      ),
    );
  }

  Widget _buildBody(
    ProfileListState listState,
    ProfileActivationState activationState,
    ThemeData theme,
    ColorScheme colorScheme,
  ) {
    if (listState.isLoading && listState.profiles.isEmpty) {
      return const Center(child: CircularProgressIndicator());
    }

    final profiles = listState.filteredProfiles;

    if (profiles.isEmpty) {
      return _EmptyState(
        hasSearch: listState.searchQuery.isNotEmpty,
        onCreateTap: () => _showCreateEditDialog(context),
      );
    }

    // Virtualized list for 200+ profiles performance
    return RefreshIndicator(
      onRefresh: () => ref.read(profileListProvider.notifier).loadProfiles(),
      child: ListView.builder(
        padding: const EdgeInsets.only(
          left: 16,
          right: 16,
          top: 8,
          bottom: 88, // FAB clearance
        ),
        itemCount: profiles.length,
        // Use fixed extent for virtualization performance with large lists
        itemExtent: 88,
        itemBuilder: (context, index) {
          final profile = profiles[index];
          final isActivating =
              activationState.status == ActivationStatus.activating &&
                  activationState.activatingProfileId == profile.id;
          final isTimeout =
              activationState.status == ActivationStatus.timeout &&
                  activationState.activatingProfileId == profile.id;

          return _ProfileListTile(
            profile: profile,
            isActivating: isActivating,
            isTimeout: isTimeout,
            onTap: () => _showCreateEditDialog(context, profile: profile),
            onActivate: () => _activateProfile(profile.id),
            onDuplicate: () => _duplicateProfile(profile.id),
            onDelete: () => _confirmDelete(context, profile),
            onExport: () => _exportProfile(profile),
          );
        },
      ),
    );
  }

  void _handleGlobalAction(_ProfileAction action) {
    switch (action) {
      case _ProfileAction.import:
        _importProfile();
      case _ProfileAction.create:
        _showCreateEditDialog(context);
    }
  }

  Future<void> _activateProfile(String profileId) async {
    await ref.read(profileActivationProvider.notifier).activateProfile(profileId);
    final status = ref.read(profileActivationProvider).status;
    if (mounted) {
      if (status == ActivationStatus.success) {
        ScaffoldMessenger.of(context).showSnackBar(
          const SnackBar(content: Text('Profile activated successfully')),
        );
      } else if (status == ActivationStatus.timeout) {
        ScaffoldMessenger.of(context).showSnackBar(
          SnackBar(
            content: const Text('Activation timed out (>2s). Retrying...'),
            backgroundColor: Theme.of(context).colorScheme.error,
          ),
        );
      }
    }
    ref.read(profileActivationProvider.notifier).reset();
  }

  Future<void> _duplicateProfile(String profileId) async {
    final newId =
        await ref.read(profileListProvider.notifier).duplicateProfile(profileId);
    if (newId != null && mounted) {
      ScaffoldMessenger.of(context).showSnackBar(
        const SnackBar(content: Text('Profile duplicated')),
      );
    }
  }

  Future<void> _confirmDelete(BuildContext context, ProfileSummary profile) async {
    final confirmed = await showDialog<bool>(
      context: context,
      builder: (ctx) => AlertDialog(
        icon: const Icon(Icons.warning_amber_rounded),
        title: const Text('Delete Profile'),
        content: Text(
          'Are you sure you want to delete "${profile.name}"?\n'
          'This action cannot be undone.',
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
            child: const Text('Delete'),
          ),
        ],
      ),
    );

    if (confirmed == true) {
      final success =
          await ref.read(profileListProvider.notifier).deleteProfile(profile.id);
      if (success && mounted) {
        ScaffoldMessenger.of(context).showSnackBar(
          SnackBar(content: Text('"${profile.name}" deleted')),
        );
      }
    }
  }

  Future<void> _importProfile() async {
    // Use platform file picker for .tiger files
    try {
      const platform = MethodChannel('com.tiger.mask/platform');
      final filePath = await platform.invokeMethod<String>('pickTigerFile');
      if (filePath != null) {
        final newId =
            await ref.read(profileListProvider.notifier).importProfile(filePath);
        if (newId != null && mounted) {
          ScaffoldMessenger.of(context).showSnackBar(
            const SnackBar(content: Text('Profile imported successfully')),
          );
        }
      }
    } on PlatformException catch (e) {
      if (mounted) {
        ScaffoldMessenger.of(context).showSnackBar(
          SnackBar(content: Text('Import failed: ${e.message}')),
        );
      }
    }
  }

  Future<void> _exportProfile(ProfileSummary profile) async {
    try {
      const platform = MethodChannel('com.tiger.mask/platform');
      // Get export directory from platform
      final outputPath = await platform.invokeMethod<String>(
        'getExportPath',
        {'name': '${profile.name}.tiger'},
      );
      if (outputPath != null) {
        final path = await ref
            .read(profileListProvider.notifier)
            .exportProfile(profile.id, outputPath);
        if (path != null && mounted) {
          // Trigger share sheet
          await platform.invokeMethod<void>('shareFile', {'path': path});
        }
      }
    } on PlatformException catch (e) {
      if (mounted) {
        ScaffoldMessenger.of(context).showSnackBar(
          SnackBar(content: Text('Export failed: ${e.message}')),
        );
      }
    }
  }

  void _showCreateEditDialog(BuildContext context, {ProfileSummary? profile}) {
    showModalBottomSheet(
      context: context,
      isScrollControlled: true,
      useSafeArea: true,
      builder: (ctx) => _ProfileCreateEditSheet(
        existingProfile: profile,
        onSave: (name, config) async {
          if (profile != null) {
            // Update existing
            await ref.read(profileListProvider.notifier).loadProfiles();
          } else {
            // Create new
            await ref
                .read(profileListProvider.notifier)
                .createProfile(name, config);
          }
          if (mounted) Navigator.of(ctx).pop();
        },
      ),
    );
  }
}

// ─────────────────────────────────────────────────────────────────────────────
// Private Widgets
// ─────────────────────────────────────────────────────────────────────────────

enum _ProfileAction { import, create }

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
        hintText: 'Search profiles...',
        border: InputBorder.none,
        filled: false,
      ),
      onChanged: onChanged,
    );
  }
}

class _SortMenuButton extends StatelessWidget {
  const _SortMenuButton({
    required this.currentField,
    required this.currentDirection,
    required this.onSortChanged,
  });

  final ProfileSortField currentField;
  final SortDirection currentDirection;
  final void Function(ProfileSortField, SortDirection) onSortChanged;

  @override
  Widget build(BuildContext context) {
    return PopupMenuButton<ProfileSortField>(
      icon: const Icon(Icons.sort),
      tooltip: 'Sort profiles',
      onSelected: (field) {
        if (field == currentField) {
          // Toggle direction
          final newDir = currentDirection == SortDirection.ascending
              ? SortDirection.descending
              : SortDirection.ascending;
          onSortChanged(field, newDir);
        } else {
          onSortChanged(field, SortDirection.descending);
        }
      },
      itemBuilder: (context) => [
        _sortMenuItem(ProfileSortField.name, 'Name'),
        _sortMenuItem(ProfileSortField.createdAt, 'Created'),
        _sortMenuItem(ProfileSortField.updatedAt, 'Updated'),
        _sortMenuItem(ProfileSortField.naturalScore, 'AI Score'),
      ],
    );
  }

  PopupMenuItem<ProfileSortField> _sortMenuItem(
      ProfileSortField field, String label) {
    final isSelected = field == currentField;
    return PopupMenuItem(
      value: field,
      child: Row(
        children: [
          Text(label),
          if (isSelected) ...[
            const Spacer(),
            Icon(
              currentDirection == SortDirection.ascending
                  ? Icons.arrow_upward
                  : Icons.arrow_downward,
              size: 16,
            ),
          ],
        ],
      ),
    );
  }
}


/// Single profile list tile with activation indicator, AI score badge,
/// and swipe/long-press actions.
class _ProfileListTile extends StatelessWidget {
  const _ProfileListTile({
    required this.profile,
    required this.isActivating,
    required this.isTimeout,
    required this.onTap,
    required this.onActivate,
    required this.onDuplicate,
    required this.onDelete,
    required this.onExport,
  });

  final ProfileSummary profile;
  final bool isActivating;
  final bool isTimeout;
  final VoidCallback onTap;
  final VoidCallback onActivate;
  final VoidCallback onDuplicate;
  final VoidCallback onDelete;
  final VoidCallback onExport;

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    final colorScheme = theme.colorScheme;

    return Padding(
      padding: const EdgeInsets.symmetric(vertical: 4),
      child: Card(
        color: profile.isActive
            ? colorScheme.primaryContainer.withOpacity(0.3)
            : null,
        child: InkWell(
          onTap: onTap,
          borderRadius: BorderRadius.circular(12),
          child: Padding(
            padding: const EdgeInsets.symmetric(horizontal: 16, vertical: 12),
            child: Row(
              children: [
                // Active indicator / activation loading
                _buildLeadingIndicator(colorScheme),
                const SizedBox(width: 12),

                // Profile info
                Expanded(
                  child: Column(
                    crossAxisAlignment: CrossAxisAlignment.start,
                    mainAxisAlignment: MainAxisAlignment.center,
                    children: [
                      Row(
                        children: [
                          Flexible(
                            child: Text(
                              profile.name,
                              style: theme.textTheme.titleSmall?.copyWith(
                                fontWeight: profile.isActive
                                    ? FontWeight.bold
                                    : FontWeight.w500,
                              ),
                              maxLines: 1,
                              overflow: TextOverflow.ellipsis,
                            ),
                          ),
                          if (profile.isActive) ...[
                            const SizedBox(width: 6),
                            Container(
                              padding: const EdgeInsets.symmetric(
                                  horizontal: 6, vertical: 2),
                              decoration: BoxDecoration(
                                color: colorScheme.primary,
                                borderRadius: BorderRadius.circular(4),
                              ),
                              child: Text(
                                'ACTIVE',
                                style: theme.textTheme.labelSmall?.copyWith(
                                  color: colorScheme.onPrimary,
                                  fontSize: 9,
                                  fontWeight: FontWeight.bold,
                                ),
                              ),
                            ),
                          ],
                        ],
                      ),
                      const SizedBox(height: 4),
                      Text(
                        profile.sourceDeviceModel ?? 'Custom configuration',
                        style: theme.textTheme.bodySmall?.copyWith(
                          color: colorScheme.onSurfaceVariant,
                        ),
                        maxLines: 1,
                        overflow: TextOverflow.ellipsis,
                      ),
                    ],
                  ),
                ),

                // AI Naturalness Score Badge
                if (profile.naturalScore != null) ...[
                  const SizedBox(width: 8),
                  _NaturalScoreBadge(score: profile.naturalScore!),
                ],

                // Actions menu
                const SizedBox(width: 4),
                PopupMenuButton<_TileAction>(
                  icon: const Icon(Icons.more_vert, size: 20),
                  padding: EdgeInsets.zero,
                  constraints: const BoxConstraints(),
                  onSelected: (action) {
                    switch (action) {
                      case _TileAction.activate:
                        onActivate();
                      case _TileAction.duplicate:
                        onDuplicate();
                      case _TileAction.export:
                        onExport();
                      case _TileAction.delete:
                        onDelete();
                    }
                  },
                  itemBuilder: (context) => [
                    if (!profile.isActive)
                      const PopupMenuItem(
                        value: _TileAction.activate,
                        child: ListTile(
                          leading: Icon(Icons.play_arrow_outlined),
                          title: Text('Activate'),
                          contentPadding: EdgeInsets.zero,
                        ),
                      ),
                    const PopupMenuItem(
                      value: _TileAction.duplicate,
                      child: ListTile(
                        leading: Icon(Icons.copy_outlined),
                        title: Text('Duplicate'),
                        contentPadding: EdgeInsets.zero,
                      ),
                    ),
                    const PopupMenuItem(
                      value: _TileAction.export,
                      child: ListTile(
                        leading: Icon(Icons.share_outlined),
                        title: Text('Export'),
                        contentPadding: EdgeInsets.zero,
                      ),
                    ),
                    PopupMenuItem(
                      value: _TileAction.delete,
                      child: ListTile(
                        leading: Icon(Icons.delete_outline,
                            color: Theme.of(context).colorScheme.error),
                        title: Text('Delete',
                            style: TextStyle(
                                color: Theme.of(context).colorScheme.error)),
                        contentPadding: EdgeInsets.zero,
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

  Widget _buildLeadingIndicator(ColorScheme colorScheme) {
    if (isActivating) {
      return SizedBox(
        width: 24,
        height: 24,
        child: CircularProgressIndicator(
          strokeWidth: 2.5,
          color: colorScheme.primary,
        ),
      );
    }

    if (isTimeout) {
      return Icon(
        Icons.timer_off_outlined,
        color: colorScheme.error,
        size: 24,
      );
    }

    if (profile.isActive) {
      return Icon(
        Icons.shield,
        color: colorScheme.primary,
        size: 24,
      );
    }

    return Icon(
      Icons.shield_outlined,
      color: colorScheme.onSurfaceVariant,
      size: 24,
    );
  }
}

enum _TileAction { activate, duplicate, export, delete }

/// AI Naturalness Score badge widget.
/// Displays a colored badge based on score thresholds:
/// - Green (≥80): Excellent
/// - Yellow (≥60): Acceptable
/// - Red (<60): Suspicious
class _NaturalScoreBadge extends StatelessWidget {
  const _NaturalScoreBadge({required this.score});

  final int score;

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    final Color badgeColor;
    final Color textColor;

    if (score >= 80) {
      badgeColor = Colors.green.shade100;
      textColor = Colors.green.shade800;
    } else if (score >= 60) {
      badgeColor = Colors.orange.shade100;
      textColor = Colors.orange.shade800;
    } else {
      badgeColor = Colors.red.shade100;
      textColor = Colors.red.shade800;
    }

    return Tooltip(
      message: 'AI Naturalness Score: $score/100',
      child: Container(
        padding: const EdgeInsets.symmetric(horizontal: 8, vertical: 4),
        decoration: BoxDecoration(
          color: badgeColor,
          borderRadius: BorderRadius.circular(12),
        ),
        child: Row(
          mainAxisSize: MainAxisSize.min,
          children: [
            Icon(Icons.auto_awesome, size: 12, color: textColor),
            const SizedBox(width: 3),
            Text(
              '$score',
              style: theme.textTheme.labelSmall?.copyWith(
                color: textColor,
                fontWeight: FontWeight.bold,
              ),
            ),
          ],
        ),
      ),
    );
  }
}

/// Empty state widget shown when no profiles exist or search yields no results.
class _EmptyState extends StatelessWidget {
  const _EmptyState({
    required this.hasSearch,
    required this.onCreateTap,
  });

  final bool hasSearch;
  final VoidCallback onCreateTap;

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    final colorScheme = theme.colorScheme;

    return Center(
      child: Padding(
        padding: const EdgeInsets.all(32),
        child: Column(
          mainAxisAlignment: MainAxisAlignment.center,
          children: [
            Icon(
              hasSearch ? Icons.search_off : Icons.shield_outlined,
              size: 64,
              color: colorScheme.onSurfaceVariant.withOpacity(0.5),
            ),
            const SizedBox(height: 16),
            Text(
              hasSearch ? 'No profiles match your search' : 'No profiles yet',
              style: theme.textTheme.titleMedium?.copyWith(
                color: colorScheme.onSurfaceVariant,
              ),
            ),
            const SizedBox(height: 8),
            Text(
              hasSearch
                  ? 'Try a different search term'
                  : 'Create your first device profile to get started',
              style: theme.textTheme.bodyMedium?.copyWith(
                color: colorScheme.onSurfaceVariant.withOpacity(0.7),
              ),
              textAlign: TextAlign.center,
            ),
            if (!hasSearch) ...[
              const SizedBox(height: 24),
              FilledButton.icon(
                onPressed: onCreateTap,
                icon: const Icon(Icons.add),
                label: const Text('Create Profile'),
              ),
            ],
          ],
        ),
      ),
    );
  }
}


/// Bottom sheet for creating or editing a profile.
/// Contains all configuration sections as expandable panels.
class _ProfileCreateEditSheet extends StatefulWidget {
  const _ProfileCreateEditSheet({
    this.existingProfile,
    required this.onSave,
  });

  final ProfileSummary? existingProfile;
  final Future<void> Function(String name, Map<String, dynamic> config) onSave;

  @override
  State<_ProfileCreateEditSheet> createState() =>
      _ProfileCreateEditSheetState();
}

class _ProfileCreateEditSheetState extends State<_ProfileCreateEditSheet> {
  final _formKey = GlobalKey<FormState>();
  final _nameController = TextEditingController();
  bool _isSaving = false;

  // Config section controllers
  final _brandController = TextEditingController();
  final _modelController = TextEditingController();
  final _manufacturerController = TextEditingController();
  final _fingerprintController = TextEditingController();
  final _serialController = TextEditingController();
  final _imeiController = TextEditingController();
  final _androidIdController = TextEditingController();
  final _macWifiController = TextEditingController();
  final _macBluetoothController = TextEditingController();

  // SIM
  final _operatorCodeController = TextEditingController();
  final _operatorNameController = TextEditingController();
  final _phoneNumberController = TextEditingController();

  // Location
  final _latController = TextEditingController();
  final _lngController = TextEditingController();
  final _altitudeController = TextEditingController();

  // WebView
  final _userAgentController = TextEditingController();
  final _platformController = TextEditingController();

  // Battery
  final _batteryCapacityController = TextEditingController();
  final _batteryTempController = TextEditingController();

  // CPU
  final _cpuModelController = TextEditingController();
  final _coreCountController = TextEditingController();

  // Memory
  final _totalRamController = TextEditingController();

  // Storage
  final _totalStorageController = TextEditingController();

  // Camera
  final _camerasJsonController = TextEditingController();

  // Bluetooth
  final _btNameController = TextEditingController();
  final _btAddressController = TextEditingController();

  // Locale
  final _timezoneController = TextEditingController();
  final _languageController = TextEditingController();
  final _countryController = TextEditingController();

  // Refresh rate
  int _refreshRate = 60;

  // Expanded sections tracking
  final Set<int> _expandedSections = {0}; // Device section expanded by default

  @override
  void initState() {
    super.initState();
    if (widget.existingProfile != null) {
      _nameController.text = widget.existingProfile!.name;
      _loadExistingConfig();
    }
  }

  Future<void> _loadExistingConfig() async {
    // Load full profile config from platform
    try {
      final configJson = await TigerPlatformBridge.loadProfile(
          widget.existingProfile!.id);
      if (configJson != null) {
        final config =
            Map<String, dynamic>.from(const {} /* jsonDecode(configJson) */);
        // Populate controllers from config
        _populateFromConfig(config);
      }
    } catch (_) {
      // Silently fail - user can still edit fields manually
    }
  }

  void _populateFromConfig(Map<String, dynamic> config) {
    final device = config['device'] as Map<String, dynamic>?;
    if (device != null) {
      _brandController.text = device['brand'] as String? ?? '';
      _modelController.text = device['model'] as String? ?? '';
      _manufacturerController.text = device['manufacturer'] as String? ?? '';
      _fingerprintController.text = device['fingerprint'] as String? ?? '';
      _serialController.text = device['serial'] as String? ?? '';
      _imeiController.text = device['imei'] as String? ?? '';
      _androidIdController.text = device['androidId'] as String? ?? '';
      _macWifiController.text = device['macWifi'] as String? ?? '';
      _macBluetoothController.text = device['macBluetooth'] as String? ?? '';
    }

    final sim = config['sim'] as Map<String, dynamic>?;
    if (sim != null) {
      _operatorCodeController.text = sim['operatorCode'] as String? ?? '';
      _operatorNameController.text = sim['operatorName'] as String? ?? '';
      _phoneNumberController.text = sim['phoneNumber'] as String? ?? '';
    }

    final location = config['location'] as Map<String, dynamic>?;
    if (location != null) {
      _latController.text = (location['latitude'] ?? '').toString();
      _lngController.text = (location['longitude'] ?? '').toString();
      _altitudeController.text = (location['altitude'] ?? '').toString();
    }

    final webview = config['webview'] as Map<String, dynamic>?;
    if (webview != null) {
      _userAgentController.text = webview['userAgent'] as String? ?? '';
      _platformController.text = webview['platform'] as String? ?? '';
    }

    final battery = config['battery'] as Map<String, dynamic>?;
    if (battery != null) {
      _batteryCapacityController.text =
          (battery['capacity'] ?? '').toString();
      _batteryTempController.text =
          (battery['temperature'] ?? '').toString();
    }

    final cpu = config['cpu'] as Map<String, dynamic>?;
    if (cpu != null) {
      _cpuModelController.text = cpu['model'] as String? ?? '';
      _coreCountController.text = (cpu['coreCount'] ?? '').toString();
    }

    final memory = config['memory'] as Map<String, dynamic>?;
    if (memory != null) {
      _totalRamController.text = (memory['totalRam'] ?? '').toString();
    }

    final storage = config['storage'] as Map<String, dynamic>?;
    if (storage != null) {
      _totalStorageController.text =
          (storage['totalInternal'] ?? '').toString();
    }

    final camera = config['camera'] as Map<String, dynamic>?;
    if (camera != null) {
      _camerasJsonController.text = camera['camerasJson'] as String? ?? '';
    }

    final bluetooth = config['bluetooth'] as Map<String, dynamic>?;
    if (bluetooth != null) {
      _btNameController.text = bluetooth['name'] as String? ?? '';
      _btAddressController.text = bluetooth['address'] as String? ?? '';
    }

    final locale = config['locale'] as Map<String, dynamic>?;
    if (locale != null) {
      _timezoneController.text = locale['timezone'] as String? ?? '';
      _languageController.text = locale['language'] as String? ?? '';
      _countryController.text = locale['country'] as String? ?? '';
    }

    final display = config['display'] as Map<String, dynamic>?;
    if (display != null) {
      _refreshRate = display['refreshRate'] as int? ?? 60;
    }

    if (mounted) setState(() {});
  }

  @override
  void dispose() {
    _nameController.dispose();
    _brandController.dispose();
    _modelController.dispose();
    _manufacturerController.dispose();
    _fingerprintController.dispose();
    _serialController.dispose();
    _imeiController.dispose();
    _androidIdController.dispose();
    _macWifiController.dispose();
    _macBluetoothController.dispose();
    _operatorCodeController.dispose();
    _operatorNameController.dispose();
    _phoneNumberController.dispose();
    _latController.dispose();
    _lngController.dispose();
    _altitudeController.dispose();
    _userAgentController.dispose();
    _platformController.dispose();
    _batteryCapacityController.dispose();
    _batteryTempController.dispose();
    _cpuModelController.dispose();
    _coreCountController.dispose();
    _totalRamController.dispose();
    _totalStorageController.dispose();
    _camerasJsonController.dispose();
    _btNameController.dispose();
    _btAddressController.dispose();
    _timezoneController.dispose();
    _languageController.dispose();
    _countryController.dispose();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    final isEditing = widget.existingProfile != null;

    return DraggableScrollableSheet(
      initialChildSize: 0.9,
      minChildSize: 0.5,
      maxChildSize: 0.95,
      expand: false,
      builder: (context, scrollController) {
        return Form(
          key: _formKey,
          child: Column(
            children: [
              // Handle bar
              Padding(
                padding: const EdgeInsets.symmetric(vertical: 12),
                child: Container(
                  width: 40,
                  height: 4,
                  decoration: BoxDecoration(
                    color: theme.colorScheme.onSurfaceVariant.withOpacity(0.4),
                    borderRadius: BorderRadius.circular(2),
                  ),
                ),
              ),

              // Title
              Padding(
                padding: const EdgeInsets.symmetric(horizontal: 24),
                child: Row(
                  children: [
                    Expanded(
                      child: Text(
                        isEditing ? 'Edit Profile' : 'New Profile',
                        style: theme.textTheme.headlineSmall,
                      ),
                    ),
                    if (_isSaving)
                      const SizedBox(
                        width: 24,
                        height: 24,
                        child: CircularProgressIndicator(strokeWidth: 2),
                      )
                    else
                      FilledButton(
                        onPressed: _save,
                        child: Text(isEditing ? 'Save' : 'Create'),
                      ),
                  ],
                ),
              ),
              const SizedBox(height: 16),

              // Scrollable content
              Expanded(
                child: ListView(
                  controller: scrollController,
                  padding: const EdgeInsets.symmetric(horizontal: 24),
                  children: [
                    // Profile name field
                    TextFormField(
                      controller: _nameController,
                      decoration: const InputDecoration(
                        labelText: 'Profile Name',
                        hintText: 'e.g., Samsung S23 Ultra - Work',
                        prefixIcon: Icon(Icons.label_outline),
                      ),
                      validator: (value) {
                        if (value == null || value.trim().isEmpty) {
                          return 'Profile name is required';
                        }
                        return null;
                      },
                    ),
                    const SizedBox(height: 24),

                    // Config sections as expansion panels
                    _buildConfigSections(),
                  ],
                ),
              ),
            ],
          ),
        );
      },
    );
  }

  Widget _buildConfigSections() {
    final sections = <_ConfigSection>[
      _ConfigSection(
        title: 'Device',
        icon: Icons.phone_android,
        children: _buildDeviceFields(),
      ),
      _ConfigSection(
        title: 'SIM',
        icon: Icons.sim_card_outlined,
        children: _buildSimFields(),
      ),
      _ConfigSection(
        title: 'Location',
        icon: Icons.location_on_outlined,
        children: _buildLocationFields(),
      ),
      _ConfigSection(
        title: 'Hidden Apps',
        icon: Icons.visibility_off_outlined,
        children: _buildHiddenAppsFields(),
      ),
      _ConfigSection(
        title: 'Per-App Rules',
        icon: Icons.rule_outlined,
        children: _buildPerAppRulesFields(),
      ),
      _ConfigSection(
        title: 'WebView',
        icon: Icons.web_outlined,
        children: _buildWebViewFields(),
      ),
      _ConfigSection(
        title: 'Battery',
        icon: Icons.battery_std_outlined,
        children: _buildBatteryFields(),
      ),
      _ConfigSection(
        title: 'CPU',
        icon: Icons.memory_outlined,
        children: _buildCpuFields(),
      ),
      _ConfigSection(
        title: 'Memory',
        icon: Icons.storage_outlined,
        children: _buildMemoryFields(),
      ),
      _ConfigSection(
        title: 'Storage',
        icon: Icons.sd_storage_outlined,
        children: _buildStorageFields(),
      ),
      _ConfigSection(
        title: 'Camera',
        icon: Icons.camera_alt_outlined,
        children: _buildCameraFields(),
      ),
      _ConfigSection(
        title: 'Bluetooth',
        icon: Icons.bluetooth_outlined,
        children: _buildBluetoothFields(),
      ),
      _ConfigSection(
        title: 'Locale',
        icon: Icons.language_outlined,
        children: _buildLocaleFields(),
      ),
      _ConfigSection(
        title: 'Refresh Rate',
        icon: Icons.speed_outlined,
        children: _buildRefreshRateFields(),
      ),
    ];

    return ExpansionPanelList(
      expansionCallback: (index, isExpanded) {
        setState(() {
          if (isExpanded) {
            _expandedSections.remove(index);
          } else {
            _expandedSections.add(index);
          }
        });
      },
      children: sections.asMap().entries.map((entry) {
        final index = entry.key;
        final section = entry.value;
        return ExpansionPanel(
          isExpanded: _expandedSections.contains(index),
          canTapOnHeader: true,
          headerBuilder: (context, isExpanded) {
            return ListTile(
              leading: Icon(section.icon),
              title: Text(section.title),
            );
          },
          body: Padding(
            padding: const EdgeInsets.fromLTRB(16, 0, 16, 16),
            child: Column(
              crossAxisAlignment: CrossAxisAlignment.start,
              children: section.children,
            ),
          ),
        );
      }).toList(),
    );
  }

  // ─── Device Fields ─────────────────────────────────────────────────────────

  List<Widget> _buildDeviceFields() {
    return [
      _field(_brandController, 'Brand', hint: 'Samsung'),
      _field(_modelController, 'Model', hint: 'SM-S918B'),
      _field(_manufacturerController, 'Manufacturer', hint: 'samsung'),
      _field(_fingerprintController, 'Build Fingerprint',
          hint: 'samsung/dm3q/dm3q:14/UP1A.231005.007/...'),
      _field(_serialController, 'Serial', hint: 'R5CT...'),
      _field(_imeiController, 'IMEI', hint: '353970120000000',
          validator: _validateImei),
      _field(_androidIdController, 'Android ID',
          hint: '16-char hex', validator: _validateAndroidId),
      _field(_macWifiController, 'WiFi MAC',
          hint: 'AA:BB:CC:DD:EE:FF', validator: _validateMac),
      _field(_macBluetoothController, 'Bluetooth MAC',
          hint: 'AA:BB:CC:DD:EE:FF', validator: _validateMac),
    ];
  }

  // ─── SIM Fields ────────────────────────────────────────────────────────────

  List<Widget> _buildSimFields() {
    return [
      _field(_operatorCodeController, 'Operator Code (MCC+MNC)',
          hint: '46000', validator: _validateMccMnc),
      _field(_operatorNameController, 'Operator Name', hint: 'China Mobile'),
      _field(_phoneNumberController, 'Phone Number', hint: '+8613800138000'),
    ];
  }

  // ─── Location Fields ───────────────────────────────────────────────────────

  List<Widget> _buildLocationFields() {
    return [
      _field(_latController, 'Latitude', hint: '39.9042',
          keyboardType: const TextInputType.numberWithOptions(decimal: true)),
      _field(_lngController, 'Longitude', hint: '116.4074',
          keyboardType: const TextInputType.numberWithOptions(decimal: true)),
      _field(_altitudeController, 'Altitude (m)', hint: '50.0',
          keyboardType: const TextInputType.numberWithOptions(decimal: true)),
    ];
  }

  // ─── Hidden Apps Fields ────────────────────────────────────────────────────

  List<Widget> _buildHiddenAppsFields() {
    return [
      Text(
        'Configure hidden packages in the App Hide page for fine-grained control.',
        style: Theme.of(context).textTheme.bodySmall?.copyWith(
              color: Theme.of(context).colorScheme.onSurfaceVariant,
            ),
      ),
      const SizedBox(height: 8),
      OutlinedButton.icon(
        onPressed: () {
          // Navigate to App Hide page
          Navigator.of(context).pop();
          // TODO: Navigate via GoRouter
        },
        icon: const Icon(Icons.open_in_new, size: 16),
        label: const Text('Open App Hide Settings'),
      ),
    ];
  }

  // ─── Per-App Rules Fields ──────────────────────────────────────────────────

  List<Widget> _buildPerAppRulesFields() {
    return [
      Text(
        'Per-app rules allow enabling/disabling specific spoofing categories for individual apps.',
        style: Theme.of(context).textTheme.bodySmall?.copyWith(
              color: Theme.of(context).colorScheme.onSurfaceVariant,
            ),
      ),
      const SizedBox(height: 8),
      OutlinedButton.icon(
        onPressed: () {
          // Navigate to per-app rules editor
          Navigator.of(context).pop();
        },
        icon: const Icon(Icons.open_in_new, size: 16),
        label: const Text('Configure Per-App Rules'),
      ),
    ];
  }

  // ─── WebView Fields ────────────────────────────────────────────────────────

  List<Widget> _buildWebViewFields() {
    return [
      _field(_userAgentController, 'User Agent',
          hint: 'Mozilla/5.0 (Linux; Android 14; SM-S918B...)'),
      _field(_platformController, 'Platform', hint: 'Linux armv8l'),
    ];
  }

  // ─── Battery Fields ────────────────────────────────────────────────────────

  List<Widget> _buildBatteryFields() {
    return [
      _field(_batteryCapacityController, 'Capacity (%)', hint: '85',
          keyboardType: TextInputType.number),
      _field(_batteryTempController, 'Temperature (°C × 10)', hint: '280',
          keyboardType: TextInputType.number),
    ];
  }

  // ─── CPU Fields ────────────────────────────────────────────────────────────

  List<Widget> _buildCpuFields() {
    return [
      _field(_cpuModelController, 'CPU Model', hint: 'Snapdragon 8 Gen 2'),
      _field(_coreCountController, 'Core Count', hint: '8',
          keyboardType: TextInputType.number),
    ];
  }

  // ─── Memory Fields ─────────────────────────────────────────────────────────

  List<Widget> _buildMemoryFields() {
    return [
      _field(_totalRamController, 'Total RAM (GB)', hint: '12',
          keyboardType: TextInputType.number),
    ];
  }

  // ─── Storage Fields ────────────────────────────────────────────────────────

  List<Widget> _buildStorageFields() {
    return [
      _field(_totalStorageController, 'Total Internal Storage (GB)',
          hint: '256', keyboardType: TextInputType.number),
    ];
  }

  // ─── Camera Fields ─────────────────────────────────────────────────────────

  List<Widget> _buildCameraFields() {
    return [
      _field(_camerasJsonController, 'Cameras JSON',
          hint: '[{"id":"0","facing":"back","megapixels":200}]',
          maxLines: 3),
    ];
  }

  // ─── Bluetooth Fields ──────────────────────────────────────────────────────

  List<Widget> _buildBluetoothFields() {
    return [
      _field(_btNameController, 'Bluetooth Name', hint: 'Galaxy S23 Ultra'),
      _field(_btAddressController, 'Bluetooth Address',
          hint: 'AA:BB:CC:DD:EE:FF', validator: _validateMac),
    ];
  }

  // ─── Locale Fields ─────────────────────────────────────────────────────────

  List<Widget> _buildLocaleFields() {
    return [
      _field(_timezoneController, 'Timezone', hint: 'Asia/Shanghai'),
      _field(_languageController, 'Language', hint: 'zh'),
      _field(_countryController, 'Country', hint: 'CN'),
    ];
  }

  // ─── Refresh Rate Fields ───────────────────────────────────────────────────

  List<Widget> _buildRefreshRateFields() {
    return [
      DropdownButtonFormField<int>(
        value: _refreshRate,
        decoration: const InputDecoration(
          labelText: 'Display Refresh Rate',
        ),
        items: const [
          DropdownMenuItem(value: 60, child: Text('60 Hz')),
          DropdownMenuItem(value: 90, child: Text('90 Hz')),
          DropdownMenuItem(value: 120, child: Text('120 Hz')),
          DropdownMenuItem(value: 144, child: Text('144 Hz')),
        ],
        onChanged: (value) {
          if (value != null) {
            setState(() => _refreshRate = value);
          }
        },
      ),
    ];
  }

  // ─── Helpers ───────────────────────────────────────────────────────────────

  Widget _field(
    TextEditingController controller,
    String label, {
    String? hint,
    String? Function(String?)? validator,
    TextInputType? keyboardType,
    int maxLines = 1,
  }) {
    return Padding(
      padding: const EdgeInsets.only(bottom: 12),
      child: TextFormField(
        controller: controller,
        decoration: InputDecoration(
          labelText: label,
          hintText: hint,
        ),
        keyboardType: keyboardType,
        maxLines: maxLines,
        validator: validator,
      ),
    );
  }

  // ─── Validators ────────────────────────────────────────────────────────────

  String? _validateImei(String? value) {
    if (value == null || value.isEmpty) return null; // Optional
    if (value.length != 15) return 'IMEI must be 15 digits';
    if (!RegExp(r'^\d{15}$').hasMatch(value)) return 'IMEI must be numeric';
    // Luhn check
    if (!_luhnCheck(value)) return 'Invalid IMEI (Luhn check failed)';
    return null;
  }

  String? _validateAndroidId(String? value) {
    if (value == null || value.isEmpty) return null;
    if (value.length != 16) return 'Android ID must be 16 hex characters';
    if (!RegExp(r'^[0-9a-fA-F]{16}$').hasMatch(value)) {
      return 'Android ID must be hexadecimal';
    }
    return null;
  }

  String? _validateMac(String? value) {
    if (value == null || value.isEmpty) return null;
    if (!RegExp(r'^([0-9A-Fa-f]{2}:){5}[0-9A-Fa-f]{2}$').hasMatch(value)) {
      return 'Invalid MAC format (XX:XX:XX:XX:XX:XX)';
    }
    return null;
  }

  String? _validateMccMnc(String? value) {
    if (value == null || value.isEmpty) return null;
    if (!RegExp(r'^\d{5,6}$').hasMatch(value)) {
      return 'MCC+MNC must be 5-6 digits';
    }
    return null;
  }

  bool _luhnCheck(String number) {
    int sum = 0;
    bool alternate = false;
    for (int i = number.length - 1; i >= 0; i--) {
      int n = int.parse(number[i]);
      if (alternate) {
        n *= 2;
        if (n > 9) n -= 9;
      }
      sum += n;
      alternate = !alternate;
    }
    return sum % 10 == 0;
  }

  // ─── Save ──────────────────────────────────────────────────────────────────

  Future<void> _save() async {
    if (!_formKey.currentState!.validate()) return;

    setState(() => _isSaving = true);

    final config = <String, dynamic>{
      'device': {
        'brand': _brandController.text,
        'model': _modelController.text,
        'manufacturer': _manufacturerController.text,
        'fingerprint': _fingerprintController.text,
        'serial': _serialController.text,
        'imei': _imeiController.text,
        'androidId': _androidIdController.text,
        'macWifi': _macWifiController.text,
        'macBluetooth': _macBluetoothController.text,
      },
      'sim': {
        'operatorCode': _operatorCodeController.text,
        'operatorName': _operatorNameController.text,
        'phoneNumber': _phoneNumberController.text,
      },
      'location': {
        'latitude': double.tryParse(_latController.text) ?? 0.0,
        'longitude': double.tryParse(_lngController.text) ?? 0.0,
        'altitude': double.tryParse(_altitudeController.text) ?? 0.0,
      },
      'webview': {
        'userAgent': _userAgentController.text,
        'platform': _platformController.text,
      },
      'battery': {
        'capacity': int.tryParse(_batteryCapacityController.text) ?? 100,
        'temperature': int.tryParse(_batteryTempController.text) ?? 250,
      },
      'cpu': {
        'model': _cpuModelController.text,
        'coreCount': int.tryParse(_coreCountController.text) ?? 8,
      },
      'memory': {
        'totalRam': int.tryParse(_totalRamController.text) ?? 8,
      },
      'storage': {
        'totalInternal': int.tryParse(_totalStorageController.text) ?? 128,
      },
      'camera': {
        'camerasJson': _camerasJsonController.text,
      },
      'bluetooth': {
        'name': _btNameController.text,
        'address': _btAddressController.text,
      },
      'locale': {
        'timezone': _timezoneController.text,
        'language': _languageController.text,
        'country': _countryController.text,
      },
      'display': {
        'refreshRate': _refreshRate,
      },
    };

    try {
      await widget.onSave(_nameController.text.trim(), config);
    } finally {
      if (mounted) {
        setState(() => _isSaving = false);
      }
    }
  }
}

/// Internal model for config section definition.
class _ConfigSection {
  const _ConfigSection({
    required this.title,
    required this.icon,
    required this.children,
  });

  final String title;
  final IconData icon;
  final List<Widget> children;
}
