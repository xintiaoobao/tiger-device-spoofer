import 'dart:convert';

import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';

import '../models/hook_tracer_models.dart';
import '../providers/hook_tracer_providers.dart';

/// HookTracerPage — Real-time hook call trace stream viewer with filtering,
/// conditional breakpoints, and export capabilities.
///
/// Implements Requirements 27.1, 27.2, 27.3, 27.4, 27.5, 27.6, 27.7:
/// - Real-time trace entry list via EventChannel stream
/// - Filter controls: by target app, hook point, caller class
/// - Trace entry detail view: full stack trace + params JSON + return value
/// - Enable/disable toggle
/// - Export button (JSON or pretty-printed text)
/// - Conditional breakpoint manager
/// - Breakpoint hit dialog: Continue / Modify Return / Throw Exception
class HookTracerPage extends ConsumerStatefulWidget {
  const HookTracerPage({super.key});

  @override
  ConsumerState<HookTracerPage> createState() => _HookTracerPageState();
}

class _HookTracerPageState extends ConsumerState<HookTracerPage>
    with SingleTickerProviderStateMixin {
  late final TabController _tabController;

  @override
  void initState() {
    super.initState();
    _tabController = TabController(length: 2, vsync: this);
    _tabController.addListener(() {
      // Rebuild to show/hide FAB based on active tab
      setState(() {});
    });
  }

  @override
  void dispose() {
    _tabController.dispose();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    final colorScheme = theme.colorScheme;
    final tracerState = ref.watch(hookTracerProvider);
    final breakpointState = ref.watch(breakpointManagerProvider);

    // Listen for errors
    ref.listen<HookTracerState>(hookTracerProvider, (prev, next) {
      if (next.error != null && prev?.error != next.error) {
        ScaffoldMessenger.of(context).showSnackBar(
          SnackBar(
            content: Text(next.error!),
            backgroundColor: colorScheme.error,
          ),
        );
      }
    });

    // Listen for breakpoint hits — show dialog
    ref.listen<BreakpointManagerState>(breakpointManagerProvider, (prev, next) {
      if (next.pendingHit != null && prev?.pendingHit != next.pendingHit) {
        _showBreakpointHitDialog(context, next.pendingHit!);
      }
    });

    return Scaffold(
      appBar: AppBar(
        title: const Text('Hook Tracer'),
        actions: [
          // Pause/Resume button
          if (tracerState.isEnabled)
            IconButton(
              icon: Icon(
                tracerState.isPaused ? Icons.play_arrow : Icons.pause,
              ),
              tooltip: tracerState.isPaused ? '恢复显示' : '暂停显示',
              onPressed: () {
                ref.read(hookTracerProvider.notifier).togglePause();
              },
            ),
          // Enable/Disable toggle
          Switch.adaptive(
            value: tracerState.isEnabled,
            onChanged: (enabled) {
              ref.read(hookTracerProvider.notifier).setEnabled(enabled);
            },
            activeColor: colorScheme.primary,
          ),
          // Export button
          IconButton(
            icon: const Icon(Icons.file_download_outlined),
            tooltip: '导出 Trace',
            onPressed: tracerState.entries.isEmpty
                ? null
                : () => _showExportDialog(context),
          ),
          // Overflow menu
          PopupMenuButton<_MenuAction>(
            icon: const Icon(Icons.more_vert),
            onSelected: (action) => _handleMenuAction(action),
            itemBuilder: (context) => [
              PopupMenuItem(
                value: _MenuAction.clearEntries,
                enabled: tracerState.entries.isNotEmpty,
                child: const ListTile(
                  leading: Icon(Icons.delete_sweep),
                  title: Text('清空 Trace'),
                  dense: true,
                  contentPadding: EdgeInsets.zero,
                ),
              ),
              PopupMenuItem(
                value: _MenuAction.clearFilter,
                enabled: !tracerState.filter.isEmpty,
                child: const ListTile(
                  leading: Icon(Icons.filter_alt_off),
                  title: Text('清除过滤器'),
                  dense: true,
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
              icon: const Icon(Icons.list_alt),
              text: 'Trace (${tracerState.filteredEntries.length})',
            ),
            Tab(
              icon: const Icon(Icons.bug_report),
              text: '断点 (${breakpointState.breakpoints.length})',
            ),
          ],
        ),
      ),
      body: TabBarView(
        controller: _tabController,
        children: [
          _TraceListTab(tracerState: tracerState),
          const _BreakpointManagerTab(),
        ],
      ),
      floatingActionButton: _tabController.index == 1
          ? FloatingActionButton.extended(
              onPressed: () => _showAddBreakpointDialog(context),
              icon: const Icon(Icons.add),
              label: const Text('添加断点'),
            )
          : null,
    );
  }

  void _handleMenuAction(_MenuAction action) {
    switch (action) {
      case _MenuAction.clearEntries:
        _confirmClearEntries();
      case _MenuAction.clearFilter:
        ref.read(hookTracerProvider.notifier).clearFilter();
    }
  }

  void _confirmClearEntries() {
    showDialog(
      context: context,
      builder: (ctx) => AlertDialog(
        title: const Text('清空 Trace'),
        content: const Text('确定要清空所有 trace 条目吗？'),
        actions: [
          TextButton(
            onPressed: () => Navigator.of(ctx).pop(),
            child: const Text('取消'),
          ),
          FilledButton(
            onPressed: () {
              ref.read(hookTracerProvider.notifier).clearEntries();
              Navigator.of(ctx).pop();
            },
            child: const Text('清空'),
          ),
        ],
      ),
    );
  }

  void _showExportDialog(BuildContext context) {
    showDialog(
      context: context,
      builder: (ctx) => _ExportDialog(
        onExport: (format) async {
          final content =
              await ref.read(hookTracerProvider.notifier).exportTraces(format);
          if (!mounted) return;
          Navigator.of(ctx).pop();
          // Copy to clipboard and show confirmation
          await Clipboard.setData(ClipboardData(text: content));
          if (!mounted) return;
          ScaffoldMessenger.of(context).showSnackBar(
            SnackBar(
              content: Text(
                '已复制 ${format == TraceExportFormat.json ? "JSON" : "文本"} 到剪贴板'
                ' (${ref.read(hookTracerProvider).filteredEntries.length} 条)',
              ),
            ),
          );
        },
      ),
    );
  }

  void _showAddBreakpointDialog(BuildContext context) {
    showModalBottomSheet(
      context: context,
      isScrollControlled: true,
      useSafeArea: true,
      builder: (ctx) => _AddBreakpointSheet(
        onSave: (hookPoint, condition, description) async {
          await ref.read(breakpointManagerProvider.notifier).addBreakpoint(
                hookPoint: hookPoint,
                condition: condition,
                description: description,
              );
          if (mounted) Navigator.of(ctx).pop();
        },
      ),
    );
  }

  void _showBreakpointHitDialog(
      BuildContext context, BreakpointHitEvent hitEvent) {
    showDialog(
      context: context,
      barrierDismissible: false,
      builder: (ctx) => _BreakpointHitDialog(hitEvent: hitEvent),
    );
  }
}

enum _MenuAction { clearEntries, clearFilter }


// ─────────────────────────────────────────────────────────────────────────────
// Trace List Tab
// ─────────────────────────────────────────────────────────────────────────────

class _TraceListTab extends ConsumerWidget {
  const _TraceListTab({required this.tracerState});

  final HookTracerState tracerState;

  @override
  Widget build(BuildContext context, WidgetRef ref) {
    final theme = Theme.of(context);
    final colorScheme = theme.colorScheme;

    return Column(
      children: [
        // Filter bar
        _FilterBar(
          filter: tracerState.filter,
          uniqueApps: tracerState.uniqueTargetApps,
          uniqueHookPoints: tracerState.uniqueHookPoints,
          uniqueCallerClasses: tracerState.uniqueCallerClasses,
          onFilterChanged: (filter) {
            ref.read(hookTracerProvider.notifier).setFilter(filter);
          },
        ),
        // Status bar
        _TracerStatusBar(
          isEnabled: tracerState.isEnabled,
          isPaused: tracerState.isPaused,
          totalReceived: tracerState.totalEntriesReceived,
          displayedCount: tracerState.filteredEntries.length,
          bufferCount: tracerState.entries.length,
        ),
        // Trace list
        Expanded(
          child: tracerState.isLoading
              ? const Center(child: CircularProgressIndicator())
              : tracerState.filteredEntries.isEmpty
                  ? _EmptyTraceState(isEnabled: tracerState.isEnabled)
                  : ListView.builder(
                      padding: const EdgeInsets.only(bottom: 16),
                      itemCount: tracerState.filteredEntries.length,
                      itemBuilder: (context, index) {
                        final entry = tracerState.filteredEntries[index];
                        return _TraceEntryTile(
                          entry: entry,
                          onTap: () => _showTraceDetail(context, entry),
                        );
                      },
                    ),
        ),
      ],
    );
  }

  void _showTraceDetail(BuildContext context, TraceEntry entry) {
    showModalBottomSheet(
      context: context,
      isScrollControlled: true,
      useSafeArea: true,
      builder: (ctx) => _TraceDetailSheet(entry: entry),
    );
  }
}

// ─────────────────────────────────────────────────────────────────────────────
// Filter Bar
// ─────────────────────────────────────────────────────────────────────────────

class _FilterBar extends StatelessWidget {
  const _FilterBar({
    required this.filter,
    required this.uniqueApps,
    required this.uniqueHookPoints,
    required this.uniqueCallerClasses,
    required this.onFilterChanged,
  });

  final TraceFilter filter;
  final Set<String> uniqueApps;
  final Set<String> uniqueHookPoints;
  final Set<String> uniqueCallerClasses;
  final ValueChanged<TraceFilter> onFilterChanged;

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    final colorScheme = theme.colorScheme;

    return Container(
      padding: const EdgeInsets.symmetric(horizontal: 12, vertical: 8),
      decoration: BoxDecoration(
        color: colorScheme.surfaceContainerLow,
        border: Border(
          bottom: BorderSide(color: colorScheme.outlineVariant, width: 0.5),
        ),
      ),
      child: SingleChildScrollView(
        scrollDirection: Axis.horizontal,
        child: Row(
          children: [
            Icon(Icons.filter_list, size: 18, color: colorScheme.primary),
            const SizedBox(width: 8),
            // Target App filter
            _FilterChip(
              label: '应用',
              value: filter.targetApp,
              options: uniqueApps.toList()..sort(),
              onSelected: (value) {
                onFilterChanged(filter.copyWith(targetApp: value));
              },
              onCleared: () {
                onFilterChanged(TraceFilter(
                  hookPoint: filter.hookPoint,
                  callerClass: filter.callerClass,
                ));
              },
            ),
            const SizedBox(width: 8),
            // Hook Point filter
            _FilterChip(
              label: 'Hook 点',
              value: filter.hookPoint,
              options: uniqueHookPoints.toList()..sort(),
              onSelected: (value) {
                onFilterChanged(filter.copyWith(hookPoint: value));
              },
              onCleared: () {
                onFilterChanged(TraceFilter(
                  targetApp: filter.targetApp,
                  callerClass: filter.callerClass,
                ));
              },
            ),
            const SizedBox(width: 8),
            // Caller Class filter
            _FilterChip(
              label: '调用方',
              value: filter.callerClass,
              options: uniqueCallerClasses.toList()..sort(),
              onSelected: (value) {
                onFilterChanged(filter.copyWith(callerClass: value));
              },
              onCleared: () {
                onFilterChanged(TraceFilter(
                  targetApp: filter.targetApp,
                  hookPoint: filter.hookPoint,
                ));
              },
            ),
          ],
        ),
      ),
    );
  }
}

/// Individual filter chip with dropdown selection.
class _FilterChip extends StatelessWidget {
  const _FilterChip({
    required this.label,
    required this.value,
    required this.options,
    required this.onSelected,
    required this.onCleared,
  });

  final String label;
  final String? value;
  final List<String> options;
  final ValueChanged<String> onSelected;
  final VoidCallback onCleared;

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    final colorScheme = theme.colorScheme;
    final isActive = value != null && value!.isNotEmpty;

    return InputChip(
      label: Text(
        isActive ? _truncate(value!, 20) : label,
        style: theme.textTheme.labelSmall?.copyWith(
          color: isActive ? colorScheme.onPrimaryContainer : null,
        ),
      ),
      selected: isActive,
      showCheckmark: false,
      avatar: isActive
          ? null
          : Icon(Icons.arrow_drop_down, size: 18, color: colorScheme.primary),
      deleteIcon: isActive
          ? Icon(Icons.close, size: 14, color: colorScheme.onPrimaryContainer)
          : null,
      onDeleted: isActive ? onCleared : null,
      onPressed: () => _showFilterOptions(context),
      selectedColor: colorScheme.primaryContainer,
      visualDensity: VisualDensity.compact,
    );
  }

  void _showFilterOptions(BuildContext context) {
    final theme = Theme.of(context);

    if (options.isEmpty) {
      ScaffoldMessenger.of(context).showSnackBar(
        SnackBar(content: Text('暂无可选的$label')),
      );
      return;
    }

    showModalBottomSheet(
      context: context,
      builder: (ctx) => Column(
        mainAxisSize: MainAxisSize.min,
        children: [
          Padding(
            padding: const EdgeInsets.all(16),
            child: Text(
              '选择$label',
              style: theme.textTheme.titleMedium,
            ),
          ),
          const Divider(height: 1),
          Flexible(
            child: ListView.builder(
              shrinkWrap: true,
              itemCount: options.length,
              itemBuilder: (context, index) {
                final option = options[index];
                return ListTile(
                  title: Text(
                    option,
                    style: theme.textTheme.bodyMedium?.copyWith(
                      fontFamily: 'monospace',
                      fontSize: 12,
                    ),
                    maxLines: 1,
                    overflow: TextOverflow.ellipsis,
                  ),
                  selected: option == value,
                  onTap: () {
                    onSelected(option);
                    Navigator.of(ctx).pop();
                  },
                );
              },
            ),
          ),
          const SizedBox(height: 16),
        ],
      ),
    );
  }

  String _truncate(String text, int maxLength) {
    if (text.length <= maxLength) return text;
    return '${text.substring(0, maxLength)}…';
  }
}

// ─────────────────────────────────────────────────────────────────────────────
// Tracer Status Bar
// ─────────────────────────────────────────────────────────────────────────────

class _TracerStatusBar extends StatelessWidget {
  const _TracerStatusBar({
    required this.isEnabled,
    required this.isPaused,
    required this.totalReceived,
    required this.displayedCount,
    required this.bufferCount,
  });

  final bool isEnabled;
  final bool isPaused;
  final int totalReceived;
  final int displayedCount;
  final int bufferCount;

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    final colorScheme = theme.colorScheme;

    final Color statusColor;
    final String statusText;
    final IconData statusIcon;

    if (!isEnabled) {
      statusColor = colorScheme.onSurfaceVariant;
      statusText = '已禁用';
      statusIcon = Icons.stop_circle_outlined;
    } else if (isPaused) {
      statusColor = Colors.orange;
      statusText = '已暂停';
      statusIcon = Icons.pause_circle_outlined;
    } else {
      statusColor = Colors.green;
      statusText = '录制中';
      statusIcon = Icons.fiber_manual_record;
    }

    return Container(
      width: double.infinity,
      padding: const EdgeInsets.symmetric(horizontal: 12, vertical: 6),
      decoration: BoxDecoration(
        color: statusColor.withOpacity(0.08),
        border: Border(
          bottom: BorderSide(color: colorScheme.outlineVariant, width: 0.5),
        ),
      ),
      child: Row(
        children: [
          Icon(statusIcon, size: 12, color: statusColor),
          const SizedBox(width: 6),
          Text(
            statusText,
            style: theme.textTheme.labelSmall?.copyWith(
              color: statusColor,
              fontWeight: FontWeight.w600,
            ),
          ),
          const Spacer(),
          Text(
            '显示: $displayedCount',
            style: theme.textTheme.labelSmall?.copyWith(
              color: colorScheme.onSurfaceVariant,
            ),
          ),
          const SizedBox(width: 12),
          Text(
            '缓冲: $bufferCount',
            style: theme.textTheme.labelSmall?.copyWith(
              color: colorScheme.onSurfaceVariant,
            ),
          ),
          const SizedBox(width: 12),
          Text(
            '总计: $totalReceived',
            style: theme.textTheme.labelSmall?.copyWith(
              color: colorScheme.onSurfaceVariant,
            ),
          ),
        ],
      ),
    );
  }
}


// ─────────────────────────────────────────────────────────────────────────────
// Trace Entry Tile
// ─────────────────────────────────────────────────────────────────────────────

class _TraceEntryTile extends StatelessWidget {
  const _TraceEntryTile({
    required this.entry,
    required this.onTap,
  });

  final TraceEntry entry;
  final VoidCallback onTap;

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    final colorScheme = theme.colorScheme;

    return InkWell(
      onTap: onTap,
      child: Container(
        padding: const EdgeInsets.symmetric(horizontal: 12, vertical: 8),
        decoration: BoxDecoration(
          border: Border(
            bottom: BorderSide(
              color: colorScheme.outlineVariant.withOpacity(0.3),
              width: 0.5,
            ),
          ),
        ),
        child: Row(
          crossAxisAlignment: CrossAxisAlignment.start,
          children: [
            // Timestamp column
            SizedBox(
              width: 56,
              child: Text(
                _formatTime(entry.timestamp),
                style: theme.textTheme.labelSmall?.copyWith(
                  fontFamily: 'monospace',
                  fontSize: 10,
                  color: colorScheme.onSurfaceVariant,
                ),
              ),
            ),
            const SizedBox(width: 8),
            // Main content
            Expanded(
              child: Column(
                crossAxisAlignment: CrossAxisAlignment.start,
                children: [
                  // Hook point
                  Text(
                    entry.hookPoint,
                    style: theme.textTheme.bodySmall?.copyWith(
                      fontFamily: 'monospace',
                      fontWeight: FontWeight.w600,
                      color: colorScheme.primary,
                    ),
                    maxLines: 1,
                    overflow: TextOverflow.ellipsis,
                  ),
                  const SizedBox(height: 2),
                  // Caller info
                  Row(
                    children: [
                      Icon(Icons.call_made,
                          size: 10, color: colorScheme.onSurfaceVariant),
                      const SizedBox(width: 4),
                      Expanded(
                        child: Text(
                          '${entry.callerClass}.${entry.callerMethod}',
                          style: theme.textTheme.labelSmall?.copyWith(
                            fontFamily: 'monospace',
                            fontSize: 10,
                            color: colorScheme.onSurfaceVariant,
                          ),
                          maxLines: 1,
                          overflow: TextOverflow.ellipsis,
                        ),
                      ),
                    ],
                  ),
                  // Params / Return summary
                  if (entry.paramsSummary != null ||
                      entry.returnValueSummary != null) ...[
                    const SizedBox(height: 2),
                    Row(
                      children: [
                        if (entry.paramsSummary != null) ...[
                          _MiniTag(
                            label: 'P',
                            value: entry.paramsSummary!,
                            color: Colors.blue,
                          ),
                          const SizedBox(width: 6),
                        ],
                        if (entry.returnValueSummary != null)
                          _MiniTag(
                            label: 'R',
                            value: entry.returnValueSummary!,
                            color: Colors.green,
                          ),
                      ],
                    ),
                  ],
                ],
              ),
            ),
            const SizedBox(width: 8),
            // App badge
            Container(
              padding: const EdgeInsets.symmetric(horizontal: 4, vertical: 2),
              decoration: BoxDecoration(
                color: colorScheme.tertiaryContainer.withOpacity(0.5),
                borderRadius: BorderRadius.circular(4),
              ),
              child: Text(
                _shortAppName(entry.targetApp),
                style: theme.textTheme.labelSmall?.copyWith(
                  fontSize: 9,
                  color: colorScheme.onTertiaryContainer,
                ),
              ),
            ),
          ],
        ),
      ),
    );
  }

  String _formatTime(DateTime time) {
    return '${time.hour.toString().padLeft(2, '0')}:'
        '${time.minute.toString().padLeft(2, '0')}:'
        '${time.second.toString().padLeft(2, '0')}.'
        '${time.millisecond.toString().padLeft(3, '0')}';
  }

  String _shortAppName(String packageName) {
    final parts = packageName.split('.');
    if (parts.length >= 2) {
      return parts.last;
    }
    return packageName;
  }
}

/// Mini tag for params/return value summary.
class _MiniTag extends StatelessWidget {
  const _MiniTag({
    required this.label,
    required this.value,
    required this.color,
  });

  final String label;
  final String value;
  final Color color;

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);

    return Flexible(
      child: Row(
        mainAxisSize: MainAxisSize.min,
        children: [
          Container(
            padding: const EdgeInsets.symmetric(horizontal: 3, vertical: 1),
            decoration: BoxDecoration(
              color: color.withOpacity(0.15),
              borderRadius: BorderRadius.circular(2),
            ),
            child: Text(
              label,
              style: theme.textTheme.labelSmall?.copyWith(
                fontSize: 8,
                fontWeight: FontWeight.bold,
                color: color,
              ),
            ),
          ),
          const SizedBox(width: 3),
          Flexible(
            child: Text(
              value,
              style: theme.textTheme.labelSmall?.copyWith(
                fontSize: 9,
                fontFamily: 'monospace',
                color: theme.colorScheme.onSurfaceVariant,
              ),
              maxLines: 1,
              overflow: TextOverflow.ellipsis,
            ),
          ),
        ],
      ),
    );
  }
}

// ─────────────────────────────────────────────────────────────────────────────
// Empty Trace State
// ─────────────────────────────────────────────────────────────────────────────

class _EmptyTraceState extends StatelessWidget {
  const _EmptyTraceState({required this.isEnabled});

  final bool isEnabled;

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
              isEnabled ? Icons.hourglass_empty : Icons.bug_report_outlined,
              size: 64,
              color: colorScheme.onSurfaceVariant.withOpacity(0.5),
            ),
            const SizedBox(height: 16),
            Text(
              isEnabled ? '等待 Hook 调用...' : 'Hook Tracer 未启用',
              style: theme.textTheme.titleMedium?.copyWith(
                color: colorScheme.onSurfaceVariant,
              ),
            ),
            const SizedBox(height: 8),
            Text(
              isEnabled
                  ? '当目标应用触发 Hook 时，trace 条目将实时显示在这里'
                  : '启用 Hook Tracer 后，可实时查看所有 Hook 调用',
              style: theme.textTheme.bodyMedium?.copyWith(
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

// ─────────────────────────────────────────────────────────────────────────────
// Trace Detail Sheet
// ─────────────────────────────────────────────────────────────────────────────

/// Bottom sheet showing full trace entry details.
class _TraceDetailSheet extends StatelessWidget {
  const _TraceDetailSheet({required this.entry});

  final TraceEntry entry;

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
                  Icon(Icons.info_outline, color: colorScheme.primary),
                  const SizedBox(width: 8),
                  Expanded(
                    child: Text(
                      'Trace 详情',
                      style: theme.textTheme.titleMedium,
                    ),
                  ),
                  IconButton(
                    icon: const Icon(Icons.copy),
                    tooltip: '复制全部',
                    onPressed: () => _copyAll(context),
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
                  _DetailSection(
                    title: '基本信息',
                    children: [
                      _DetailRow(label: '时间', value: entry.timestamp.toIso8601String()),
                      _DetailRow(label: '目标应用', value: entry.targetApp),
                      _DetailRow(label: 'Hook 点', value: entry.hookPoint),
                      _DetailRow(
                        label: '调用方',
                        value: '${entry.callerClass}.${entry.callerMethod}',
                      ),
                      if (entry.threadName != null)
                        _DetailRow(label: '线程', value: entry.threadName!),
                    ],
                  ),
                  const SizedBox(height: 16),
                  if (entry.paramsJson != null) ...[
                    _DetailSection(
                      title: '参数 (JSON)',
                      children: [
                        _CodeBlock(content: _formatJson(entry.paramsJson!)),
                      ],
                    ),
                    const SizedBox(height: 16),
                  ],
                  if (entry.returnValueJson != null) ...[
                    _DetailSection(
                      title: '返回值',
                      children: [
                        _CodeBlock(content: _formatJson(entry.returnValueJson!)),
                      ],
                    ),
                    const SizedBox(height: 16),
                  ],
                  if (entry.fullStackTrace != null) ...[
                    _DetailSection(
                      title: '完整堆栈',
                      children: [
                        _CodeBlock(content: entry.fullStackTrace!),
                      ],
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

  void _copyAll(BuildContext context) {
    final buffer = StringBuffer();
    buffer.writeln('Time: ${entry.timestamp.toIso8601String()}');
    buffer.writeln('App: ${entry.targetApp}');
    buffer.writeln('Hook: ${entry.hookPoint}');
    buffer.writeln('Caller: ${entry.callerClass}.${entry.callerMethod}');
    if (entry.threadName != null) buffer.writeln('Thread: ${entry.threadName}');
    if (entry.paramsJson != null) {
      buffer.writeln('Params: ${entry.paramsJson}');
    }
    if (entry.returnValueJson != null) {
      buffer.writeln('Return: ${entry.returnValueJson}');
    }
    if (entry.fullStackTrace != null) {
      buffer.writeln('Stack Trace:');
      buffer.writeln(entry.fullStackTrace);
    }

    Clipboard.setData(ClipboardData(text: buffer.toString()));
    ScaffoldMessenger.of(context).showSnackBar(
      const SnackBar(content: Text('已复制到剪贴板')),
    );
  }

  String _formatJson(String jsonStr) {
    try {
      final decoded = jsonDecode(jsonStr);
      return const JsonEncoder.withIndent('  ').convert(decoded);
    } catch (_) {
      return jsonStr;
    }
  }
}

/// Section header for detail view.
class _DetailSection extends StatelessWidget {
  const _DetailSection({required this.title, required this.children});

  final String title;
  final List<Widget> children;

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
            color: colorScheme.primary,
            fontWeight: FontWeight.w600,
          ),
        ),
        const SizedBox(height: 8),
        ...children,
      ],
    );
  }
}

/// Key-value row in detail view.
class _DetailRow extends StatelessWidget {
  const _DetailRow({required this.label, required this.value});

  final String label;
  final String value;

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    final colorScheme = theme.colorScheme;

    return Padding(
      padding: const EdgeInsets.only(bottom: 6),
      child: Row(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          SizedBox(
            width: 72,
            child: Text(
              label,
              style: theme.textTheme.bodySmall?.copyWith(
                color: colorScheme.onSurfaceVariant,
                fontWeight: FontWeight.w500,
              ),
            ),
          ),
          Expanded(
            child: SelectableText(
              value,
              style: theme.textTheme.bodySmall?.copyWith(
                fontFamily: 'monospace',
              ),
            ),
          ),
        ],
      ),
    );
  }
}

/// Code block for JSON / stack trace display.
class _CodeBlock extends StatelessWidget {
  const _CodeBlock({required this.content});

  final String content;

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    final colorScheme = theme.colorScheme;

    return Container(
      width: double.infinity,
      padding: const EdgeInsets.all(12),
      decoration: BoxDecoration(
        color: colorScheme.surfaceContainerHighest,
        borderRadius: BorderRadius.circular(8),
        border: Border.all(color: colorScheme.outlineVariant, width: 0.5),
      ),
      child: SelectableText(
        content,
        style: theme.textTheme.bodySmall?.copyWith(
          fontFamily: 'monospace',
          fontSize: 11,
          height: 1.5,
        ),
      ),
    );
  }
}


// ─────────────────────────────────────────────────────────────────────────────
// Breakpoint Manager Tab
// ─────────────────────────────────────────────────────────────────────────────

class _BreakpointManagerTab extends ConsumerWidget {
  const _BreakpointManagerTab();

  @override
  Widget build(BuildContext context, WidgetRef ref) {
    final theme = Theme.of(context);
    final colorScheme = theme.colorScheme;
    final bpState = ref.watch(breakpointManagerProvider);

    if (bpState.isLoading) {
      return const Center(child: CircularProgressIndicator());
    }

    if (bpState.breakpoints.isEmpty) {
      return Center(
        child: Padding(
          padding: const EdgeInsets.all(32),
          child: Column(
            mainAxisAlignment: MainAxisAlignment.center,
            children: [
              Icon(
                Icons.bug_report_outlined,
                size: 64,
                color: colorScheme.onSurfaceVariant.withOpacity(0.5),
              ),
              const SizedBox(height: 16),
              Text(
                '暂无条件断点',
                style: theme.textTheme.titleMedium?.copyWith(
                  color: colorScheme.onSurfaceVariant,
                ),
              ),
              const SizedBox(height: 8),
              Text(
                '添加条件断点后，当满足条件的 Hook 调用发生时，\n目标调用将被冻结等待你的操作',
                style: theme.textTheme.bodyMedium?.copyWith(
                  color: colorScheme.onSurfaceVariant.withOpacity(0.7),
                ),
                textAlign: TextAlign.center,
              ),
            ],
          ),
        ),
      );
    }

    return ListView.builder(
      padding: const EdgeInsets.only(left: 16, right: 16, top: 8, bottom: 88),
      itemCount: bpState.breakpoints.length,
      itemBuilder: (context, index) {
        final bp = bpState.breakpoints[index];
        return _BreakpointTile(
          breakpoint: bp,
          onToggle: (enabled) {
            ref
                .read(breakpointManagerProvider.notifier)
                .toggleBreakpoint(bp.id, enabled);
          },
          onDelete: () => _confirmDelete(context, ref, bp),
        );
      },
    );
  }

  Future<void> _confirmDelete(
    BuildContext context,
    WidgetRef ref,
    ConditionalBreakpoint bp,
  ) async {
    final confirmed = await showDialog<bool>(
      context: context,
      builder: (ctx) => AlertDialog(
        icon: const Icon(Icons.warning_amber_rounded),
        title: const Text('删除断点'),
        content: Text('确定要删除断点 "${bp.hookPoint}" 吗？'),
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
            child: const Text('删除'),
          ),
        ],
      ),
    );

    if (confirmed == true) {
      await ref
          .read(breakpointManagerProvider.notifier)
          .removeBreakpoint(bp.id);
    }
  }
}

/// Individual breakpoint list tile.
class _BreakpointTile extends StatelessWidget {
  const _BreakpointTile({
    required this.breakpoint,
    required this.onToggle,
    required this.onDelete,
  });

  final ConditionalBreakpoint breakpoint;
  final ValueChanged<bool> onToggle;
  final VoidCallback onDelete;

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    final colorScheme = theme.colorScheme;

    return Padding(
      padding: const EdgeInsets.symmetric(vertical: 4),
      child: Card(
        color: breakpoint.enabled
            ? null
            : colorScheme.surfaceContainerHighest.withOpacity(0.5),
        child: Padding(
          padding: const EdgeInsets.symmetric(horizontal: 16, vertical: 12),
          child: Row(
            children: [
              // Breakpoint icon
              Container(
                width: 40,
                height: 40,
                decoration: BoxDecoration(
                  color: (breakpoint.enabled ? Colors.red : Colors.grey)
                      .withOpacity(0.12),
                  borderRadius: BorderRadius.circular(10),
                ),
                child: Icon(
                  Icons.adjust,
                  color: breakpoint.enabled ? Colors.red : Colors.grey,
                  size: 22,
                ),
              ),
              const SizedBox(width: 12),
              // Breakpoint info
              Expanded(
                child: Column(
                  crossAxisAlignment: CrossAxisAlignment.start,
                  children: [
                    Text(
                      breakpoint.hookPoint,
                      style: theme.textTheme.titleSmall?.copyWith(
                        fontFamily: 'monospace',
                        fontWeight: FontWeight.w500,
                        color: breakpoint.enabled
                            ? null
                            : colorScheme.onSurfaceVariant,
                      ),
                      maxLines: 1,
                      overflow: TextOverflow.ellipsis,
                    ),
                    const SizedBox(height: 4),
                    Row(
                      children: [
                        Icon(Icons.code, size: 12, color: colorScheme.onSurfaceVariant),
                        const SizedBox(width: 4),
                        Expanded(
                          child: Text(
                            breakpoint.condition,
                            style: theme.textTheme.bodySmall?.copyWith(
                              fontFamily: 'monospace',
                              fontSize: 11,
                              color: colorScheme.onSurfaceVariant,
                            ),
                            maxLines: 1,
                            overflow: TextOverflow.ellipsis,
                          ),
                        ),
                      ],
                    ),
                    if (breakpoint.description != null) ...[
                      const SizedBox(height: 2),
                      Text(
                        breakpoint.description!,
                        style: theme.textTheme.labelSmall?.copyWith(
                          color: colorScheme.onSurfaceVariant.withOpacity(0.7),
                        ),
                        maxLines: 1,
                        overflow: TextOverflow.ellipsis,
                      ),
                    ],
                    if (breakpoint.hitCount > 0) ...[
                      const SizedBox(height: 4),
                      Container(
                        padding: const EdgeInsets.symmetric(
                            horizontal: 6, vertical: 2),
                        decoration: BoxDecoration(
                          color: Colors.orange.withOpacity(0.12),
                          borderRadius: BorderRadius.circular(4),
                        ),
                        child: Text(
                          '命中 ${breakpoint.hitCount} 次',
                          style: theme.textTheme.labelSmall?.copyWith(
                            color: Colors.orange.shade700,
                            fontSize: 10,
                          ),
                        ),
                      ),
                    ],
                  ],
                ),
              ),
              const SizedBox(width: 8),
              // Actions
              Column(
                mainAxisSize: MainAxisSize.min,
                children: [
                  Switch(
                    value: breakpoint.enabled,
                    onChanged: onToggle,
                  ),
                  IconButton(
                    icon: Icon(Icons.delete_outline,
                        size: 20, color: colorScheme.error),
                    tooltip: '删除',
                    onPressed: onDelete,
                    constraints: const BoxConstraints(
                      minWidth: 32,
                      minHeight: 32,
                    ),
                    padding: EdgeInsets.zero,
                  ),
                ],
              ),
            ],
          ),
        ),
      ),
    );
  }
}

// ─────────────────────────────────────────────────────────────────────────────
// Add Breakpoint Sheet
// ─────────────────────────────────────────────────────────────────────────────

class _AddBreakpointSheet extends StatefulWidget {
  const _AddBreakpointSheet({required this.onSave});

  final Future<void> Function(
      String hookPoint, String condition, String? description) onSave;

  @override
  State<_AddBreakpointSheet> createState() => _AddBreakpointSheetState();
}

class _AddBreakpointSheetState extends State<_AddBreakpointSheet> {
  final _formKey = GlobalKey<FormState>();
  final _hookPointController = TextEditingController();
  final _conditionController = TextEditingController();
  final _descriptionController = TextEditingController();
  bool _isSaving = false;

  @override
  void dispose() {
    _hookPointController.dispose();
    _conditionController.dispose();
    _descriptionController.dispose();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    final colorScheme = theme.colorScheme;

    return Padding(
      padding: EdgeInsets.only(
        left: 16,
        right: 16,
        top: 16,
        bottom: MediaQuery.of(context).viewInsets.bottom + 16,
      ),
      child: Form(
        key: _formKey,
        child: Column(
          mainAxisSize: MainAxisSize.min,
          crossAxisAlignment: CrossAxisAlignment.start,
          children: [
            // Header
            Row(
              children: [
                Icon(Icons.add_circle_outline, color: colorScheme.primary),
                const SizedBox(width: 8),
                Text('添加条件断点', style: theme.textTheme.titleMedium),
              ],
            ),
            const SizedBox(height: 20),
            // Hook Point field
            TextFormField(
              controller: _hookPointController,
              decoration: const InputDecoration(
                labelText: 'Hook 点 *',
                hintText: '例: android.os.Build.MODEL',
                prefixIcon: Icon(Icons.gps_fixed),
                border: OutlineInputBorder(),
              ),
              style: const TextStyle(fontFamily: 'monospace', fontSize: 13),
              validator: (value) {
                if (value == null || value.trim().isEmpty) {
                  return '请输入 Hook 点';
                }
                return null;
              },
            ),
            const SizedBox(height: 16),
            // Condition field
            TextFormField(
              controller: _conditionController,
              decoration: const InputDecoration(
                labelText: '条件表达式 *',
                hintText: "例: callerClass.contains('com.target')",
                prefixIcon: Icon(Icons.code),
                border: OutlineInputBorder(),
              ),
              style: const TextStyle(fontFamily: 'monospace', fontSize: 13),
              maxLines: 2,
              validator: (value) {
                if (value == null || value.trim().isEmpty) {
                  return '请输入条件表达式';
                }
                return null;
              },
            ),
            const SizedBox(height: 16),
            // Description field (optional)
            TextFormField(
              controller: _descriptionController,
              decoration: const InputDecoration(
                labelText: '描述 (可选)',
                hintText: '断点用途说明',
                prefixIcon: Icon(Icons.description_outlined),
                border: OutlineInputBorder(),
              ),
            ),
            const SizedBox(height: 12),
            // Help text
            Container(
              padding: const EdgeInsets.all(10),
              decoration: BoxDecoration(
                color: colorScheme.surfaceContainerHighest,
                borderRadius: BorderRadius.circular(8),
              ),
              child: Row(
                crossAxisAlignment: CrossAxisAlignment.start,
                children: [
                  Icon(Icons.info_outline,
                      size: 16, color: colorScheme.onSurfaceVariant),
                  const SizedBox(width: 8),
                  Expanded(
                    child: Text(
                      '条件表达式可使用变量: callerClass, callerMethod, '
                      'targetApp, hookPoint, params, returnValue',
                      style: theme.textTheme.bodySmall?.copyWith(
                        color: colorScheme.onSurfaceVariant,
                      ),
                    ),
                  ),
                ],
              ),
            ),
            const SizedBox(height: 20),
            // Action buttons
            Row(
              mainAxisAlignment: MainAxisAlignment.end,
              children: [
                TextButton(
                  onPressed: () => Navigator.of(context).pop(),
                  child: const Text('取消'),
                ),
                const SizedBox(width: 12),
                FilledButton.icon(
                  onPressed: _isSaving ? null : _save,
                  icon: _isSaving
                      ? const SizedBox(
                          width: 16,
                          height: 16,
                          child: CircularProgressIndicator(strokeWidth: 2),
                        )
                      : const Icon(Icons.add),
                  label: const Text('添加'),
                ),
              ],
            ),
          ],
        ),
      ),
    );
  }

  Future<void> _save() async {
    if (!_formKey.currentState!.validate()) return;

    setState(() => _isSaving = true);
    await widget.onSave(
      _hookPointController.text.trim(),
      _conditionController.text.trim(),
      _descriptionController.text.trim().isEmpty
          ? null
          : _descriptionController.text.trim(),
    );
    if (mounted) setState(() => _isSaving = false);
  }
}


// ─────────────────────────────────────────────────────────────────────────────
// Breakpoint Hit Dialog
// ─────────────────────────────────────────────────────────────────────────────

/// Dialog shown when a conditional breakpoint is hit.
/// User can choose: Continue / Modify Return / Throw Exception.
class _BreakpointHitDialog extends ConsumerStatefulWidget {
  const _BreakpointHitDialog({required this.hitEvent});

  final BreakpointHitEvent hitEvent;

  @override
  ConsumerState<_BreakpointHitDialog> createState() =>
      _BreakpointHitDialogState();
}

class _BreakpointHitDialogState extends ConsumerState<_BreakpointHitDialog> {
  final _modifyReturnController = TextEditingController();
  final _exceptionController = TextEditingController();
  bool _isResponding = false;

  @override
  void dispose() {
    _modifyReturnController.dispose();
    _exceptionController.dispose();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    final colorScheme = theme.colorScheme;
    final entry = widget.hitEvent.traceEntry;

    return AlertDialog(
      icon: Icon(Icons.pause_circle_filled, color: Colors.red, size: 36),
      title: const Text('断点命中'),
      content: SizedBox(
        width: double.maxFinite,
        child: SingleChildScrollView(
          child: Column(
            mainAxisSize: MainAxisSize.min,
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              // Hit info
              Container(
                width: double.infinity,
                padding: const EdgeInsets.all(12),
                decoration: BoxDecoration(
                  color: Colors.red.withOpacity(0.08),
                  borderRadius: BorderRadius.circular(8),
                  border: Border.all(color: Colors.red.withOpacity(0.3)),
                ),
                child: Column(
                  crossAxisAlignment: CrossAxisAlignment.start,
                  children: [
                    Text(
                      '目标调用已冻结',
                      style: theme.textTheme.titleSmall?.copyWith(
                        color: Colors.red.shade700,
                        fontWeight: FontWeight.w600,
                      ),
                    ),
                    const SizedBox(height: 8),
                    _HitInfoRow(label: 'Hook', value: entry.hookPoint),
                    _HitInfoRow(label: '应用', value: entry.targetApp),
                    _HitInfoRow(
                      label: '调用方',
                      value: '${entry.callerClass}.${entry.callerMethod}',
                    ),
                    if (entry.paramsSummary != null)
                      _HitInfoRow(label: '参数', value: entry.paramsSummary!),
                    if (entry.returnValueSummary != null)
                      _HitInfoRow(
                          label: '返回值', value: entry.returnValueSummary!),
                  ],
                ),
              ),
              const SizedBox(height: 16),
              // Modify return value input
              Text(
                '修改返回值 (可选)',
                style: theme.textTheme.labelMedium?.copyWith(
                  color: colorScheme.onSurfaceVariant,
                ),
              ),
              const SizedBox(height: 6),
              TextField(
                controller: _modifyReturnController,
                decoration: const InputDecoration(
                  hintText: '输入新的返回值 (JSON)',
                  border: OutlineInputBorder(),
                  isDense: true,
                ),
                style: const TextStyle(fontFamily: 'monospace', fontSize: 12),
                maxLines: 2,
              ),
              const SizedBox(height: 12),
              // Exception message input
              Text(
                '异常消息 (可选)',
                style: theme.textTheme.labelMedium?.copyWith(
                  color: colorScheme.onSurfaceVariant,
                ),
              ),
              const SizedBox(height: 6),
              TextField(
                controller: _exceptionController,
                decoration: const InputDecoration(
                  hintText: '输入要抛出的异常消息',
                  border: OutlineInputBorder(),
                  isDense: true,
                ),
                style: const TextStyle(fontFamily: 'monospace', fontSize: 12),
              ),
            ],
          ),
        ),
      ),
      actions: [
        // Continue execution
        TextButton.icon(
          onPressed: _isResponding ? null : () => _respond(BreakpointAction.continueExecution),
          icon: const Icon(Icons.play_arrow, size: 18),
          label: const Text('放行'),
        ),
        // Modify return value
        FilledButton.tonalIcon(
          onPressed: _isResponding || _modifyReturnController.text.isEmpty
              ? null
              : () => _respond(BreakpointAction.modifyReturn),
          icon: const Icon(Icons.edit, size: 18),
          label: const Text('修改返回'),
        ),
        // Throw exception
        FilledButton.icon(
          onPressed: _isResponding || _exceptionController.text.isEmpty
              ? null
              : () => _respond(BreakpointAction.throwException),
          icon: const Icon(Icons.error_outline, size: 18),
          label: const Text('抛异常'),
          style: FilledButton.styleFrom(
            backgroundColor: theme.colorScheme.error,
          ),
        ),
      ],
      actionsAlignment: MainAxisAlignment.spaceEvenly,
      actionsPadding: const EdgeInsets.fromLTRB(16, 0, 16, 16),
    );
  }

  Future<void> _respond(BreakpointAction action) async {
    setState(() => _isResponding = true);

    await ref.read(breakpointManagerProvider.notifier).respondToBreakpointHit(
          action: action,
          modifiedReturnValue: action == BreakpointAction.modifyReturn
              ? _modifyReturnController.text.trim()
              : null,
          exceptionMessage: action == BreakpointAction.throwException
              ? _exceptionController.text.trim()
              : null,
        );

    if (mounted) {
      Navigator.of(context).pop();
    }
  }
}

/// Info row in breakpoint hit dialog.
class _HitInfoRow extends StatelessWidget {
  const _HitInfoRow({required this.label, required this.value});

  final String label;
  final String value;

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);

    return Padding(
      padding: const EdgeInsets.only(bottom: 4),
      child: Row(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          SizedBox(
            width: 48,
            child: Text(
              '$label:',
              style: theme.textTheme.labelSmall?.copyWith(
                color: Colors.red.shade400,
              ),
            ),
          ),
          Expanded(
            child: Text(
              value,
              style: theme.textTheme.labelSmall?.copyWith(
                fontFamily: 'monospace',
                fontSize: 11,
              ),
              maxLines: 2,
              overflow: TextOverflow.ellipsis,
            ),
          ),
        ],
      ),
    );
  }
}

// ─────────────────────────────────────────────────────────────────────────────
// Export Dialog
// ─────────────────────────────────────────────────────────────────────────────

class _ExportDialog extends StatelessWidget {
  const _ExportDialog({required this.onExport});

  final Future<void> Function(TraceExportFormat format) onExport;

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);

    return AlertDialog(
      icon: const Icon(Icons.file_download_outlined),
      title: const Text('导出 Trace'),
      content: const Text('选择导出格式。导出内容将复制到剪贴板。'),
      actions: [
        TextButton(
          onPressed: () => Navigator.of(context).pop(),
          child: const Text('取消'),
        ),
        OutlinedButton.icon(
          onPressed: () => onExport(TraceExportFormat.prettyText),
          icon: const Icon(Icons.text_snippet_outlined, size: 18),
          label: const Text('文本格式'),
        ),
        FilledButton.icon(
          onPressed: () => onExport(TraceExportFormat.json),
          icon: const Icon(Icons.data_object, size: 18),
          label: const Text('JSON'),
        ),
      ],
    );
  }
}
