import 'dart:async';

import 'package:flutter/material.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';

import '../../../core/platform/method_channel.dart';
import '../../../shared/widgets/tiger_card.dart';

// ─────────────────────────────────────────────────────────────────────────────
// Data Models
// ─────────────────────────────────────────────────────────────────────────────

/// A recorded/editable replay template entry.
class ReplayTemplateEntry {
  const ReplayTemplateEntry({
    required this.id,
    required this.targetPkg,
    required this.urlPattern,
    required this.method,
    this.requestHeadersTemplate,
    this.requestBodyTemplate,
    this.responseStatus = 200,
    this.responseHeadersTemplate,
    this.responseBodyTemplate,
    required this.recordedAt,
    this.enabled = true,
    this.latencyMs = 0,
    this.contentType,
    this.notes,
  });

  final String id;
  final String targetPkg;
  final String urlPattern;
  final String method;
  final String? requestHeadersTemplate;
  final String? requestBodyTemplate;
  final int responseStatus;
  final String? responseHeadersTemplate;
  final String? responseBodyTemplate;
  final int recordedAt;
  final bool enabled;
  final int latencyMs;
  final String? contentType;
  final String? notes;

  factory ReplayTemplateEntry.fromMap(Map<String, dynamic> map) {
    return ReplayTemplateEntry(
      id: map['id'] as String,
      targetPkg: map['targetPkg'] as String? ?? '',
      urlPattern: map['urlPattern'] as String? ?? '',
      method: map['method'] as String? ?? 'GET',
      requestHeadersTemplate: map['requestHeadersTemplate'] as String?,
      requestBodyTemplate: map['requestBodyTemplate'] as String?,
      responseStatus: (map['responseStatus'] as num?)?.toInt() ?? 200,
      responseHeadersTemplate: map['responseHeadersTemplate'] as String?,
      responseBodyTemplate: map['responseBodyTemplate'] as String?,
      recordedAt: (map['recordedAt'] as num?)?.toInt() ?? 0,
      enabled: map['enabled'] as bool? ?? true,
      latencyMs: (map['latencyMs'] as num?)?.toInt() ?? 0,
      contentType: map['contentType'] as String?,
      notes: map['notes'] as String?,
    );
  }

  Map<String, dynamic> toMap() => {
        'id': id,
        'targetPkg': targetPkg,
        'urlPattern': urlPattern,
        'method': method,
        'requestHeadersTemplate': requestHeadersTemplate,
        'requestBodyTemplate': requestBodyTemplate,
        'responseStatus': responseStatus,
        'responseHeadersTemplate': responseHeadersTemplate,
        'responseBodyTemplate': responseBodyTemplate,
        'recordedAt': recordedAt,
        'enabled': enabled,
        'latencyMs': latencyMs,
        'contentType': contentType,
        'notes': notes,
      };

  ReplayTemplateEntry copyWith({
    String? urlPattern,
    String? method,
    String? requestHeadersTemplate,
    String? requestBodyTemplate,
    int? responseStatus,
    String? responseHeadersTemplate,
    String? responseBodyTemplate,
    bool? enabled,
    int? latencyMs,
    String? contentType,
    String? notes,
  }) {
    return ReplayTemplateEntry(
      id: id,
      targetPkg: targetPkg,
      urlPattern: urlPattern ?? this.urlPattern,
      method: method ?? this.method,
      requestHeadersTemplate:
          requestHeadersTemplate ?? this.requestHeadersTemplate,
      requestBodyTemplate: requestBodyTemplate ?? this.requestBodyTemplate,
      responseStatus: responseStatus ?? this.responseStatus,
      responseHeadersTemplate:
          responseHeadersTemplate ?? this.responseHeadersTemplate,
      responseBodyTemplate: responseBodyTemplate ?? this.responseBodyTemplate,
      recordedAt: recordedAt,
      enabled: enabled ?? this.enabled,
      latencyMs: latencyMs ?? this.latencyMs,
      contentType: contentType ?? this.contentType,
      notes: notes ?? this.notes,
    );
  }
}

/// Recording session status.
class RecordingStatus {
  const RecordingStatus({
    this.isRecording = false,
    this.uid = 0,
    this.targetPkg = '',
    this.capturedCount = 0,
    this.startedAt = 0,
    this.proxyPort = 8899,
  });

  final bool isRecording;
  final int uid;
  final String targetPkg;
  final int capturedCount;
  final int startedAt;
  final int proxyPort;

  factory RecordingStatus.fromMap(Map<String, dynamic> map) {
    return RecordingStatus(
      isRecording: map['isRecording'] as bool? ?? false,
      uid: (map['uid'] as num?)?.toInt() ?? 0,
      targetPkg: map['targetPkg'] as String? ?? '',
      capturedCount: (map['capturedCount'] as num?)?.toInt() ?? 0,
      startedAt: (map['startedAt'] as num?)?.toInt() ?? 0,
      proxyPort: (map['proxyPort'] as num?)?.toInt() ?? 8899,
    );
  }
}

// ─────────────────────────────────────────────────────────────────────────────
// State Management
// ─────────────────────────────────────────────────────────────────────────────

/// State for the Traffic Replay page.
class TrafficReplayState {
  const TrafficReplayState({
    this.isLoading = false,
    this.templates = const [],
    this.recordingStatus = const RecordingStatus(),
    this.selectedFilter = '',
    this.errorMessage,
  });

  final bool isLoading;
  final List<ReplayTemplateEntry> templates;
  final RecordingStatus recordingStatus;
  final String selectedFilter;
  final String? errorMessage;

  TrafficReplayState copyWith({
    bool? isLoading,
    List<ReplayTemplateEntry>? templates,
    RecordingStatus? recordingStatus,
    String? selectedFilter,
    String? errorMessage,
  }) {
    return TrafficReplayState(
      isLoading: isLoading ?? this.isLoading,
      templates: templates ?? this.templates,
      recordingStatus: recordingStatus ?? this.recordingStatus,
      selectedFilter: selectedFilter ?? this.selectedFilter,
      errorMessage: errorMessage,
    );
  }
}

/// Notifier for Traffic Replay state.
class TrafficReplayNotifier extends StateNotifier<TrafficReplayState> {
  TrafficReplayNotifier() : super(const TrafficReplayState());

  Timer? _statusTimer;

  /// Load all replay templates from the database.
  Future<void> loadTemplates() async {
    state = state.copyWith(isLoading: true, errorMessage: null);
    try {
      final result = await TigerPlatformBridge.invokeMethod<List>(
        'listReplayTemplates',
        {},
      );
      final templates = (result ?? [])
          .cast<Map<String, dynamic>>()
          .map(ReplayTemplateEntry.fromMap)
          .toList();
      state = state.copyWith(isLoading: false, templates: templates);
    } catch (e) {
      state = state.copyWith(
        isLoading: false,
        errorMessage: 'Failed to load templates: $e',
      );
    }
  }

  /// Start recording traffic for a target app.
  Future<void> startRecording({
    required int uid,
    required String targetPkg,
    int proxyPort = 8899,
    bool interceptHttps = true,
    List<String> urlFilters = const [],
  }) async {
    state = state.copyWith(isLoading: true, errorMessage: null);
    try {
      await TigerPlatformBridge.invokeMethod<bool>(
        'startTrafficRecording',
        {
          'uid': uid,
          'targetPkg': targetPkg,
          'proxyPort': proxyPort,
          'interceptHttps': interceptHttps,
          'urlFilters': urlFilters,
        },
      );
      state = state.copyWith(
        isLoading: false,
        recordingStatus: RecordingStatus(
          isRecording: true,
          uid: uid,
          targetPkg: targetPkg,
          proxyPort: proxyPort,
          startedAt: DateTime.now().millisecondsSinceEpoch,
        ),
      );
      _startStatusPolling();
    } catch (e) {
      state = state.copyWith(
        isLoading: false,
        errorMessage: 'Failed to start recording: $e',
      );
    }
  }

  /// Stop recording traffic.
  Future<void> stopRecording() async {
    state = state.copyWith(isLoading: true, errorMessage: null);
    try {
      await TigerPlatformBridge.invokeMethod<bool>(
        'stopTrafficRecording',
        {'uid': state.recordingStatus.uid},
      );
      _stopStatusPolling();
      state = state.copyWith(
        isLoading: false,
        recordingStatus: const RecordingStatus(),
      );
      // Reload templates after stopping (new entries may have been captured)
      await loadTemplates();
    } catch (e) {
      state = state.copyWith(
        isLoading: false,
        errorMessage: 'Failed to stop recording: $e',
      );
    }
  }

  /// Toggle a template's enabled state.
  Future<void> toggleTemplate(String templateId, bool enabled) async {
    try {
      await TigerPlatformBridge.invokeMethod<bool>(
        'setReplayTemplateEnabled',
        {'id': templateId, 'enabled': enabled},
      );
      final updated = state.templates.map((t) {
        if (t.id == templateId) return t.copyWith(enabled: enabled);
        return t;
      }).toList();
      state = state.copyWith(templates: updated);
    } catch (e) {
      state = state.copyWith(errorMessage: 'Failed to toggle template: $e');
    }
  }

  /// Delete a template.
  Future<void> deleteTemplate(String templateId) async {
    try {
      await TigerPlatformBridge.invokeMethod<bool>(
        'deleteReplayTemplate',
        {'id': templateId},
      );
      final updated =
          state.templates.where((t) => t.id != templateId).toList();
      state = state.copyWith(templates: updated);
    } catch (e) {
      state = state.copyWith(errorMessage: 'Failed to delete template: $e');
    }
  }

  /// Update a template (after editing).
  Future<void> updateTemplate(ReplayTemplateEntry template) async {
    try {
      await TigerPlatformBridge.invokeMethod<bool>(
        'updateReplayTemplate',
        template.toMap(),
      );
      final updated = state.templates.map((t) {
        if (t.id == template.id) return template;
        return t;
      }).toList();
      state = state.copyWith(templates: updated);
    } catch (e) {
      state = state.copyWith(errorMessage: 'Failed to update template: $e');
    }
  }

  /// Filter templates by package name.
  void setFilter(String filter) {
    state = state.copyWith(selectedFilter: filter);
  }

  /// Clear error message.
  void clearError() {
    state = state.copyWith(errorMessage: null);
  }

  /// Poll recording status.
  void _startStatusPolling() {
    _statusTimer?.cancel();
    _statusTimer = Timer.periodic(const Duration(seconds: 3), (_) {
      _pollStatus();
    });
  }

  void _stopStatusPolling() {
    _statusTimer?.cancel();
    _statusTimer = null;
  }

  Future<void> _pollStatus() async {
    try {
      final result = await TigerPlatformBridge.invokeMethod<Map>(
        'getRecordingStatus',
        {'uid': state.recordingStatus.uid},
      );
      if (result != null) {
        final status =
            RecordingStatus.fromMap(result.cast<String, dynamic>());
        state = state.copyWith(recordingStatus: status);
      }
    } catch (_) {}
  }

  @override
  void dispose() {
    _stopStatusPolling();
    super.dispose();
  }
}

/// Provider for Traffic Replay state.
final trafficReplayProvider =
    StateNotifierProvider.autoDispose<TrafficReplayNotifier, TrafficReplayState>(
  (ref) => TrafficReplayNotifier(),
);

// ─────────────────────────────────────────────────────────────────────────────
// TrafficReplayPage Widget
// ─────────────────────────────────────────────────────────────────────────────

/// Network Traffic Record & Replay page.
///
/// Allows users to:
/// - Start/stop traffic recording for a target app
/// - Browse recorded replay templates
/// - Edit template responses and placeholders
/// - Enable/disable per-URL replay
///
/// Validates: Requirements 29.1, 29.2, 29.3, 29.4, 29.5
class TrafficReplayPage extends ConsumerStatefulWidget {
  const TrafficReplayPage({super.key});

  @override
  ConsumerState<TrafficReplayPage> createState() => _TrafficReplayPageState();
}

class _TrafficReplayPageState extends ConsumerState<TrafficReplayPage>
    with SingleTickerProviderStateMixin {
  late final TabController _tabController;

  @override
  void initState() {
    super.initState();
    _tabController = TabController(length: 2, vsync: this);
    // Load templates on page open
    WidgetsBinding.instance.addPostFrameCallback((_) {
      ref.read(trafficReplayProvider.notifier).loadTemplates();
    });
  }

  @override
  void dispose() {
    _tabController.dispose();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    final state = ref.watch(trafficReplayProvider);
    final theme = Theme.of(context);

    return Scaffold(
      appBar: AppBar(
        title: const Text('Traffic Record & Replay'),
        actions: [
          if (state.isLoading)
            const Padding(
              padding: EdgeInsets.only(right: 16),
              child: SizedBox(
                width: 20,
                height: 20,
                child: CircularProgressIndicator(strokeWidth: 2),
              ),
            ),
          if (state.recordingStatus.isRecording)
            Padding(
              padding: const EdgeInsets.only(right: 8),
              child: Chip(
                avatar: Icon(Icons.fiber_manual_record,
                    size: 12, color: theme.colorScheme.error),
                label: Text(
                    'REC (${state.recordingStatus.capturedCount})'),
                visualDensity: VisualDensity.compact,
              ),
            ),
        ],
        bottom: TabBar(
          controller: _tabController,
          tabs: const [
            Tab(icon: Icon(Icons.fiber_manual_record_outlined), text: 'Record'),
            Tab(icon: Icon(Icons.replay_outlined), text: 'Replay Templates'),
          ],
        ),
      ),
      body: Column(
        children: [
          // Error banner
          if (state.errorMessage != null)
            MaterialBanner(
              content: Text(state.errorMessage!),
              backgroundColor: theme.colorScheme.errorContainer,
              contentTextStyle:
                  TextStyle(color: theme.colorScheme.onErrorContainer),
              actions: [
                TextButton(
                  onPressed: () =>
                      ref.read(trafficReplayProvider.notifier).clearError(),
                  child: const Text('Dismiss'),
                ),
              ],
            ),
          // Tab content
          Expanded(
            child: TabBarView(
              controller: _tabController,
              children: [
                _RecordTab(state: state),
                _ReplayTemplatesTab(state: state),
              ],
            ),
          ),
        ],
      ),
    );
  }
}

// ─────────────────────────────────────────────────────────────────────────────
// Tab 1: Recording Control
// ─────────────────────────────────────────────────────────────────────────────

class _RecordTab extends ConsumerStatefulWidget {
  const _RecordTab({required this.state});

  final TrafficReplayState state;

  @override
  ConsumerState<_RecordTab> createState() => _RecordTabState();
}

class _RecordTabState extends ConsumerState<_RecordTab> {
  final _targetPkgController = TextEditingController();
  final _uidController = TextEditingController();
  final _portController = TextEditingController(text: '8899');
  final _urlFilterController = TextEditingController();
  bool _interceptHttps = true;

  @override
  void dispose() {
    _targetPkgController.dispose();
    _uidController.dispose();
    _portController.dispose();
    _urlFilterController.dispose();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    final isRecording = widget.state.recordingStatus.isRecording;

    return ListView(
      padding: const EdgeInsets.all(16),
      children: [
        // ── Recording Status Card ──
        if (isRecording) _buildRecordingStatusCard(theme),
        if (isRecording) const SizedBox(height: 16),

        // ── Target App Configuration ──
        TigerCard(
          child: Column(
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              Row(
                children: [
                  Icon(Icons.app_registration_outlined,
                      color: theme.colorScheme.primary),
                  const SizedBox(width: 8),
                  Text('Target Application',
                      style: theme.textTheme.titleMedium),
                ],
              ),
              const SizedBox(height: 16),
              TextField(
                controller: _targetPkgController,
                decoration: const InputDecoration(
                  labelText: 'Package Name',
                  hintText: 'com.example.app',
                  border: OutlineInputBorder(),
                  prefixIcon: Icon(Icons.android),
                ),
                enabled: !isRecording,
              ),
              const SizedBox(height: 12),
              TextField(
                controller: _uidController,
                decoration: const InputDecoration(
                  labelText: 'App UID',
                  hintText: '10123',
                  border: OutlineInputBorder(),
                  prefixIcon: Icon(Icons.fingerprint),
                ),
                keyboardType: TextInputType.number,
                enabled: !isRecording,
              ),
            ],
          ),
        ),
        const SizedBox(height: 16),

        // ── Proxy Configuration ──
        TigerCard(
          child: Column(
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              Row(
                children: [
                  Icon(Icons.settings_ethernet_outlined,
                      color: theme.colorScheme.primary),
                  const SizedBox(width: 8),
                  Text('Proxy Settings', style: theme.textTheme.titleMedium),
                ],
              ),
              const SizedBox(height: 16),
              TextField(
                controller: _portController,
                decoration: const InputDecoration(
                  labelText: 'Local Proxy Port',
                  border: OutlineInputBorder(),
                  prefixIcon: Icon(Icons.lan_outlined),
                ),
                keyboardType: TextInputType.number,
                enabled: !isRecording,
              ),
              const SizedBox(height: 12),
              SwitchListTile(
                title: const Text('Intercept HTTPS'),
                subtitle: Text(
                  'Requires user CA certificate installed in system store',
                  style: theme.textTheme.bodySmall,
                ),
                value: _interceptHttps,
                onChanged: isRecording
                    ? null
                    : (value) => setState(() => _interceptHttps = value),
                contentPadding: EdgeInsets.zero,
              ),
              const SizedBox(height: 12),
              TextField(
                controller: _urlFilterController,
                decoration: const InputDecoration(
                  labelText: 'URL Filter (regex, optional)',
                  hintText: r'api\.example\.com/.*',
                  border: OutlineInputBorder(),
                  prefixIcon: Icon(Icons.filter_alt_outlined),
                ),
                enabled: !isRecording,
              ),
            ],
          ),
        ),
        const SizedBox(height: 16),

        // ── Info Card ──
        TigerCard(
          child: Column(
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              Row(
                children: [
                  Icon(Icons.info_outline, color: theme.colorScheme.tertiary),
                  const SizedBox(width: 8),
                  Text('How it works', style: theme.textTheme.titleSmall),
                ],
              ),
              const SizedBox(height: 8),
              Text(
                '1. Traffic from the target app is redirected via iptables to a local MITM proxy\n'
                '2. The proxy captures HTTP/HTTPS requests and responses\n'
                '3. Sensitive fields (passwords, tokens, OTPs) are auto-sanitized with {{placeholders}}\n'
                '4. Captured entries become replay templates for behavioral defense',
                style: theme.textTheme.bodySmall?.copyWith(
                  color: theme.colorScheme.onSurfaceVariant,
                ),
              ),
            ],
          ),
        ),
        const SizedBox(height: 24),

        // ── Start/Stop Button ──
        SizedBox(
          width: double.infinity,
          height: 48,
          child: FilledButton.icon(
            onPressed: widget.state.isLoading ? null : _onRecordToggle,
            icon: Icon(isRecording ? Icons.stop : Icons.fiber_manual_record),
            label: Text(isRecording ? 'Stop Recording' : 'Start Recording'),
            style: isRecording
                ? FilledButton.styleFrom(
                    backgroundColor: theme.colorScheme.error,
                    foregroundColor: theme.colorScheme.onError,
                  )
                : null,
          ),
        ),
      ],
    );
  }

  Widget _buildRecordingStatusCard(ThemeData theme) {
    final status = widget.state.recordingStatus;
    final duration = DateTime.now().millisecondsSinceEpoch - status.startedAt;
    final minutes = (duration / 60000).floor();
    final seconds = ((duration % 60000) / 1000).floor();

    return TigerCard(
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          Row(
            children: [
              Container(
                width: 12,
                height: 12,
                decoration: BoxDecoration(
                  shape: BoxShape.circle,
                  color: theme.colorScheme.error,
                ),
              ),
              const SizedBox(width: 8),
              Text('Recording Active', style: theme.textTheme.titleMedium),
            ],
          ),
          const SizedBox(height: 12),
          _buildStatusRow('Package', status.targetPkg, theme),
          _buildStatusRow('UID', status.uid.toString(), theme),
          _buildStatusRow('Captured', '${status.capturedCount} requests', theme),
          _buildStatusRow('Duration', '${minutes}m ${seconds}s', theme),
          _buildStatusRow('Proxy Port', status.proxyPort.toString(), theme),
        ],
      ),
    );
  }

  Widget _buildStatusRow(String label, String value, ThemeData theme) {
    return Padding(
      padding: const EdgeInsets.symmetric(vertical: 2),
      child: Row(
        children: [
          SizedBox(
            width: 100,
            child: Text(label,
                style: theme.textTheme.bodySmall
                    ?.copyWith(color: theme.colorScheme.onSurfaceVariant)),
          ),
          Expanded(
            child: Text(value, style: theme.textTheme.bodyMedium),
          ),
        ],
      ),
    );
  }

  void _onRecordToggle() {
    final notifier = ref.read(trafficReplayProvider.notifier);
    if (widget.state.recordingStatus.isRecording) {
      notifier.stopRecording();
    } else {
      final uid = int.tryParse(_uidController.text);
      if (uid == null || uid <= 0) {
        ScaffoldMessenger.of(context).showSnackBar(
          const SnackBar(content: Text('Please enter a valid UID')),
        );
        return;
      }
      if (_targetPkgController.text.isEmpty) {
        ScaffoldMessenger.of(context).showSnackBar(
          const SnackBar(content: Text('Please enter a package name')),
        );
        return;
      }
      final port = int.tryParse(_portController.text) ?? 8899;
      final urlFilters = _urlFilterController.text.isNotEmpty
          ? [_urlFilterController.text]
          : <String>[];

      notifier.startRecording(
        uid: uid,
        targetPkg: _targetPkgController.text,
        proxyPort: port,
        interceptHttps: _interceptHttps,
        urlFilters: urlFilters,
      );
    }
  }
}

// ─────────────────────────────────────────────────────────────────────────────
// Tab 2: Replay Templates Browser
// ─────────────────────────────────────────────────────────────────────────────

class _ReplayTemplatesTab extends ConsumerWidget {
  const _ReplayTemplatesTab({required this.state});

  final TrafficReplayState state;

  @override
  Widget build(BuildContext context, WidgetRef ref) {
    final theme = Theme.of(context);

    // Filter templates
    final templates = state.selectedFilter.isEmpty
        ? state.templates
        : state.templates
            .where((t) => t.targetPkg == state.selectedFilter)
            .toList();

    // Get unique package names for filter chips
    final packages =
        state.templates.map((t) => t.targetPkg).toSet().toList()..sort();

    return Column(
      children: [
        // ── Filter Chips ──
        if (packages.length > 1)
          Padding(
            padding: const EdgeInsets.fromLTRB(16, 12, 16, 0),
            child: SizedBox(
              height: 40,
              child: ListView(
                scrollDirection: Axis.horizontal,
                children: [
                  FilterChip(
                    label: const Text('All'),
                    selected: state.selectedFilter.isEmpty,
                    onSelected: (_) =>
                        ref.read(trafficReplayProvider.notifier).setFilter(''),
                  ),
                  const SizedBox(width: 8),
                  ...packages.map((pkg) => Padding(
                        padding: const EdgeInsets.only(right: 8),
                        child: FilterChip(
                          label: Text(_shortenPkg(pkg)),
                          selected: state.selectedFilter == pkg,
                          onSelected: (_) => ref
                              .read(trafficReplayProvider.notifier)
                              .setFilter(pkg),
                        ),
                      )),
                ],
              ),
            ),
          ),

        // ── Template List ──
        Expanded(
          child: templates.isEmpty
              ? Center(
                  child: Column(
                    mainAxisSize: MainAxisSize.min,
                    children: [
                      Icon(Icons.inbox_outlined,
                          size: 64,
                          color: theme.colorScheme.onSurfaceVariant
                              .withOpacity(0.4)),
                      const SizedBox(height: 16),
                      Text(
                        'No replay templates yet',
                        style: theme.textTheme.bodyLarge?.copyWith(
                          color: theme.colorScheme.onSurfaceVariant,
                        ),
                      ),
                      const SizedBox(height: 8),
                      Text(
                        'Start recording traffic to capture templates',
                        style: theme.textTheme.bodySmall?.copyWith(
                          color: theme.colorScheme.onSurfaceVariant,
                        ),
                      ),
                    ],
                  ),
                )
              : ListView.builder(
                  padding: const EdgeInsets.all(16),
                  itemCount: templates.length,
                  itemBuilder: (context, index) {
                    final template = templates[index];
                    return _ReplayTemplateTile(
                      template: template,
                      onToggle: (enabled) => ref
                          .read(trafficReplayProvider.notifier)
                          .toggleTemplate(template.id, enabled),
                      onDelete: () => ref
                          .read(trafficReplayProvider.notifier)
                          .deleteTemplate(template.id),
                      onEdit: () => _showEditDialog(context, ref, template),
                    );
                  },
                ),
        ),
      ],
    );
  }

  String _shortenPkg(String pkg) {
    final parts = pkg.split('.');
    if (parts.length <= 2) return pkg;
    return '${parts[parts.length - 2]}.${parts.last}';
  }

  void _showEditDialog(
      BuildContext context, WidgetRef ref, ReplayTemplateEntry template) {
    showDialog(
      context: context,
      builder: (context) => _EditTemplateDialog(
        template: template,
        onSave: (updated) {
          ref.read(trafficReplayProvider.notifier).updateTemplate(updated);
        },
      ),
    );
  }
}

/// A single replay template tile in the list.
class _ReplayTemplateTile extends StatelessWidget {
  const _ReplayTemplateTile({
    required this.template,
    required this.onToggle,
    required this.onDelete,
    required this.onEdit,
  });

  final ReplayTemplateEntry template;
  final ValueChanged<bool> onToggle;
  final VoidCallback onDelete;
  final VoidCallback onEdit;

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    final methodColor = _methodColor(template.method, theme);

    return Card(
      margin: const EdgeInsets.only(bottom: 8),
      child: InkWell(
        onTap: onEdit,
        borderRadius: BorderRadius.circular(12),
        child: Padding(
          padding: const EdgeInsets.all(12),
          child: Column(
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              Row(
                children: [
                  // Method badge
                  Container(
                    padding:
                        const EdgeInsets.symmetric(horizontal: 8, vertical: 2),
                    decoration: BoxDecoration(
                      color: methodColor.withOpacity(0.15),
                      borderRadius: BorderRadius.circular(4),
                    ),
                    child: Text(
                      template.method,
                      style: theme.textTheme.labelSmall?.copyWith(
                        color: methodColor,
                        fontWeight: FontWeight.bold,
                      ),
                    ),
                  ),
                  const SizedBox(width: 8),
                  // Status code
                  Text(
                    '${template.responseStatus}',
                    style: theme.textTheme.labelSmall?.copyWith(
                      color: template.responseStatus < 400
                          ? Colors.green
                          : Colors.red,
                    ),
                  ),
                  const Spacer(),
                  // Enable/disable switch
                  Switch(
                    value: template.enabled,
                    onChanged: onToggle,
                    materialTapTargetSize: MaterialTapTargetSize.shrinkWrap,
                  ),
                  // Delete button
                  IconButton(
                    icon: const Icon(Icons.delete_outline, size: 20),
                    onPressed: onDelete,
                    visualDensity: VisualDensity.compact,
                  ),
                ],
              ),
              const SizedBox(height: 4),
              // URL pattern
              Text(
                template.urlPattern,
                style: theme.textTheme.bodySmall?.copyWith(
                  fontFamily: 'monospace',
                ),
                maxLines: 2,
                overflow: TextOverflow.ellipsis,
              ),
              if (template.latencyMs > 0 || template.contentType != null)
                Padding(
                  padding: const EdgeInsets.only(top: 4),
                  child: Row(
                    children: [
                      if (template.latencyMs > 0)
                        Text(
                          '${template.latencyMs}ms',
                          style: theme.textTheme.labelSmall?.copyWith(
                            color: theme.colorScheme.onSurfaceVariant,
                          ),
                        ),
                      if (template.latencyMs > 0 && template.contentType != null)
                        const SizedBox(width: 8),
                      if (template.contentType != null)
                        Expanded(
                          child: Text(
                            template.contentType!,
                            style: theme.textTheme.labelSmall?.copyWith(
                              color: theme.colorScheme.onSurfaceVariant,
                            ),
                            overflow: TextOverflow.ellipsis,
                          ),
                        ),
                    ],
                  ),
                ),
            ],
          ),
        ),
      ),
    );
  }

  Color _methodColor(String method, ThemeData theme) {
    switch (method.toUpperCase()) {
      case 'GET':
        return Colors.green;
      case 'POST':
        return Colors.blue;
      case 'PUT':
        return Colors.orange;
      case 'DELETE':
        return Colors.red;
      case 'PATCH':
        return Colors.purple;
      default:
        return theme.colorScheme.primary;
    }
  }
}

// ─────────────────────────────────────────────────────────────────────────────
// Edit Template Dialog
// ─────────────────────────────────────────────────────────────────────────────

class _EditTemplateDialog extends StatefulWidget {
  const _EditTemplateDialog({
    required this.template,
    required this.onSave,
  });

  final ReplayTemplateEntry template;
  final ValueChanged<ReplayTemplateEntry> onSave;

  @override
  State<_EditTemplateDialog> createState() => _EditTemplateDialogState();
}

class _EditTemplateDialogState extends State<_EditTemplateDialog> {
  late final TextEditingController _urlController;
  late final TextEditingController _statusController;
  late final TextEditingController _responseBodyController;
  late final TextEditingController _responseHeadersController;
  late final TextEditingController _latencyController;
  late final TextEditingController _notesController;
  late String _method;

  @override
  void initState() {
    super.initState();
    _urlController = TextEditingController(text: widget.template.urlPattern);
    _statusController =
        TextEditingController(text: widget.template.responseStatus.toString());
    _responseBodyController =
        TextEditingController(text: widget.template.responseBodyTemplate ?? '');
    _responseHeadersController = TextEditingController(
        text: widget.template.responseHeadersTemplate ?? '');
    _latencyController =
        TextEditingController(text: widget.template.latencyMs.toString());
    _notesController =
        TextEditingController(text: widget.template.notes ?? '');
    _method = widget.template.method;
  }

  @override
  void dispose() {
    _urlController.dispose();
    _statusController.dispose();
    _responseBodyController.dispose();
    _responseHeadersController.dispose();
    _latencyController.dispose();
    _notesController.dispose();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    return AlertDialog(
      title: const Text('Edit Replay Template'),
      content: SizedBox(
        width: double.maxFinite,
        child: SingleChildScrollView(
          child: Column(
            mainAxisSize: MainAxisSize.min,
            children: [
              // Method dropdown
              DropdownButtonFormField<String>(
                value: _method,
                decoration: const InputDecoration(
                  labelText: 'HTTP Method',
                  border: OutlineInputBorder(),
                ),
                items: ['GET', 'POST', 'PUT', 'DELETE', 'PATCH', 'HEAD', 'OPTIONS']
                    .map((m) => DropdownMenuItem(value: m, child: Text(m)))
                    .toList(),
                onChanged: (value) {
                  if (value != null) setState(() => _method = value);
                },
              ),
              const SizedBox(height: 12),
              // URL pattern
              TextField(
                controller: _urlController,
                decoration: const InputDecoration(
                  labelText: 'URL Pattern',
                  hintText: 'https://api.example.com/v1/*',
                  border: OutlineInputBorder(),
                ),
                maxLines: 2,
              ),
              const SizedBox(height: 12),
              // Response status
              Row(
                children: [
                  Expanded(
                    child: TextField(
                      controller: _statusController,
                      decoration: const InputDecoration(
                        labelText: 'Status Code',
                        border: OutlineInputBorder(),
                      ),
                      keyboardType: TextInputType.number,
                    ),
                  ),
                  const SizedBox(width: 12),
                  Expanded(
                    child: TextField(
                      controller: _latencyController,
                      decoration: const InputDecoration(
                        labelText: 'Latency (ms)',
                        border: OutlineInputBorder(),
                      ),
                      keyboardType: TextInputType.number,
                    ),
                  ),
                ],
              ),
              const SizedBox(height: 12),
              // Response headers
              TextField(
                controller: _responseHeadersController,
                decoration: const InputDecoration(
                  labelText: 'Response Headers (JSON)',
                  hintText: '{"Content-Type": "application/json"}',
                  border: OutlineInputBorder(),
                ),
                maxLines: 3,
              ),
              const SizedBox(height: 12),
              // Response body
              TextField(
                controller: _responseBodyController,
                decoration: const InputDecoration(
                  labelText: 'Response Body',
                  hintText: '{"status": "ok", "token": "{{token}}"}',
                  border: OutlineInputBorder(),
                ),
                maxLines: 8,
              ),
              const SizedBox(height: 12),
              // Notes
              TextField(
                controller: _notesController,
                decoration: const InputDecoration(
                  labelText: 'Notes (optional)',
                  border: OutlineInputBorder(),
                ),
              ),
            ],
          ),
        ),
      ),
      actions: [
        TextButton(
          onPressed: () => Navigator.of(context).pop(),
          child: const Text('Cancel'),
        ),
        FilledButton(
          onPressed: _onSave,
          child: const Text('Save'),
        ),
      ],
    );
  }

  void _onSave() {
    final updated = widget.template.copyWith(
      urlPattern: _urlController.text,
      method: _method,
      responseStatus: int.tryParse(_statusController.text) ?? 200,
      responseHeadersTemplate: _responseHeadersController.text.isNotEmpty
          ? _responseHeadersController.text
          : null,
      responseBodyTemplate: _responseBodyController.text.isNotEmpty
          ? _responseBodyController.text
          : null,
      latencyMs: int.tryParse(_latencyController.text) ?? 0,
      notes: _notesController.text.isNotEmpty ? _notesController.text : null,
    );
    widget.onSave(updated);
    Navigator.of(context).pop();
  }
}
