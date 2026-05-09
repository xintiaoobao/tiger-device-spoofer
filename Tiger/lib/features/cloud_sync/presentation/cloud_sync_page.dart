import 'package:flutter/material.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';

import '../../../shared/constants/app_constants.dart';
import '../providers/cloud_sync_providers.dart';

/// Cloud Sync Page - E2E encrypted profile sync management.
///
/// Features:
/// - Setup wizard with passphrase input (>= 12 chars) and strength indicator
/// - Sync status per profile: synced/pending/conflict
/// - Manual sync trigger per profile
/// - Conflict resolution UI: side-by-side comparison, choose local/remote/merge
/// - Selective sync toggles per profile
/// - "Local-first" mode toggle
///
/// Requirements: 25.1, 25.4, 25.5, 25.6, 25.7
class CloudSyncPage extends ConsumerStatefulWidget {
  const CloudSyncPage({super.key});

  @override
  ConsumerState<CloudSyncPage> createState() => _CloudSyncPageState();
}

class _CloudSyncPageState extends ConsumerState<CloudSyncPage> {
  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    final colorScheme = theme.colorScheme;
    final syncState = ref.watch(cloudSyncProvider);

    // Listen for errors
    ref.listen<CloudSyncState>(cloudSyncProvider, (prev, next) {
      if (next.error != null && prev?.error != next.error) {
        ScaffoldMessenger.of(context).showSnackBar(
          SnackBar(
            content: Text(next.error!),
            backgroundColor: colorScheme.error,
          ),
        );
        ref.read(cloudSyncProvider.notifier).clearError();
      }
    });

    return Scaffold(
      appBar: AppBar(
        title: const Text('Cloud Sync'),
        actions: [
          if (syncState.setupStatus == CloudSyncSetupStatus.configured)
            IconButton(
              icon: const Icon(Icons.refresh),
              tooltip: 'Refresh sync status',
              onPressed: () {
                ref.read(cloudSyncProvider.notifier).refreshSyncStatus();
              },
            ),
        ],
      ),
      body: _buildBody(syncState, theme, colorScheme),
    );
  }

  Widget _buildBody(
    CloudSyncState syncState,
    ThemeData theme,
    ColorScheme colorScheme,
  ) {
    switch (syncState.setupStatus) {
      case CloudSyncSetupStatus.notConfigured:
      case CloudSyncSetupStatus.error:
        return _SetupWizard(hasError: syncState.error != null);
      case CloudSyncSetupStatus.configuring:
        return const Center(
          child: Column(
            mainAxisAlignment: MainAxisAlignment.center,
            children: [
              CircularProgressIndicator(),
              SizedBox(height: 16),
              Text('Setting up E2E encryption...'),
            ],
          ),
        );
      case CloudSyncSetupStatus.configured:
        return _SyncDashboard(syncState: syncState);
    }
  }
}

// ─────────────────────────────────────────────────────────────────────────────
// Setup Wizard
// ─────────────────────────────────────────────────────────────────────────────

/// Setup wizard for initial cloud sync configuration.
/// Requires passphrase >= 12 characters with strength indicator.
class _SetupWizard extends ConsumerStatefulWidget {
  const _SetupWizard({this.hasError = false});

  final bool hasError;

  @override
  ConsumerState<_SetupWizard> createState() => _SetupWizardState();
}

class _SetupWizardState extends ConsumerState<_SetupWizard> {
  final _passphraseController = TextEditingController();
  final _confirmController = TextEditingController();
  final _formKey = GlobalKey<FormState>();

  @override
  void dispose() {
    _passphraseController.dispose();
    _confirmController.dispose();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    final colorScheme = theme.colorScheme;
    final passphraseState = ref.watch(passphraseProvider);

    return SingleChildScrollView(
      padding: const EdgeInsets.all(24),
      child: Form(
        key: _formKey,
        child: Column(
          crossAxisAlignment: CrossAxisAlignment.start,
          children: [
            // Header icon and title
            Center(
              child: Container(
                width: 80,
                height: 80,
                decoration: BoxDecoration(
                  color: colorScheme.primaryContainer,
                  shape: BoxShape.circle,
                ),
                child: Icon(
                  Icons.cloud_sync_outlined,
                  size: 40,
                  color: colorScheme.onPrimaryContainer,
                ),
              ),
            ),
            const SizedBox(height: 24),
            Center(
              child: Text(
                'Set Up E2E Encrypted Sync',
                style: theme.textTheme.headlineSmall?.copyWith(
                  fontWeight: FontWeight.bold,
                ),
              ),
            ),
            const SizedBox(height: 8),
            Center(
              child: Text(
                'Your profiles are encrypted locally before upload.\n'
                'The server never sees your data in plaintext.',
                style: theme.textTheme.bodyMedium?.copyWith(
                  color: colorScheme.onSurfaceVariant,
                ),
                textAlign: TextAlign.center,
              ),
            ),
            const SizedBox(height: 32),

            // Security info card
            Card(
              color: colorScheme.tertiaryContainer.withOpacity(0.3),
              child: Padding(
                padding: const EdgeInsets.all(16),
                child: Row(
                  children: [
                    Icon(
                      Icons.security,
                      color: colorScheme.tertiary,
                    ),
                    const SizedBox(width: 12),
                    Expanded(
                      child: Column(
                        crossAxisAlignment: CrossAxisAlignment.start,
                        children: [
                          Text(
                            'Argon2id Key Derivation',
                            style: theme.textTheme.titleSmall?.copyWith(
                              fontWeight: FontWeight.w600,
                            ),
                          ),
                          const SizedBox(height: 4),
                          Text(
                            'Your passphrase derives a 256-bit master key via '
                            'Argon2id (t=3, m=64MB, p=4). AES-256-GCM encrypts '
                            'each profile independently.',
                            style: theme.textTheme.bodySmall?.copyWith(
                              color: colorScheme.onSurfaceVariant,
                            ),
                          ),
                        ],
                      ),
                    ),
                  ],
                ),
              ),
            ),
            const SizedBox(height: 24),

            // Passphrase input
            Text(
              'Passphrase',
              style: theme.textTheme.titleSmall?.copyWith(
                fontWeight: FontWeight.w600,
              ),
            ),
            const SizedBox(height: 8),
            TextFormField(
              controller: _passphraseController,
              obscureText: !passphraseState.isVisible,
              decoration: InputDecoration(
                hintText: 'Enter a strong passphrase (≥ 12 characters)',
                prefixIcon: const Icon(Icons.lock_outline),
                suffixIcon: IconButton(
                  icon: Icon(
                    passphraseState.isVisible
                        ? Icons.visibility_off
                        : Icons.visibility,
                  ),
                  onPressed: () {
                    ref.read(passphraseProvider.notifier).toggleVisibility();
                  },
                ),
              ),
              onChanged: (value) {
                ref.read(passphraseProvider.notifier).setPassphrase(value);
              },
              validator: (value) {
                if (value == null || value.isEmpty) {
                  return 'Passphrase is required';
                }
                if (value.length < AppConstants.cloudSyncMinPassphraseLength) {
                  return 'Minimum ${AppConstants.cloudSyncMinPassphraseLength} characters required';
                }
                return null;
              },
            ),
            const SizedBox(height: 12),

            // Strength indicator
            _PassphraseStrengthIndicator(strength: passphraseState.strength),
            const SizedBox(height: 20),

            // Confirm passphrase
            Text(
              'Confirm Passphrase',
              style: theme.textTheme.titleSmall?.copyWith(
                fontWeight: FontWeight.w600,
              ),
            ),
            const SizedBox(height: 8),
            TextFormField(
              controller: _confirmController,
              obscureText: !passphraseState.isVisible,
              decoration: const InputDecoration(
                hintText: 'Re-enter your passphrase',
                prefixIcon: Icon(Icons.lock_outline),
              ),
              onChanged: (value) {
                ref
                    .read(passphraseProvider.notifier)
                    .setConfirmPassphrase(value);
              },
              validator: (value) {
                if (value != _passphraseController.text) {
                  return 'Passphrases do not match';
                }
                return null;
              },
            ),
            const SizedBox(height: 24),

            // Warning
            Card(
              color: colorScheme.errorContainer.withOpacity(0.3),
              child: Padding(
                padding: const EdgeInsets.all(12),
                child: Row(
                  children: [
                    Icon(Icons.warning_amber_rounded,
                        color: colorScheme.error, size: 20),
                    const SizedBox(width: 12),
                    Expanded(
                      child: Text(
                        'If you forget this passphrase, your synced data '
                        'cannot be recovered. There is no reset mechanism.',
                        style: theme.textTheme.bodySmall?.copyWith(
                          color: colorScheme.onErrorContainer,
                        ),
                      ),
                    ),
                  ],
                ),
              ),
            ),
            const SizedBox(height: 32),

            // Setup button
            SizedBox(
              width: double.infinity,
              child: FilledButton.icon(
                onPressed: passphraseState.isValid
                    ? () => _handleSetup()
                    : null,
                icon: const Icon(Icons.cloud_done_outlined),
                label: const Text('Enable Cloud Sync'),
              ),
            ),
          ],
        ),
      ),
    );
  }

  Future<void> _handleSetup() async {
    if (!_formKey.currentState!.validate()) return;

    final success = await ref
        .read(cloudSyncProvider.notifier)
        .setupSync(_passphraseController.text);

    if (success && mounted) {
      ScaffoldMessenger.of(context).showSnackBar(
        const SnackBar(content: Text('Cloud sync enabled successfully')),
      );
      ref.read(passphraseProvider.notifier).reset();
    }
  }
}

// ─────────────────────────────────────────────────────────────────────────────
// Passphrase Strength Indicator
// ─────────────────────────────────────────────────────────────────────────────

class _PassphraseStrengthIndicator extends StatelessWidget {
  const _PassphraseStrengthIndicator({required this.strength});

  final PassphraseStrength strength;

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);

    final (label, color, segments) = switch (strength) {
      PassphraseStrength.weak => ('Weak', Colors.red, 1),
      PassphraseStrength.fair => ('Fair', Colors.orange, 2),
      PassphraseStrength.good => ('Good', Colors.amber, 3),
      PassphraseStrength.strong => ('Strong', Colors.lightGreen, 4),
      PassphraseStrength.veryStrong => ('Very Strong', Colors.green, 5),
    };

    return Column(
      crossAxisAlignment: CrossAxisAlignment.start,
      children: [
        Row(
          children: List.generate(5, (index) {
            return Expanded(
              child: Container(
                height: 4,
                margin: EdgeInsets.only(right: index < 4 ? 4 : 0),
                decoration: BoxDecoration(
                  color: index < segments
                      ? color
                      : theme.colorScheme.outlineVariant.withOpacity(0.3),
                  borderRadius: BorderRadius.circular(2),
                ),
              ),
            );
          }),
        ),
        const SizedBox(height: 6),
        Text(
          'Strength: $label',
          style: theme.textTheme.labelSmall?.copyWith(
            color: color,
            fontWeight: FontWeight.w600,
          ),
        ),
      ],
    );
  }
}


// ─────────────────────────────────────────────────────────────────────────────
// Sync Dashboard (configured state)
// ─────────────────────────────────────────────────────────────────────────────

/// Main dashboard shown when cloud sync is configured.
/// Displays local-first toggle, profile sync list, and conflict indicators.
class _SyncDashboard extends ConsumerWidget {
  const _SyncDashboard({required this.syncState});

  final CloudSyncState syncState;

  @override
  Widget build(BuildContext context, WidgetRef ref) {
    final theme = Theme.of(context);
    final colorScheme = theme.colorScheme;

    return CustomScrollView(
      slivers: [
        // Status header
        SliverToBoxAdapter(
          child: _SyncStatusHeader(syncState: syncState),
        ),

        // Local-first mode toggle
        SliverToBoxAdapter(
          child: Padding(
            padding: const EdgeInsets.symmetric(horizontal: 16, vertical: 8),
            child: Card(
              child: SwitchListTile(
                secondary: Icon(
                  Icons.smartphone,
                  color: syncState.isLocalFirstMode
                      ? colorScheme.primary
                      : colorScheme.onSurfaceVariant,
                ),
                title: const Text('Local-First Mode'),
                subtitle: Text(
                  syncState.isLocalFirstMode
                      ? 'All data stored locally only. Sync is manual.'
                      : 'Profiles auto-sync when changes are detected.',
                  style: theme.textTheme.bodySmall?.copyWith(
                    color: colorScheme.onSurfaceVariant,
                  ),
                ),
                value: syncState.isLocalFirstMode,
                onChanged: (value) {
                  ref.read(cloudSyncProvider.notifier).setLocalFirstMode(value);
                },
              ),
            ),
          ),
        ),

        // Section header: Profiles
        SliverToBoxAdapter(
          child: Padding(
            padding: const EdgeInsets.fromLTRB(16, 16, 16, 8),
            child: Row(
              children: [
                Text(
                  'Profile Sync Status',
                  style: theme.textTheme.titleMedium?.copyWith(
                    fontWeight: FontWeight.w600,
                  ),
                ),
                const Spacer(),
                Text(
                  '${syncState.profiles.where((p) => p.syncEnabled).length}/${syncState.profiles.length} enabled',
                  style: theme.textTheme.bodySmall?.copyWith(
                    color: colorScheme.onSurfaceVariant,
                  ),
                ),
              ],
            ),
          ),
        ),

        // Profile sync list
        if (syncState.profiles.isEmpty)
          const SliverToBoxAdapter(
            child: _EmptySyncState(),
          )
        else
          SliverPadding(
            padding: const EdgeInsets.symmetric(horizontal: 16),
            sliver: SliverList.builder(
              itemCount: syncState.profiles.length,
              itemBuilder: (context, index) {
                final profileSync = syncState.profiles[index];
                return _ProfileSyncTile(
                  profileSync: profileSync,
                  onSyncTap: () {
                    ref
                        .read(cloudSyncProvider.notifier)
                        .syncProfile(profileSync.profileId);
                  },
                  onToggleSync: (enabled) {
                    ref
                        .read(cloudSyncProvider.notifier)
                        .toggleProfileSync(profileSync.profileId, enabled);
                  },
                  onResolveConflict: () {
                    _showConflictResolutionDialog(
                        context, ref, profileSync);
                  },
                );
              },
            ),
          ),

        // Bottom padding
        const SliverToBoxAdapter(
          child: SizedBox(height: 24),
        ),
      ],
    );
  }

  void _showConflictResolutionDialog(
    BuildContext context,
    WidgetRef ref,
    ProfileSyncInfo profileSync,
  ) {
    showModalBottomSheet(
      context: context,
      isScrollControlled: true,
      useSafeArea: true,
      builder: (ctx) => _ConflictResolutionSheet(
        profileSync: profileSync,
        onResolve: (resolution) async {
          final success = await ref
              .read(cloudSyncProvider.notifier)
              .resolveConflict(profileSync.profileId, resolution);
          if (success && ctx.mounted) {
            Navigator.of(ctx).pop();
            ScaffoldMessenger.of(context).showSnackBar(
              const SnackBar(content: Text('Conflict resolved')),
            );
          }
        },
      ),
    );
  }
}

// ─────────────────────────────────────────────────────────────────────────────
// Sync Status Header
// ─────────────────────────────────────────────────────────────────────────────

class _SyncStatusHeader extends StatelessWidget {
  const _SyncStatusHeader({required this.syncState});

  final CloudSyncState syncState;

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    final colorScheme = theme.colorScheme;

    final conflictCount =
        syncState.profiles.where((p) => p.status == ProfileSyncStatus.conflict).length;
    final pendingCount =
        syncState.profiles.where((p) => p.status == ProfileSyncStatus.pending).length;
    final syncedCount =
        syncState.profiles.where((p) => p.status == ProfileSyncStatus.synced).length;

    return Padding(
      padding: const EdgeInsets.all(16),
      child: Card(
        color: conflictCount > 0
            ? colorScheme.errorContainer.withOpacity(0.3)
            : colorScheme.primaryContainer.withOpacity(0.3),
        child: Padding(
          padding: const EdgeInsets.all(16),
          child: Column(
            children: [
              Row(
                children: [
                  Icon(
                    conflictCount > 0
                        ? Icons.warning_amber_rounded
                        : Icons.cloud_done_outlined,
                    color: conflictCount > 0
                        ? colorScheme.error
                        : colorScheme.primary,
                    size: 28,
                  ),
                  const SizedBox(width: 12),
                  Expanded(
                    child: Column(
                      crossAxisAlignment: CrossAxisAlignment.start,
                      children: [
                        Text(
                          conflictCount > 0
                              ? '$conflictCount conflict${conflictCount > 1 ? 's' : ''} detected'
                              : 'E2E Sync Active',
                          style: theme.textTheme.titleSmall?.copyWith(
                            fontWeight: FontWeight.w600,
                            color: conflictCount > 0
                                ? colorScheme.error
                                : colorScheme.primary,
                          ),
                        ),
                        const SizedBox(height: 2),
                        Text(
                          '$syncedCount synced · $pendingCount pending',
                          style: theme.textTheme.bodySmall?.copyWith(
                            color: colorScheme.onSurfaceVariant,
                          ),
                        ),
                      ],
                    ),
                  ),
                  if (syncState.lastFullSyncAt != null)
                    Text(
                      _formatLastSync(syncState.lastFullSyncAt!),
                      style: theme.textTheme.labelSmall?.copyWith(
                        color: colorScheme.onSurfaceVariant,
                      ),
                    ),
                ],
              ),
            ],
          ),
        ),
      ),
    );
  }

  String _formatLastSync(DateTime lastSync) {
    final diff = DateTime.now().difference(lastSync);
    if (diff.inMinutes < 1) return 'Just now';
    if (diff.inMinutes < 60) return '${diff.inMinutes}m ago';
    if (diff.inHours < 24) return '${diff.inHours}h ago';
    return '${diff.inDays}d ago';
  }
}

// ─────────────────────────────────────────────────────────────────────────────
// Profile Sync Tile
// ─────────────────────────────────────────────────────────────────────────────

/// Individual profile sync status tile with toggle, status badge, and sync button.
class _ProfileSyncTile extends StatelessWidget {
  const _ProfileSyncTile({
    required this.profileSync,
    required this.onSyncTap,
    required this.onToggleSync,
    required this.onResolveConflict,
  });

  final ProfileSyncInfo profileSync;
  final VoidCallback onSyncTap;
  final ValueChanged<bool> onToggleSync;
  final VoidCallback onResolveConflict;

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    final colorScheme = theme.colorScheme;

    return Padding(
      padding: const EdgeInsets.symmetric(vertical: 4),
      child: Card(
        color: profileSync.status == ProfileSyncStatus.conflict
            ? colorScheme.errorContainer.withOpacity(0.15)
            : null,
        child: Padding(
          padding: const EdgeInsets.symmetric(horizontal: 12, vertical: 8),
          child: Row(
            children: [
              // Sync toggle
              Switch(
                value: profileSync.syncEnabled,
                onChanged: onToggleSync,
              ),
              const SizedBox(width: 8),

              // Profile info
              Expanded(
                child: Column(
                  crossAxisAlignment: CrossAxisAlignment.start,
                  children: [
                    Text(
                      profileSync.profileName,
                      style: theme.textTheme.titleSmall?.copyWith(
                        fontWeight: FontWeight.w500,
                      ),
                      maxLines: 1,
                      overflow: TextOverflow.ellipsis,
                    ),
                    const SizedBox(height: 2),
                    Row(
                      children: [
                        _SyncStatusBadge(status: profileSync.status),
                        if (profileSync.lastSyncedAt != null) ...[
                          const SizedBox(width: 8),
                          Text(
                            _formatLastSync(profileSync.lastSyncedAt!),
                            style: theme.textTheme.labelSmall?.copyWith(
                              color: colorScheme.onSurfaceVariant,
                            ),
                          ),
                        ],
                      ],
                    ),
                  ],
                ),
              ),

              // Action buttons
              if (profileSync.status == ProfileSyncStatus.conflict)
                TextButton.icon(
                  onPressed: onResolveConflict,
                  icon: const Icon(Icons.merge_type, size: 18),
                  label: const Text('Resolve'),
                  style: TextButton.styleFrom(
                    foregroundColor: colorScheme.error,
                  ),
                )
              else if (profileSync.status == ProfileSyncStatus.syncing)
                const SizedBox(
                  width: 24,
                  height: 24,
                  child: CircularProgressIndicator(strokeWidth: 2),
                )
              else if (profileSync.syncEnabled)
                IconButton(
                  icon: const Icon(Icons.sync, size: 22),
                  tooltip: 'Sync now',
                  onPressed: onSyncTap,
                ),
            ],
          ),
        ),
      ),
    );
  }

  String _formatLastSync(DateTime lastSync) {
    final diff = DateTime.now().difference(lastSync);
    if (diff.inMinutes < 1) return 'Just now';
    if (diff.inMinutes < 60) return '${diff.inMinutes}m ago';
    if (diff.inHours < 24) return '${diff.inHours}h ago';
    return '${diff.inDays}d ago';
  }
}

// ─────────────────────────────────────────────────────────────────────────────
// Sync Status Badge
// ─────────────────────────────────────────────────────────────────────────────

class _SyncStatusBadge extends StatelessWidget {
  const _SyncStatusBadge({required this.status});

  final ProfileSyncStatus status;

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);

    final (label, color, icon) = switch (status) {
      ProfileSyncStatus.synced => ('Synced', Colors.green, Icons.cloud_done),
      ProfileSyncStatus.pending => ('Pending', Colors.orange, Icons.cloud_upload),
      ProfileSyncStatus.conflict => ('Conflict', Colors.red, Icons.warning_amber),
      ProfileSyncStatus.notSynced => ('Not synced', Colors.grey, Icons.cloud_off),
      ProfileSyncStatus.syncing => ('Syncing...', Colors.blue, Icons.sync),
    };

    return Container(
      padding: const EdgeInsets.symmetric(horizontal: 8, vertical: 2),
      decoration: BoxDecoration(
        color: color.withOpacity(0.1),
        borderRadius: BorderRadius.circular(10),
      ),
      child: Row(
        mainAxisSize: MainAxisSize.min,
        children: [
          Icon(icon, size: 12, color: color),
          const SizedBox(width: 4),
          Text(
            label,
            style: theme.textTheme.labelSmall?.copyWith(
              color: color,
              fontWeight: FontWeight.w600,
            ),
          ),
        ],
      ),
    );
  }
}


// ─────────────────────────────────────────────────────────────────────────────
// Conflict Resolution Sheet
// ─────────────────────────────────────────────────────────────────────────────

/// Bottom sheet for resolving sync conflicts.
/// Shows side-by-side comparison of local vs remote changes,
/// with options to keep local, keep remote, or merge.
class _ConflictResolutionSheet extends StatefulWidget {
  const _ConflictResolutionSheet({
    required this.profileSync,
    required this.onResolve,
  });

  final ProfileSyncInfo profileSync;
  final Future<void> Function(ConflictResolution) onResolve;

  @override
  State<_ConflictResolutionSheet> createState() =>
      _ConflictResolutionSheetState();
}

class _ConflictResolutionSheetState extends State<_ConflictResolutionSheet> {
  ConflictResolution? _selectedResolution;
  bool _isResolving = false;

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    final colorScheme = theme.colorScheme;
    final conflict = widget.profileSync.conflictDetails;

    return DraggableScrollableSheet(
      initialChildSize: 0.75,
      minChildSize: 0.5,
      maxChildSize: 0.95,
      expand: false,
      builder: (context, scrollController) {
        return Padding(
          padding: const EdgeInsets.all(16),
          child: Column(
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              // Handle bar
              Center(
                child: Container(
                  width: 40,
                  height: 4,
                  decoration: BoxDecoration(
                    color: colorScheme.outlineVariant,
                    borderRadius: BorderRadius.circular(2),
                  ),
                ),
              ),
              const SizedBox(height: 16),

              // Title
              Row(
                children: [
                  Icon(Icons.merge_type, color: colorScheme.error),
                  const SizedBox(width: 8),
                  Expanded(
                    child: Text(
                      'Resolve Conflict: ${widget.profileSync.profileName}',
                      style: theme.textTheme.titleMedium?.copyWith(
                        fontWeight: FontWeight.bold,
                      ),
                      maxLines: 1,
                      overflow: TextOverflow.ellipsis,
                    ),
                  ),
                ],
              ),
              const SizedBox(height: 8),
              Text(
                'This profile was modified on multiple devices. '
                'Choose which version to keep or merge changes.',
                style: theme.textTheme.bodySmall?.copyWith(
                  color: colorScheme.onSurfaceVariant,
                ),
              ),
              const SizedBox(height: 16),

              // Side-by-side comparison
              Expanded(
                child: SingleChildScrollView(
                  controller: scrollController,
                  child: Column(
                    children: [
                      // Version comparison cards
                      _ComparisonRow(
                        localVersion: conflict?.localVersion ?? 'Unknown',
                        remoteVersion: conflict?.remoteVersion ?? 'Unknown',
                        localModified: conflict?.localModifiedAt,
                        remoteModified: conflict?.remoteModifiedAt,
                      ),
                      const SizedBox(height: 16),

                      // Conflict fields
                      if (conflict != null &&
                          conflict.conflictFields.isNotEmpty) ...[
                        _ConflictFieldsList(
                          conflictFields: conflict.conflictFields,
                          localSummary: conflict.localSummary,
                          remoteSummary: conflict.remoteSummary,
                        ),
                        const SizedBox(height: 16),
                      ],

                      // Resolution options
                      _ResolutionOption(
                        title: 'Keep Local',
                        subtitle: 'Discard remote changes, upload local version',
                        icon: Icons.smartphone,
                        color: Colors.blue,
                        isSelected:
                            _selectedResolution == ConflictResolution.keepLocal,
                        onTap: () {
                          setState(() {
                            _selectedResolution = ConflictResolution.keepLocal;
                          });
                        },
                      ),
                      const SizedBox(height: 8),
                      _ResolutionOption(
                        title: 'Keep Remote',
                        subtitle:
                            'Discard local changes, download remote version',
                        icon: Icons.cloud,
                        color: Colors.purple,
                        isSelected:
                            _selectedResolution == ConflictResolution.keepRemote,
                        onTap: () {
                          setState(() {
                            _selectedResolution = ConflictResolution.keepRemote;
                          });
                        },
                      ),
                      const SizedBox(height: 8),
                      _ResolutionOption(
                        title: 'Merge',
                        subtitle:
                            'Combine changes from both versions (latest per field)',
                        icon: Icons.merge,
                        color: Colors.green,
                        isSelected:
                            _selectedResolution == ConflictResolution.merge,
                        onTap: () {
                          setState(() {
                            _selectedResolution = ConflictResolution.merge;
                          });
                        },
                      ),
                    ],
                  ),
                ),
              ),
              const SizedBox(height: 16),

              // Action button
              SizedBox(
                width: double.infinity,
                child: FilledButton(
                  onPressed:
                      _selectedResolution != null && !_isResolving
                          ? () => _handleResolve()
                          : null,
                  child: _isResolving
                      ? const SizedBox(
                          width: 20,
                          height: 20,
                          child: CircularProgressIndicator(
                            strokeWidth: 2,
                            color: Colors.white,
                          ),
                        )
                      : const Text('Apply Resolution'),
                ),
              ),
            ],
          ),
        );
      },
    );
  }

  Future<void> _handleResolve() async {
    if (_selectedResolution == null) return;
    setState(() => _isResolving = true);
    await widget.onResolve(_selectedResolution!);
    if (mounted) setState(() => _isResolving = false);
  }
}

// ─────────────────────────────────────────────────────────────────────────────
// Comparison Row (side-by-side version info)
// ─────────────────────────────────────────────────────────────────────────────

class _ComparisonRow extends StatelessWidget {
  const _ComparisonRow({
    required this.localVersion,
    required this.remoteVersion,
    this.localModified,
    this.remoteModified,
  });

  final dynamic localVersion;
  final dynamic remoteVersion;
  final DateTime? localModified;
  final DateTime? remoteModified;

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    final colorScheme = theme.colorScheme;

    return Row(
      children: [
        // Local card
        Expanded(
          child: Card(
            color: Colors.blue.withOpacity(0.05),
            child: Padding(
              padding: const EdgeInsets.all(12),
              child: Column(
                crossAxisAlignment: CrossAxisAlignment.start,
                children: [
                  Row(
                    children: [
                      Icon(Icons.smartphone, size: 16, color: Colors.blue),
                      const SizedBox(width: 6),
                      Text(
                        'Local',
                        style: theme.textTheme.labelMedium?.copyWith(
                          color: Colors.blue,
                          fontWeight: FontWeight.bold,
                        ),
                      ),
                    ],
                  ),
                  const SizedBox(height: 8),
                  Text(
                    'Version: $localVersion',
                    style: theme.textTheme.bodySmall,
                  ),
                  if (localModified != null)
                    Text(
                      'Modified: ${_formatDate(localModified!)}',
                      style: theme.textTheme.bodySmall?.copyWith(
                        color: colorScheme.onSurfaceVariant,
                      ),
                    ),
                ],
              ),
            ),
          ),
        ),
        const SizedBox(width: 8),
        // Remote card
        Expanded(
          child: Card(
            color: Colors.purple.withOpacity(0.05),
            child: Padding(
              padding: const EdgeInsets.all(12),
              child: Column(
                crossAxisAlignment: CrossAxisAlignment.start,
                children: [
                  Row(
                    children: [
                      Icon(Icons.cloud, size: 16, color: Colors.purple),
                      const SizedBox(width: 6),
                      Text(
                        'Remote',
                        style: theme.textTheme.labelMedium?.copyWith(
                          color: Colors.purple,
                          fontWeight: FontWeight.bold,
                        ),
                      ),
                    ],
                  ),
                  const SizedBox(height: 8),
                  Text(
                    'Version: $remoteVersion',
                    style: theme.textTheme.bodySmall,
                  ),
                  if (remoteModified != null)
                    Text(
                      'Modified: ${_formatDate(remoteModified!)}',
                      style: theme.textTheme.bodySmall?.copyWith(
                        color: colorScheme.onSurfaceVariant,
                      ),
                    ),
                ],
              ),
            ),
          ),
        ),
      ],
    );
  }

  String _formatDate(DateTime date) {
    return '${date.month}/${date.day} ${date.hour}:${date.minute.toString().padLeft(2, '0')}';
  }
}

// ─────────────────────────────────────────────────────────────────────────────
// Conflict Fields List (side-by-side field comparison)
// ─────────────────────────────────────────────────────────────────────────────

class _ConflictFieldsList extends StatelessWidget {
  const _ConflictFieldsList({
    required this.conflictFields,
    required this.localSummary,
    required this.remoteSummary,
  });

  final List<String> conflictFields;
  final Map<String, dynamic> localSummary;
  final Map<String, dynamic> remoteSummary;

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    final colorScheme = theme.colorScheme;

    return Card(
      child: Padding(
        padding: const EdgeInsets.all(12),
        child: Column(
          crossAxisAlignment: CrossAxisAlignment.start,
          children: [
            Text(
              'Conflicting Fields (${conflictFields.length})',
              style: theme.textTheme.titleSmall?.copyWith(
                fontWeight: FontWeight.w600,
              ),
            ),
            const SizedBox(height: 8),
            const Divider(height: 1),
            const SizedBox(height: 8),
            // Header row
            Row(
              children: [
                Expanded(
                  flex: 2,
                  child: Text(
                    'Field',
                    style: theme.textTheme.labelSmall?.copyWith(
                      fontWeight: FontWeight.bold,
                      color: colorScheme.onSurfaceVariant,
                    ),
                  ),
                ),
                Expanded(
                  flex: 3,
                  child: Text(
                    'Local',
                    style: theme.textTheme.labelSmall?.copyWith(
                      fontWeight: FontWeight.bold,
                      color: Colors.blue,
                    ),
                  ),
                ),
                Expanded(
                  flex: 3,
                  child: Text(
                    'Remote',
                    style: theme.textTheme.labelSmall?.copyWith(
                      fontWeight: FontWeight.bold,
                      color: Colors.purple,
                    ),
                  ),
                ),
              ],
            ),
            const SizedBox(height: 4),
            ...conflictFields.map((field) {
              final localValue = localSummary[field]?.toString() ?? '—';
              final remoteValue = remoteSummary[field]?.toString() ?? '—';
              return Padding(
                padding: const EdgeInsets.symmetric(vertical: 4),
                child: Row(
                  children: [
                    Expanded(
                      flex: 2,
                      child: Text(
                        field,
                        style: theme.textTheme.bodySmall?.copyWith(
                          fontWeight: FontWeight.w500,
                        ),
                        maxLines: 1,
                        overflow: TextOverflow.ellipsis,
                      ),
                    ),
                    Expanded(
                      flex: 3,
                      child: Container(
                        padding: const EdgeInsets.symmetric(
                            horizontal: 6, vertical: 2),
                        decoration: BoxDecoration(
                          color: Colors.blue.withOpacity(0.05),
                          borderRadius: BorderRadius.circular(4),
                        ),
                        child: Text(
                          localValue,
                          style: theme.textTheme.bodySmall,
                          maxLines: 1,
                          overflow: TextOverflow.ellipsis,
                        ),
                      ),
                    ),
                    const SizedBox(width: 4),
                    Expanded(
                      flex: 3,
                      child: Container(
                        padding: const EdgeInsets.symmetric(
                            horizontal: 6, vertical: 2),
                        decoration: BoxDecoration(
                          color: Colors.purple.withOpacity(0.05),
                          borderRadius: BorderRadius.circular(4),
                        ),
                        child: Text(
                          remoteValue,
                          style: theme.textTheme.bodySmall,
                          maxLines: 1,
                          overflow: TextOverflow.ellipsis,
                        ),
                      ),
                    ),
                  ],
                ),
              );
            }),
          ],
        ),
      ),
    );
  }
}

// ─────────────────────────────────────────────────────────────────────────────
// Resolution Option Card
// ─────────────────────────────────────────────────────────────────────────────

class _ResolutionOption extends StatelessWidget {
  const _ResolutionOption({
    required this.title,
    required this.subtitle,
    required this.icon,
    required this.color,
    required this.isSelected,
    required this.onTap,
  });

  final String title;
  final String subtitle;
  final IconData icon;
  final Color color;
  final bool isSelected;
  final VoidCallback onTap;

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    final colorScheme = theme.colorScheme;

    return Card(
      color: isSelected ? color.withOpacity(0.1) : null,
      shape: RoundedRectangleBorder(
        borderRadius: BorderRadius.circular(12),
        side: BorderSide(
          color: isSelected ? color : colorScheme.outlineVariant,
          width: isSelected ? 2 : 1,
        ),
      ),
      child: InkWell(
        onTap: onTap,
        borderRadius: BorderRadius.circular(12),
        child: Padding(
          padding: const EdgeInsets.all(16),
          child: Row(
            children: [
              Container(
                width: 40,
                height: 40,
                decoration: BoxDecoration(
                  color: color.withOpacity(0.1),
                  shape: BoxShape.circle,
                ),
                child: Icon(icon, color: color, size: 20),
              ),
              const SizedBox(width: 12),
              Expanded(
                child: Column(
                  crossAxisAlignment: CrossAxisAlignment.start,
                  children: [
                    Text(
                      title,
                      style: theme.textTheme.titleSmall?.copyWith(
                        fontWeight: FontWeight.w600,
                        color: isSelected ? color : null,
                      ),
                    ),
                    const SizedBox(height: 2),
                    Text(
                      subtitle,
                      style: theme.textTheme.bodySmall?.copyWith(
                        color: colorScheme.onSurfaceVariant,
                      ),
                    ),
                  ],
                ),
              ),
              if (isSelected)
                Icon(Icons.check_circle, color: color, size: 24)
              else
                Icon(Icons.radio_button_unchecked,
                    color: colorScheme.outlineVariant, size: 24),
            ],
          ),
        ),
      ),
    );
  }
}

// ─────────────────────────────────────────────────────────────────────────────
// Empty Sync State
// ─────────────────────────────────────────────────────────────────────────────

class _EmptySyncState extends StatelessWidget {
  const _EmptySyncState();

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    final colorScheme = theme.colorScheme;

    return Padding(
      padding: const EdgeInsets.all(32),
      child: Center(
        child: Column(
          mainAxisAlignment: MainAxisAlignment.center,
          children: [
            Icon(
              Icons.cloud_off_outlined,
              size: 48,
              color: colorScheme.onSurfaceVariant.withOpacity(0.5),
            ),
            const SizedBox(height: 16),
            Text(
              'No profiles to sync',
              style: theme.textTheme.titleSmall?.copyWith(
                color: colorScheme.onSurfaceVariant,
              ),
            ),
            const SizedBox(height: 8),
            Text(
              'Create profiles first, then enable sync for each one.',
              style: theme.textTheme.bodySmall?.copyWith(
                color: colorScheme.onSurfaceVariant.withOpacity(0.7),
              ),
              textAlign: TextAlign.center,
            ),
          ],
        ),
      ),
    );
  }
}
