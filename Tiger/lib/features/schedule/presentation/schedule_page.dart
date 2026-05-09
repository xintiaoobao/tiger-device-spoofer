import 'package:flutter/material.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';

import '../models/schedule_models.dart';
import '../providers/schedule_providers.dart';

/// Schedule Page - Cron rule editor + event triggers.
///
/// Features:
/// - Rule list with enable/disable toggle, last fired time, result status
/// - Create rule dialog with trigger type + action selector
/// - Cron expression builder with visual helper (分/时/日/月/周)
/// - "Test Rule" button for dry-run verification
/// - Execution history log viewer
///
/// Requirements: 26.1, 26.2, 26.3, 26.5, 26.6
class SchedulePage extends ConsumerStatefulWidget {
  const SchedulePage({super.key});

  @override
  ConsumerState<SchedulePage> createState() => _SchedulePageState();
}

class _SchedulePageState extends ConsumerState<SchedulePage>
    with SingleTickerProviderStateMixin {
  late final TabController _tabController;

  @override
  void initState() {
    super.initState();
    _tabController = TabController(length: 2, vsync: this);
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
    final listState = ref.watch(scheduleListProvider);

    // Listen for errors
    ref.listen<ScheduleListState>(scheduleListProvider, (prev, next) {
      if (next.error != null && prev?.error != next.error) {
        ScaffoldMessenger.of(context).showSnackBar(
          SnackBar(
            content: Text(next.error!),
            backgroundColor: colorScheme.error,
          ),
        );
        ref.read(scheduleListProvider.notifier).clearError();
      }
    });

    return Scaffold(
      appBar: AppBar(
        title: const Text('自动化调度'),
        bottom: TabBar(
          controller: _tabController,
          tabs: const [
            Tab(icon: Icon(Icons.rule), text: '规则'),
            Tab(icon: Icon(Icons.history), text: '执行历史'),
          ],
        ),
      ),
      body: TabBarView(
        controller: _tabController,
        children: [
          _RuleListTab(listState: listState),
          const _ExecutionHistoryTab(),
        ],
      ),
      floatingActionButton: FloatingActionButton.extended(
        onPressed: () => _showCreateRuleDialog(context),
        icon: const Icon(Icons.add),
        label: const Text('新建规则'),
      ),
    );
  }

  void _showCreateRuleDialog(BuildContext context) {
    showModalBottomSheet(
      context: context,
      isScrollControlled: true,
      useSafeArea: true,
      builder: (ctx) => _CreateEditRuleSheet(
        onSave: (rule) async {
          await ref.read(scheduleListProvider.notifier).createRule(rule);
          if (mounted) Navigator.of(ctx).pop();
        },
      ),
    );
  }
}

// ─────────────────────────────────────────────────────────────────────────────
// Rule List Tab
// ─────────────────────────────────────────────────────────────────────────────

class _RuleListTab extends ConsumerWidget {
  const _RuleListTab({required this.listState});

  final ScheduleListState listState;

  @override
  Widget build(BuildContext context, WidgetRef ref) {
    final theme = Theme.of(context);
    final colorScheme = theme.colorScheme;

    if (listState.isLoading && listState.rules.isEmpty) {
      return const Center(child: CircularProgressIndicator());
    }

    if (listState.rules.isEmpty) {
      return _EmptyRulesState(
        onCreateTap: () {
          showModalBottomSheet(
            context: context,
            isScrollControlled: true,
            useSafeArea: true,
            builder: (ctx) => _CreateEditRuleSheet(
              onSave: (rule) async {
                await ref.read(scheduleListProvider.notifier).createRule(rule);
                if (context.mounted) Navigator.of(ctx).pop();
              },
            ),
          );
        },
      );
    }

    return RefreshIndicator(
      onRefresh: () => ref.read(scheduleListProvider.notifier).loadRules(),
      child: ListView.builder(
        padding: const EdgeInsets.only(
          left: 16,
          right: 16,
          top: 8,
          bottom: 88,
        ),
        itemCount: listState.rules.length,
        itemBuilder: (context, index) {
          final rule = listState.rules[index];
          return _RuleListTile(
            rule: rule,
            onToggle: (enabled) {
              ref
                  .read(scheduleListProvider.notifier)
                  .toggleRule(rule.id, enabled);
            },
            onTap: () => _showEditRuleDialog(context, ref, rule),
            onTest: () => _testRule(context, ref, rule),
            onDelete: () => _confirmDelete(context, ref, rule),
          );
        },
      ),
    );
  }

  void _showEditRuleDialog(
      BuildContext context, WidgetRef ref, ScheduleRule rule) {
    showModalBottomSheet(
      context: context,
      isScrollControlled: true,
      useSafeArea: true,
      builder: (ctx) => _CreateEditRuleSheet(
        existingRule: rule,
        onSave: (updatedRule) async {
          await ref.read(scheduleListProvider.notifier).updateRule(updatedRule);
          if (context.mounted) Navigator.of(ctx).pop();
        },
      ),
    );
  }

  Future<void> _testRule(
      BuildContext context, WidgetRef ref, ScheduleRule rule) async {
    ref.read(testRuleProvider.notifier).testRule(rule.id);

    if (!context.mounted) return;

    showDialog(
      context: context,
      barrierDismissible: false,
      builder: (ctx) => _TestRuleDialog(ruleId: rule.id, ruleName: rule.name),
    );
  }

  Future<void> _confirmDelete(
      BuildContext context, WidgetRef ref, ScheduleRule rule) async {
    final confirmed = await showDialog<bool>(
      context: context,
      builder: (ctx) => AlertDialog(
        icon: const Icon(Icons.warning_amber_rounded),
        title: const Text('删除规则'),
        content: Text('确定要删除规则 "${rule.name}" 吗？\n此操作不可撤销。'),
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
      await ref.read(scheduleListProvider.notifier).deleteRule(rule.id);
    }
  }
}

// ─────────────────────────────────────────────────────────────────────────────
// Rule List Tile
// ─────────────────────────────────────────────────────────────────────────────

class _RuleListTile extends StatelessWidget {
  const _RuleListTile({
    required this.rule,
    required this.onToggle,
    required this.onTap,
    required this.onTest,
    required this.onDelete,
  });

  final ScheduleRule rule;
  final ValueChanged<bool> onToggle;
  final VoidCallback onTap;
  final VoidCallback onTest;
  final VoidCallback onDelete;

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    final colorScheme = theme.colorScheme;

    return Padding(
      padding: const EdgeInsets.symmetric(vertical: 4),
      child: Card(
        color: rule.enabled
            ? null
            : colorScheme.surfaceContainerHighest.withOpacity(0.5),
        child: InkWell(
          onTap: onTap,
          borderRadius: BorderRadius.circular(12),
          child: Padding(
            padding: const EdgeInsets.symmetric(horizontal: 16, vertical: 12),
            child: Row(
              children: [
                // Trigger type icon
                _TriggerIcon(triggerType: rule.triggerType),
                const SizedBox(width: 12),

                // Rule info
                Expanded(
                  child: Column(
                    crossAxisAlignment: CrossAxisAlignment.start,
                    children: [
                      Row(
                        children: [
                          Flexible(
                            child: Text(
                              rule.name,
                              style: theme.textTheme.titleSmall?.copyWith(
                                fontWeight: FontWeight.w500,
                                color: rule.enabled
                                    ? null
                                    : colorScheme.onSurfaceVariant,
                              ),
                              maxLines: 1,
                              overflow: TextOverflow.ellipsis,
                            ),
                          ),
                          const SizedBox(width: 8),
                          _ActionChip(actionType: rule.actionType),
                        ],
                      ),
                      const SizedBox(height: 4),
                      Row(
                        children: [
                          // Trigger description
                          Expanded(
                            child: Text(
                              _getTriggerDescription(rule),
                              style: theme.textTheme.bodySmall?.copyWith(
                                color: colorScheme.onSurfaceVariant,
                              ),
                              maxLines: 1,
                              overflow: TextOverflow.ellipsis,
                            ),
                          ),
                          // Last fired info
                          if (rule.lastFiredAt != null) ...[
                            const SizedBox(width: 8),
                            _LastFiredBadge(
                              lastFiredAt: rule.lastFiredAt!,
                              status: rule.lastResult,
                            ),
                          ],
                        ],
                      ),
                    ],
                  ),
                ),

                const SizedBox(width: 8),

                // Actions
                Column(
                  mainAxisSize: MainAxisSize.min,
                  children: [
                    Switch(
                      value: rule.enabled,
                      onChanged: onToggle,
                    ),
                    Row(
                      mainAxisSize: MainAxisSize.min,
                      children: [
                        IconButton(
                          icon: const Icon(Icons.play_circle_outline, size: 20),
                          tooltip: '测试规则',
                          onPressed: onTest,
                          constraints: const BoxConstraints(
                            minWidth: 32,
                            minHeight: 32,
                          ),
                          padding: EdgeInsets.zero,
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
              ],
            ),
          ),
        ),
      ),
    );
  }

  String _getTriggerDescription(ScheduleRule rule) {
    switch (rule.triggerType) {
      case TriggerType.cron:
        return 'Cron: ${rule.cronExpression ?? "未设置"}';
      case TriggerType.wifi:
        return 'WiFi: ${rule.wifiSsid ?? "未设置"}';
      case TriggerType.location:
        if (rule.targetLatitude != null && rule.targetLongitude != null) {
          return '位置: ${rule.targetLatitude!.toStringAsFixed(4)}, ${rule.targetLongitude!.toStringAsFixed(4)}';
        }
        return '位置: 未设置';
      case TriggerType.battery:
        final dir = rule.batteryBelowThreshold ? '低于' : '高于';
        return '电量$dir ${rule.batteryThreshold ?? 20}%';
      case TriggerType.charging:
        return '充电状态变化';
    }
  }
}

// ─────────────────────────────────────────────────────────────────────────────
// Trigger Icon Widget
// ─────────────────────────────────────────────────────────────────────────────

class _TriggerIcon extends StatelessWidget {
  const _TriggerIcon({required this.triggerType});

  final TriggerType triggerType;

  @override
  Widget build(BuildContext context) {
    final colorScheme = Theme.of(context).colorScheme;

    final IconData icon;
    final Color color;

    switch (triggerType) {
      case TriggerType.cron:
        icon = Icons.schedule;
        color = colorScheme.primary;
      case TriggerType.wifi:
        icon = Icons.wifi;
        color = Colors.blue;
      case TriggerType.location:
        icon = Icons.location_on;
        color = Colors.green;
      case TriggerType.battery:
        icon = Icons.battery_alert;
        color = Colors.orange;
      case TriggerType.charging:
        icon = Icons.power;
        color = Colors.amber;
    }

    return Container(
      width: 40,
      height: 40,
      decoration: BoxDecoration(
        color: color.withOpacity(0.12),
        borderRadius: BorderRadius.circular(10),
      ),
      child: Icon(icon, color: color, size: 22),
    );
  }
}

// ─────────────────────────────────────────────────────────────────────────────
// Action Chip Widget
// ─────────────────────────────────────────────────────────────────────────────

class _ActionChip extends StatelessWidget {
  const _ActionChip({required this.actionType});

  final ActionType actionType;

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);

    return Container(
      padding: const EdgeInsets.symmetric(horizontal: 6, vertical: 2),
      decoration: BoxDecoration(
        color: theme.colorScheme.secondaryContainer,
        borderRadius: BorderRadius.circular(4),
      ),
      child: Text(
        _getActionLabel(actionType),
        style: theme.textTheme.labelSmall?.copyWith(
          color: theme.colorScheme.onSecondaryContainer,
          fontSize: 10,
        ),
      ),
    );
  }

  String _getActionLabel(ActionType type) {
    switch (type) {
      case ActionType.switchProfile:
        return '切换Profile';
      case ActionType.randomizeLocation:
        return '随机位置';
      case ActionType.startProxy:
        return '启动代理';
      case ActionType.stopProxy:
        return '停止代理';
      case ActionType.cleanData:
        return '清理数据';
      case ActionType.generateData:
        return '生成数据';
      case ActionType.runPlugin:
        return '运行插件';
    }
  }
}

// ─────────────────────────────────────────────────────────────────────────────
// Last Fired Badge
// ─────────────────────────────────────────────────────────────────────────────

class _LastFiredBadge extends StatelessWidget {
  const _LastFiredBadge({
    required this.lastFiredAt,
    this.status,
  });

  final DateTime lastFiredAt;
  final ExecutionStatus? status;

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);

    final Color statusColor;
    final IconData statusIcon;

    switch (status) {
      case ExecutionStatus.success:
        statusColor = Colors.green;
        statusIcon = Icons.check_circle;
      case ExecutionStatus.failure:
        statusColor = Colors.red;
        statusIcon = Icons.error;
      case ExecutionStatus.running:
        statusColor = Colors.blue;
        statusIcon = Icons.sync;
      case ExecutionStatus.skipped:
      case null:
        statusColor = Colors.grey;
        statusIcon = Icons.skip_next;
    }

    return Row(
      mainAxisSize: MainAxisSize.min,
      children: [
        Icon(statusIcon, size: 12, color: statusColor),
        const SizedBox(width: 3),
        Text(
          _formatRelativeTime(lastFiredAt),
          style: theme.textTheme.labelSmall?.copyWith(
            color: statusColor,
          ),
        ),
      ],
    );
  }

  String _formatRelativeTime(DateTime time) {
    final diff = DateTime.now().difference(time);
    if (diff.inMinutes < 1) return '刚刚';
    if (diff.inMinutes < 60) return '${diff.inMinutes}分钟前';
    if (diff.inHours < 24) return '${diff.inHours}小时前';
    if (diff.inDays < 7) return '${diff.inDays}天前';
    return '${time.month}/${time.day}';
  }
}


// ─────────────────────────────────────────────────────────────────────────────
// Empty Rules State
// ─────────────────────────────────────────────────────────────────────────────

class _EmptyRulesState extends StatelessWidget {
  const _EmptyRulesState({required this.onCreateTap});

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
              Icons.schedule_outlined,
              size: 64,
              color: colorScheme.onSurfaceVariant.withOpacity(0.5),
            ),
            const SizedBox(height: 16),
            Text(
              '暂无调度规则',
              style: theme.textTheme.titleMedium?.copyWith(
                color: colorScheme.onSurfaceVariant,
              ),
            ),
            const SizedBox(height: 8),
            Text(
              '创建自动化规则，让 Tiger 按时间或事件自动执行操作',
              style: theme.textTheme.bodyMedium?.copyWith(
                color: colorScheme.onSurfaceVariant.withOpacity(0.7),
              ),
              textAlign: TextAlign.center,
            ),
            const SizedBox(height: 24),
            FilledButton.icon(
              onPressed: onCreateTap,
              icon: const Icon(Icons.add),
              label: const Text('新建规则'),
            ),
          ],
        ),
      ),
    );
  }
}

// ─────────────────────────────────────────────────────────────────────────────
// Test Rule Dialog
// ─────────────────────────────────────────────────────────────────────────────

class _TestRuleDialog extends ConsumerWidget {
  const _TestRuleDialog({
    required this.ruleId,
    required this.ruleName,
  });

  final String ruleId;
  final String ruleName;

  @override
  Widget build(BuildContext context, WidgetRef ref) {
    final testState = ref.watch(testRuleProvider);
    final theme = Theme.of(context);

    return AlertDialog(
      title: Text('测试规则: $ruleName'),
      content: SizedBox(
        width: double.maxFinite,
        child: Column(
          mainAxisSize: MainAxisSize.min,
          children: [
            if (testState.isRunning) ...[
              const CircularProgressIndicator(),
              const SizedBox(height: 16),
              const Text('正在执行干运行...'),
            ] else if (testState.error != null) ...[
              Icon(Icons.error_outline, color: theme.colorScheme.error, size: 48),
              const SizedBox(height: 12),
              Text(
                '执行失败',
                style: theme.textTheme.titleSmall?.copyWith(
                  color: theme.colorScheme.error,
                ),
              ),
              const SizedBox(height: 8),
              Text(
                testState.error!,
                style: theme.textTheme.bodySmall,
                textAlign: TextAlign.center,
              ),
            ] else if (testState.result != null) ...[
              Icon(Icons.check_circle_outline, color: Colors.green, size: 48),
              const SizedBox(height: 12),
              Text(
                '执行成功',
                style: theme.textTheme.titleSmall?.copyWith(
                  color: Colors.green,
                ),
              ),
              const SizedBox(height: 8),
              if (testState.result!['details'] != null)
                Container(
                  padding: const EdgeInsets.all(12),
                  decoration: BoxDecoration(
                    color: theme.colorScheme.surfaceContainerHighest,
                    borderRadius: BorderRadius.circular(8),
                  ),
                  child: Text(
                    testState.result!['details'].toString(),
                    style: theme.textTheme.bodySmall?.copyWith(
                      fontFamily: 'monospace',
                    ),
                  ),
                ),
              if (testState.result!['durationMs'] != null)
                Padding(
                  padding: const EdgeInsets.only(top: 8),
                  child: Text(
                    '耗时: ${testState.result!['durationMs']}ms',
                    style: theme.textTheme.labelSmall,
                  ),
                ),
            ],
          ],
        ),
      ),
      actions: [
        TextButton(
          onPressed: () {
            ref.read(testRuleProvider.notifier).reset();
            Navigator.of(context).pop();
          },
          child: const Text('关闭'),
        ),
      ],
    );
  }
}

// ─────────────────────────────────────────────────────────────────────────────
// Execution History Tab
// ─────────────────────────────────────────────────────────────────────────────

class _ExecutionHistoryTab extends ConsumerStatefulWidget {
  const _ExecutionHistoryTab();

  @override
  ConsumerState<_ExecutionHistoryTab> createState() =>
      _ExecutionHistoryTabState();
}

class _ExecutionHistoryTabState extends ConsumerState<_ExecutionHistoryTab> {
  @override
  void initState() {
    super.initState();
    // Load history when tab is first shown
    Future.microtask(() {
      ref.read(executionHistoryProvider.notifier).loadHistory();
    });
  }

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    final colorScheme = theme.colorScheme;
    final historyState = ref.watch(executionHistoryProvider);

    if (historyState.isLoading && historyState.entries.isEmpty) {
      return const Center(child: CircularProgressIndicator());
    }

    if (historyState.entries.isEmpty) {
      return Center(
        child: Padding(
          padding: const EdgeInsets.all(32),
          child: Column(
            mainAxisAlignment: MainAxisAlignment.center,
            children: [
              Icon(
                Icons.history_outlined,
                size: 64,
                color: colorScheme.onSurfaceVariant.withOpacity(0.5),
              ),
              const SizedBox(height: 16),
              Text(
                '暂无执行记录',
                style: theme.textTheme.titleMedium?.copyWith(
                  color: colorScheme.onSurfaceVariant,
                ),
              ),
              const SizedBox(height: 8),
              Text(
                '规则触发后，执行记录将显示在这里',
                style: theme.textTheme.bodyMedium?.copyWith(
                  color: colorScheme.onSurfaceVariant.withOpacity(0.7),
                ),
              ),
            ],
          ),
        ),
      );
    }

    return Column(
      children: [
        // Clear history button
        Padding(
          padding: const EdgeInsets.symmetric(horizontal: 16, vertical: 8),
          child: Row(
            mainAxisAlignment: MainAxisAlignment.spaceBetween,
            children: [
              Text(
                '共 ${historyState.entries.length} 条记录',
                style: theme.textTheme.labelMedium?.copyWith(
                  color: colorScheme.onSurfaceVariant,
                ),
              ),
              TextButton.icon(
                onPressed: () => _confirmClearHistory(context),
                icon: const Icon(Icons.delete_sweep, size: 18),
                label: const Text('清空'),
              ),
            ],
          ),
        ),

        // History list
        Expanded(
          child: RefreshIndicator(
            onRefresh: () =>
                ref.read(executionHistoryProvider.notifier).loadHistory(),
            child: ListView.builder(
              padding: const EdgeInsets.symmetric(horizontal: 16),
              itemCount: historyState.entries.length,
              itemBuilder: (context, index) {
                final entry = historyState.entries[index];
                return _HistoryEntryTile(entry: entry);
              },
            ),
          ),
        ),
      ],
    );
  }

  Future<void> _confirmClearHistory(BuildContext context) async {
    final confirmed = await showDialog<bool>(
      context: context,
      builder: (ctx) => AlertDialog(
        title: const Text('清空执行历史'),
        content: const Text('确定要清空所有执行记录吗？'),
        actions: [
          TextButton(
            onPressed: () => Navigator.of(ctx).pop(false),
            child: const Text('取消'),
          ),
          FilledButton(
            onPressed: () => Navigator.of(ctx).pop(true),
            child: const Text('清空'),
          ),
        ],
      ),
    );

    if (confirmed == true) {
      await ref.read(executionHistoryProvider.notifier).clearHistory();
    }
  }
}

// ─────────────────────────────────────────────────────────────────────────────
// History Entry Tile
// ─────────────────────────────────────────────────────────────────────────────

class _HistoryEntryTile extends StatelessWidget {
  const _HistoryEntryTile({required this.entry});

  final ExecutionHistoryEntry entry;

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    final colorScheme = theme.colorScheme;

    final Color statusColor;
    final IconData statusIcon;
    final String statusText;

    switch (entry.status) {
      case ExecutionStatus.success:
        statusColor = Colors.green;
        statusIcon = Icons.check_circle;
        statusText = '成功';
      case ExecutionStatus.failure:
        statusColor = Colors.red;
        statusIcon = Icons.error;
        statusText = '失败';
      case ExecutionStatus.running:
        statusColor = Colors.blue;
        statusIcon = Icons.sync;
        statusText = '运行中';
      case ExecutionStatus.skipped:
        statusColor = Colors.grey;
        statusIcon = Icons.skip_next;
        statusText = '跳过';
    }

    return Card(
      margin: const EdgeInsets.only(bottom: 8),
      child: ExpansionTile(
        leading: Icon(statusIcon, color: statusColor, size: 24),
        title: Text(
          entry.ruleName,
          style: theme.textTheme.titleSmall,
        ),
        subtitle: Text(
          _formatDateTime(entry.executedAt),
          style: theme.textTheme.bodySmall?.copyWith(
            color: colorScheme.onSurfaceVariant,
          ),
        ),
        trailing: Row(
          mainAxisSize: MainAxisSize.min,
          children: [
            Container(
              padding: const EdgeInsets.symmetric(horizontal: 8, vertical: 3),
              decoration: BoxDecoration(
                color: statusColor.withOpacity(0.12),
                borderRadius: BorderRadius.circular(12),
              ),
              child: Text(
                statusText,
                style: theme.textTheme.labelSmall?.copyWith(
                  color: statusColor,
                  fontWeight: FontWeight.w600,
                ),
              ),
            ),
            if (entry.durationMs != null) ...[
              const SizedBox(width: 8),
              Text(
                '${entry.durationMs}ms',
                style: theme.textTheme.labelSmall?.copyWith(
                  color: colorScheme.onSurfaceVariant,
                ),
              ),
            ],
          ],
        ),
        children: [
          if (entry.error != null || entry.details != null)
            Padding(
              padding: const EdgeInsets.fromLTRB(16, 0, 16, 12),
              child: Column(
                crossAxisAlignment: CrossAxisAlignment.start,
                children: [
                  if (entry.error != null) ...[
                    Container(
                      width: double.infinity,
                      padding: const EdgeInsets.all(10),
                      decoration: BoxDecoration(
                        color: Colors.red.withOpacity(0.08),
                        borderRadius: BorderRadius.circular(8),
                      ),
                      child: Text(
                        entry.error!,
                        style: theme.textTheme.bodySmall?.copyWith(
                          color: Colors.red.shade700,
                          fontFamily: 'monospace',
                        ),
                      ),
                    ),
                  ],
                  if (entry.details != null) ...[
                    if (entry.error != null) const SizedBox(height: 8),
                    Container(
                      width: double.infinity,
                      padding: const EdgeInsets.all(10),
                      decoration: BoxDecoration(
                        color: colorScheme.surfaceContainerHighest,
                        borderRadius: BorderRadius.circular(8),
                      ),
                      child: Text(
                        entry.details!,
                        style: theme.textTheme.bodySmall?.copyWith(
                          fontFamily: 'monospace',
                        ),
                      ),
                    ),
                  ],
                ],
              ),
            ),
        ],
      ),
    );
  }

  String _formatDateTime(DateTime dt) {
    return '${dt.year}-${dt.month.toString().padLeft(2, '0')}-${dt.day.toString().padLeft(2, '0')} '
        '${dt.hour.toString().padLeft(2, '0')}:${dt.minute.toString().padLeft(2, '0')}:${dt.second.toString().padLeft(2, '0')}';
  }
}


// ─────────────────────────────────────────────────────────────────────────────
// Create/Edit Rule Sheet
// ─────────────────────────────────────────────────────────────────────────────

class _CreateEditRuleSheet extends StatefulWidget {
  const _CreateEditRuleSheet({
    this.existingRule,
    required this.onSave,
  });

  final ScheduleRule? existingRule;
  final Future<void> Function(ScheduleRule rule) onSave;

  @override
  State<_CreateEditRuleSheet> createState() => _CreateEditRuleSheetState();
}

class _CreateEditRuleSheetState extends State<_CreateEditRuleSheet> {
  final _formKey = GlobalKey<FormState>();
  final _nameController = TextEditingController();
  bool _isSaving = false;

  // Trigger config
  TriggerType _triggerType = TriggerType.cron;
  ActionType _actionType = ActionType.switchProfile;

  // Cron fields
  final List<TextEditingController> _cronControllers = List.generate(
    5,
    (i) => TextEditingController(text: '*'),
  );

  // WiFi trigger
  final _wifiSsidController = TextEditingController();

  // Location trigger
  final _latController = TextEditingController();
  final _lngController = TextEditingController();
  final _radiusController = TextEditingController(text: '200');

  // Battery trigger
  final _batteryThresholdController = TextEditingController(text: '20');
  bool _batteryBelowThreshold = true;

  // Action config
  final _targetProfileIdController = TextEditingController();
  final _targetProfileNameController = TextEditingController();
  final _pluginIdController = TextEditingController();
  final _pluginNameController = TextEditingController();

  @override
  void initState() {
    super.initState();
    if (widget.existingRule != null) {
      _populateFromRule(widget.existingRule!);
    }
  }

  void _populateFromRule(ScheduleRule rule) {
    _nameController.text = rule.name;
    _triggerType = rule.triggerType;
    _actionType = rule.actionType;

    // Cron
    if (rule.cronExpression != null) {
      final parts = rule.cronExpression!.split(' ');
      for (var i = 0; i < parts.length && i < 5; i++) {
        _cronControllers[i].text = parts[i];
      }
    }

    // WiFi
    _wifiSsidController.text = rule.wifiSsid ?? '';

    // Location
    if (rule.targetLatitude != null) {
      _latController.text = rule.targetLatitude.toString();
    }
    if (rule.targetLongitude != null) {
      _lngController.text = rule.targetLongitude.toString();
    }
    if (rule.geofenceRadius != null) {
      _radiusController.text = rule.geofenceRadius!.toInt().toString();
    }

    // Battery
    if (rule.batteryThreshold != null) {
      _batteryThresholdController.text = rule.batteryThreshold.toString();
    }
    _batteryBelowThreshold = rule.batteryBelowThreshold;

    // Action
    _targetProfileIdController.text = rule.targetProfileId ?? '';
    _targetProfileNameController.text = rule.targetProfileName ?? '';
    _pluginIdController.text = rule.pluginId ?? '';
    _pluginNameController.text = rule.pluginName ?? '';
  }

  @override
  void dispose() {
    _nameController.dispose();
    for (final c in _cronControllers) {
      c.dispose();
    }
    _wifiSsidController.dispose();
    _latController.dispose();
    _lngController.dispose();
    _radiusController.dispose();
    _batteryThresholdController.dispose();
    _targetProfileIdController.dispose();
    _targetProfileNameController.dispose();
    _pluginIdController.dispose();
    _pluginNameController.dispose();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    final colorScheme = theme.colorScheme;
    final isEditing = widget.existingRule != null;

    return DraggableScrollableSheet(
      initialChildSize: 0.85,
      minChildSize: 0.5,
      maxChildSize: 0.95,
      expand: false,
      builder: (context, scrollController) {
        return Form(
          key: _formKey,
          child: Column(
            children: [
              // Handle bar
              Container(
                margin: const EdgeInsets.only(top: 12),
                width: 40,
                height: 4,
                decoration: BoxDecoration(
                  color: colorScheme.onSurfaceVariant.withOpacity(0.4),
                  borderRadius: BorderRadius.circular(2),
                ),
              ),

              // Header
              Padding(
                padding: const EdgeInsets.fromLTRB(24, 16, 24, 8),
                child: Row(
                  mainAxisAlignment: MainAxisAlignment.spaceBetween,
                  children: [
                    Text(
                      isEditing ? '编辑规则' : '新建规则',
                      style: theme.textTheme.titleLarge,
                    ),
                    FilledButton(
                      onPressed: _isSaving ? null : _saveRule,
                      child: _isSaving
                          ? const SizedBox(
                              width: 16,
                              height: 16,
                              child: CircularProgressIndicator(strokeWidth: 2),
                            )
                          : const Text('保存'),
                    ),
                  ],
                ),
              ),

              const Divider(),

              // Form content
              Expanded(
                child: ListView(
                  controller: scrollController,
                  padding: const EdgeInsets.symmetric(horizontal: 24),
                  children: [
                    const SizedBox(height: 16),

                    // Rule name
                    TextFormField(
                      controller: _nameController,
                      decoration: const InputDecoration(
                        labelText: '规则名称',
                        hintText: '例如: 工作日切换工作机',
                        prefixIcon: Icon(Icons.label_outline),
                        border: OutlineInputBorder(),
                      ),
                      validator: (value) {
                        if (value == null || value.trim().isEmpty) {
                          return '请输入规则名称';
                        }
                        return null;
                      },
                    ),

                    const SizedBox(height: 24),

                    // Trigger type selector
                    Text('触发条件', style: theme.textTheme.titleSmall),
                    const SizedBox(height: 12),
                    _TriggerTypeSelector(
                      selected: _triggerType,
                      onChanged: (type) {
                        setState(() => _triggerType = type);
                      },
                    ),

                    const SizedBox(height: 16),

                    // Trigger-specific config
                    _buildTriggerConfig(),

                    const SizedBox(height: 24),

                    // Action type selector
                    Text('执行动作', style: theme.textTheme.titleSmall),
                    const SizedBox(height: 12),
                    _ActionTypeSelector(
                      selected: _actionType,
                      onChanged: (type) {
                        setState(() => _actionType = type);
                      },
                    ),

                    const SizedBox(height: 16),

                    // Action-specific config
                    _buildActionConfig(),

                    const SizedBox(height: 32),
                  ],
                ),
              ),
            ],
          ),
        );
      },
    );
  }

  Widget _buildTriggerConfig() {
    switch (_triggerType) {
      case TriggerType.cron:
        return _CronExpressionBuilder(controllers: _cronControllers);
      case TriggerType.wifi:
        return _WifiTriggerConfig(controller: _wifiSsidController);
      case TriggerType.location:
        return _LocationTriggerConfig(
          latController: _latController,
          lngController: _lngController,
          radiusController: _radiusController,
        );
      case TriggerType.battery:
        return _BatteryTriggerConfig(
          thresholdController: _batteryThresholdController,
          belowThreshold: _batteryBelowThreshold,
          onDirectionChanged: (below) {
            setState(() => _batteryBelowThreshold = below);
          },
        );
      case TriggerType.charging:
        return const _ChargingTriggerConfig();
    }
  }

  Widget _buildActionConfig() {
    switch (_actionType) {
      case ActionType.switchProfile:
        return _ProfileActionConfig(
          idController: _targetProfileIdController,
          nameController: _targetProfileNameController,
        );
      case ActionType.runPlugin:
        return _PluginActionConfig(
          idController: _pluginIdController,
          nameController: _pluginNameController,
        );
      case ActionType.randomizeLocation:
      case ActionType.startProxy:
      case ActionType.stopProxy:
      case ActionType.cleanData:
      case ActionType.generateData:
        return Container(
          padding: const EdgeInsets.all(16),
          decoration: BoxDecoration(
            color: Theme.of(context).colorScheme.surfaceContainerHighest,
            borderRadius: BorderRadius.circular(12),
          ),
          child: Row(
            children: [
              Icon(Icons.info_outline,
                  color: Theme.of(context).colorScheme.onSurfaceVariant),
              const SizedBox(width: 12),
              Expanded(
                child: Text(
                  '此动作无需额外配置，触发时将直接执行。',
                  style: Theme.of(context).textTheme.bodySmall?.copyWith(
                        color: Theme.of(context).colorScheme.onSurfaceVariant,
                      ),
                ),
              ),
            ],
          ),
        );
    }
  }

  Future<void> _saveRule() async {
    if (!_formKey.currentState!.validate()) return;

    setState(() => _isSaving = true);

    final rule = ScheduleRule(
      id: widget.existingRule?.id ?? '',
      name: _nameController.text.trim(),
      enabled: widget.existingRule?.enabled ?? true,
      triggerType: _triggerType,
      actionType: _actionType,
      cronExpression: _triggerType == TriggerType.cron
          ? _cronControllers.map((c) => c.text.trim()).join(' ')
          : null,
      wifiSsid:
          _triggerType == TriggerType.wifi ? _wifiSsidController.text.trim() : null,
      targetLatitude: _triggerType == TriggerType.location
          ? double.tryParse(_latController.text)
          : null,
      targetLongitude: _triggerType == TriggerType.location
          ? double.tryParse(_lngController.text)
          : null,
      geofenceRadius: _triggerType == TriggerType.location
          ? double.tryParse(_radiusController.text)
          : null,
      batteryThreshold: _triggerType == TriggerType.battery
          ? int.tryParse(_batteryThresholdController.text)
          : null,
      batteryBelowThreshold: _batteryBelowThreshold,
      targetProfileId: _actionType == ActionType.switchProfile
          ? _targetProfileIdController.text.trim()
          : null,
      targetProfileName: _actionType == ActionType.switchProfile
          ? _targetProfileNameController.text.trim()
          : null,
      pluginId: _actionType == ActionType.runPlugin
          ? _pluginIdController.text.trim()
          : null,
      pluginName: _actionType == ActionType.runPlugin
          ? _pluginNameController.text.trim()
          : null,
      lastFiredAt: widget.existingRule?.lastFiredAt,
      lastResult: widget.existingRule?.lastResult,
      lastError: widget.existingRule?.lastError,
      createdAt: widget.existingRule?.createdAt ?? DateTime.now(),
    );

    await widget.onSave(rule);
    if (mounted) setState(() => _isSaving = false);
  }
}

// ─────────────────────────────────────────────────────────────────────────────
// Trigger Type Selector
// ─────────────────────────────────────────────────────────────────────────────

class _TriggerTypeSelector extends StatelessWidget {
  const _TriggerTypeSelector({
    required this.selected,
    required this.onChanged,
  });

  final TriggerType selected;
  final ValueChanged<TriggerType> onChanged;

  @override
  Widget build(BuildContext context) {
    return Wrap(
      spacing: 8,
      runSpacing: 8,
      children: TriggerType.values.map((type) {
        final isSelected = type == selected;
        return ChoiceChip(
          label: Text(_getTriggerLabel(type)),
          avatar: Icon(_getTriggerIcon(type), size: 18),
          selected: isSelected,
          onSelected: (_) => onChanged(type),
        );
      }).toList(),
    );
  }

  String _getTriggerLabel(TriggerType type) {
    switch (type) {
      case TriggerType.cron:
        return '定时 (Cron)';
      case TriggerType.wifi:
        return 'WiFi 连接';
      case TriggerType.location:
        return '到达位置';
      case TriggerType.battery:
        return '电量阈值';
      case TriggerType.charging:
        return '充电状态';
    }
  }

  IconData _getTriggerIcon(TriggerType type) {
    switch (type) {
      case TriggerType.cron:
        return Icons.schedule;
      case TriggerType.wifi:
        return Icons.wifi;
      case TriggerType.location:
        return Icons.location_on;
      case TriggerType.battery:
        return Icons.battery_alert;
      case TriggerType.charging:
        return Icons.power;
    }
  }
}

// ─────────────────────────────────────────────────────────────────────────────
// Action Type Selector
// ─────────────────────────────────────────────────────────────────────────────

class _ActionTypeSelector extends StatelessWidget {
  const _ActionTypeSelector({
    required this.selected,
    required this.onChanged,
  });

  final ActionType selected;
  final ValueChanged<ActionType> onChanged;

  @override
  Widget build(BuildContext context) {
    return Wrap(
      spacing: 8,
      runSpacing: 8,
      children: ActionType.values.map((type) {
        final isSelected = type == selected;
        return ChoiceChip(
          label: Text(_getActionLabel(type)),
          avatar: Icon(_getActionIcon(type), size: 18),
          selected: isSelected,
          onSelected: (_) => onChanged(type),
        );
      }).toList(),
    );
  }

  String _getActionLabel(ActionType type) {
    switch (type) {
      case ActionType.switchProfile:
        return '切换 Profile';
      case ActionType.randomizeLocation:
        return '随机位置';
      case ActionType.startProxy:
        return '启动代理';
      case ActionType.stopProxy:
        return '停止代理';
      case ActionType.cleanData:
        return '清理数据';
      case ActionType.generateData:
        return '生成数据';
      case ActionType.runPlugin:
        return '运行插件';
    }
  }

  IconData _getActionIcon(ActionType type) {
    switch (type) {
      case ActionType.switchProfile:
        return Icons.swap_horiz;
      case ActionType.randomizeLocation:
        return Icons.shuffle;
      case ActionType.startProxy:
        return Icons.vpn_key;
      case ActionType.stopProxy:
        return Icons.vpn_key_off;
      case ActionType.cleanData:
        return Icons.cleaning_services;
      case ActionType.generateData:
        return Icons.auto_fix_high;
      case ActionType.runPlugin:
        return Icons.extension;
    }
  }
}


// ─────────────────────────────────────────────────────────────────────────────
// Cron Expression Builder (分/时/日/月/周)
// ─────────────────────────────────────────────────────────────────────────────

class _CronExpressionBuilder extends StatelessWidget {
  const _CronExpressionBuilder({required this.controllers});

  final List<TextEditingController> controllers;

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    final colorScheme = theme.colorScheme;

    return Container(
      padding: const EdgeInsets.all(16),
      decoration: BoxDecoration(
        color: colorScheme.surfaceContainerHighest.withOpacity(0.5),
        borderRadius: BorderRadius.circular(12),
        border: Border.all(color: colorScheme.outlineVariant),
      ),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          Row(
            children: [
              Icon(Icons.schedule, size: 18, color: colorScheme.primary),
              const SizedBox(width: 8),
              Text(
                'Cron 表达式',
                style: theme.textTheme.titleSmall?.copyWith(
                  color: colorScheme.primary,
                ),
              ),
            ],
          ),
          const SizedBox(height: 12),

          // Cron field inputs
          Row(
            children: List.generate(5, (index) {
              return Expanded(
                child: Padding(
                  padding: EdgeInsets.only(
                    left: index == 0 ? 0 : 4,
                    right: index == 4 ? 0 : 4,
                  ),
                  child: Column(
                    children: [
                      Text(
                        cronFields[index].shortLabel,
                        style: theme.textTheme.labelSmall?.copyWith(
                          color: colorScheme.onSurfaceVariant,
                          fontWeight: FontWeight.w600,
                        ),
                      ),
                      const SizedBox(height: 4),
                      TextFormField(
                        controller: controllers[index],
                        textAlign: TextAlign.center,
                        style: theme.textTheme.bodyMedium?.copyWith(
                          fontFamily: 'monospace',
                          fontWeight: FontWeight.w600,
                        ),
                        decoration: InputDecoration(
                          isDense: true,
                          contentPadding: const EdgeInsets.symmetric(
                            horizontal: 8,
                            vertical: 10,
                          ),
                          border: const OutlineInputBorder(),
                          hintText: '*',
                          hintStyle: TextStyle(
                            color: colorScheme.onSurfaceVariant.withOpacity(0.5),
                          ),
                        ),
                        validator: (value) {
                          if (value == null || value.trim().isEmpty) {
                            return '';
                          }
                          if (!_isValidCronField(value.trim(), index)) {
                            return '';
                          }
                          return null;
                        },
                      ),
                      const SizedBox(height: 2),
                      Text(
                        '${cronFields[index].min}-${cronFields[index].max}',
                        style: theme.textTheme.labelSmall?.copyWith(
                          color: colorScheme.onSurfaceVariant.withOpacity(0.6),
                          fontSize: 9,
                        ),
                      ),
                    ],
                  ),
                ),
              );
            }),
          ),

          const SizedBox(height: 12),

          // Preview
          Container(
            width: double.infinity,
            padding: const EdgeInsets.symmetric(horizontal: 12, vertical: 8),
            decoration: BoxDecoration(
              color: colorScheme.surface,
              borderRadius: BorderRadius.circular(8),
            ),
            child: Column(
              crossAxisAlignment: CrossAxisAlignment.start,
              children: [
                Text(
                  '表达式预览',
                  style: theme.textTheme.labelSmall?.copyWith(
                    color: colorScheme.onSurfaceVariant,
                  ),
                ),
                const SizedBox(height: 4),
                Text(
                  controllers.map((c) => c.text.isEmpty ? '*' : c.text).join(' '),
                  style: theme.textTheme.bodyMedium?.copyWith(
                    fontFamily: 'monospace',
                    fontWeight: FontWeight.bold,
                    color: colorScheme.primary,
                  ),
                ),
              ],
            ),
          ),

          const SizedBox(height: 12),

          // Quick presets
          Text(
            '快捷预设',
            style: theme.textTheme.labelSmall?.copyWith(
              color: colorScheme.onSurfaceVariant,
            ),
          ),
          const SizedBox(height: 8),
          Wrap(
            spacing: 6,
            runSpacing: 6,
            children: [
              _CronPresetChip(
                label: '每小时',
                expression: '0 * * * *',
                controllers: controllers,
              ),
              _CronPresetChip(
                label: '每天 8:00',
                expression: '0 8 * * *',
                controllers: controllers,
              ),
              _CronPresetChip(
                label: '工作日 9:00',
                expression: '0 9 * * 1-5',
                controllers: controllers,
              ),
              _CronPresetChip(
                label: '每30分钟',
                expression: '*/30 * * * *',
                controllers: controllers,
              ),
              _CronPresetChip(
                label: '每天 22:00',
                expression: '0 22 * * *',
                controllers: controllers,
              ),
              _CronPresetChip(
                label: '周末 10:00',
                expression: '0 10 * * 0,6',
                controllers: controllers,
              ),
            ],
          ),

          const SizedBox(height: 12),

          // Help text
          Container(
            padding: const EdgeInsets.all(10),
            decoration: BoxDecoration(
              color: colorScheme.primaryContainer.withOpacity(0.3),
              borderRadius: BorderRadius.circular(8),
            ),
            child: Column(
              crossAxisAlignment: CrossAxisAlignment.start,
              children: [
                Text(
                  '语法说明',
                  style: theme.textTheme.labelSmall?.copyWith(
                    fontWeight: FontWeight.w600,
                    color: colorScheme.onPrimaryContainer,
                  ),
                ),
                const SizedBox(height: 4),
                Text(
                  '* = 任意值  */n = 每隔n  n-m = 范围  n,m = 列表\n'
                  '分(0-59) 时(0-23) 日(1-31) 月(1-12) 周(0-6, 0=周日)',
                  style: theme.textTheme.bodySmall?.copyWith(
                    fontFamily: 'monospace',
                    fontSize: 11,
                    color: colorScheme.onPrimaryContainer.withOpacity(0.8),
                  ),
                ),
              ],
            ),
          ),
        ],
      ),
    );
  }

  bool _isValidCronField(String value, int fieldIndex) {
    // Allow *, */n, n, n-m, n,m,... patterns
    final pattern = RegExp(
      r'^(\*|(\*/\d+)|(\d+(-\d+)?)(,\d+(-\d+)?)*)$',
    );
    return pattern.hasMatch(value);
  }
}

/// Cron preset chip that fills in the cron fields.
class _CronPresetChip extends StatelessWidget {
  const _CronPresetChip({
    required this.label,
    required this.expression,
    required this.controllers,
  });

  final String label;
  final String expression;
  final List<TextEditingController> controllers;

  @override
  Widget build(BuildContext context) {
    return ActionChip(
      label: Text(label),
      onPressed: () {
        final parts = expression.split(' ');
        for (var i = 0; i < parts.length && i < controllers.length; i++) {
          controllers[i].text = parts[i];
        }
        // Trigger rebuild by notifying parent
        (context as Element).markNeedsBuild();
      },
      visualDensity: VisualDensity.compact,
    );
  }
}

// ─────────────────────────────────────────────────────────────────────────────
// Trigger Config Widgets
// ─────────────────────────────────────────────────────────────────────────────

class _WifiTriggerConfig extends StatelessWidget {
  const _WifiTriggerConfig({required this.controller});

  final TextEditingController controller;

  @override
  Widget build(BuildContext context) {
    return TextFormField(
      controller: controller,
      decoration: const InputDecoration(
        labelText: 'WiFi SSID',
        hintText: '输入要监听的 WiFi 名称',
        prefixIcon: Icon(Icons.wifi),
        border: OutlineInputBorder(),
      ),
      validator: (value) {
        if (value == null || value.trim().isEmpty) {
          return '请输入 WiFi SSID';
        }
        return null;
      },
    );
  }
}

class _LocationTriggerConfig extends StatelessWidget {
  const _LocationTriggerConfig({
    required this.latController,
    required this.lngController,
    required this.radiusController,
  });

  final TextEditingController latController;
  final TextEditingController lngController;
  final TextEditingController radiusController;

  @override
  Widget build(BuildContext context) {
    return Column(
      children: [
        Row(
          children: [
            Expanded(
              child: TextFormField(
                controller: latController,
                keyboardType:
                    const TextInputType.numberWithOptions(decimal: true, signed: true),
                decoration: const InputDecoration(
                  labelText: '纬度',
                  hintText: '39.9042',
                  border: OutlineInputBorder(),
                ),
                validator: (value) {
                  if (value == null || value.trim().isEmpty) return '必填';
                  final lat = double.tryParse(value);
                  if (lat == null || lat < -90 || lat > 90) return '无效';
                  return null;
                },
              ),
            ),
            const SizedBox(width: 12),
            Expanded(
              child: TextFormField(
                controller: lngController,
                keyboardType:
                    const TextInputType.numberWithOptions(decimal: true, signed: true),
                decoration: const InputDecoration(
                  labelText: '经度',
                  hintText: '116.4074',
                  border: OutlineInputBorder(),
                ),
                validator: (value) {
                  if (value == null || value.trim().isEmpty) return '必填';
                  final lng = double.tryParse(value);
                  if (lng == null || lng < -180 || lng > 180) return '无效';
                  return null;
                },
              ),
            ),
          ],
        ),
        const SizedBox(height: 12),
        TextFormField(
          controller: radiusController,
          keyboardType: TextInputType.number,
          decoration: const InputDecoration(
            labelText: '触发半径 (米)',
            hintText: '200',
            prefixIcon: Icon(Icons.radar),
            border: OutlineInputBorder(),
          ),
          validator: (value) {
            if (value == null || value.trim().isEmpty) return '必填';
            final radius = double.tryParse(value);
            if (radius == null || radius <= 0) return '请输入正数';
            return null;
          },
        ),
      ],
    );
  }
}

class _BatteryTriggerConfig extends StatefulWidget {
  const _BatteryTriggerConfig({
    required this.thresholdController,
    required this.belowThreshold,
    required this.onDirectionChanged,
  });

  final TextEditingController thresholdController;
  final bool belowThreshold;
  final ValueChanged<bool> onDirectionChanged;

  @override
  State<_BatteryTriggerConfig> createState() => _BatteryTriggerConfigState();
}

class _BatteryTriggerConfigState extends State<_BatteryTriggerConfig> {
  @override
  Widget build(BuildContext context) {
    return Column(
      children: [
        TextFormField(
          controller: widget.thresholdController,
          keyboardType: TextInputType.number,
          decoration: const InputDecoration(
            labelText: '电量阈值 (%)',
            hintText: '20',
            prefixIcon: Icon(Icons.battery_alert),
            border: OutlineInputBorder(),
          ),
          validator: (value) {
            if (value == null || value.trim().isEmpty) return '必填';
            final threshold = int.tryParse(value);
            if (threshold == null || threshold < 1 || threshold > 100) {
              return '请输入 1-100';
            }
            return null;
          },
        ),
        const SizedBox(height: 12),
        SegmentedButton<bool>(
          segments: const [
            ButtonSegment(
              value: true,
              label: Text('低于阈值时触发'),
              icon: Icon(Icons.arrow_downward),
            ),
            ButtonSegment(
              value: false,
              label: Text('高于阈值时触发'),
              icon: Icon(Icons.arrow_upward),
            ),
          ],
          selected: {widget.belowThreshold},
          onSelectionChanged: (selected) {
            widget.onDirectionChanged(selected.first);
          },
        ),
      ],
    );
  }
}

class _ChargingTriggerConfig extends StatelessWidget {
  const _ChargingTriggerConfig();

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    final colorScheme = theme.colorScheme;

    return Container(
      padding: const EdgeInsets.all(16),
      decoration: BoxDecoration(
        color: colorScheme.surfaceContainerHighest.withOpacity(0.5),
        borderRadius: BorderRadius.circular(12),
      ),
      child: Row(
        children: [
          Icon(Icons.power, color: Colors.amber, size: 24),
          const SizedBox(width: 12),
          Expanded(
            child: Column(
              crossAxisAlignment: CrossAxisAlignment.start,
              children: [
                Text(
                  '充电状态变化触发',
                  style: theme.textTheme.titleSmall,
                ),
                const SizedBox(height: 4),
                Text(
                  '当设备开始充电或停止充电时自动触发此规则',
                  style: theme.textTheme.bodySmall?.copyWith(
                    color: colorScheme.onSurfaceVariant,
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
// Action Config Widgets
// ─────────────────────────────────────────────────────────────────────────────

class _ProfileActionConfig extends StatelessWidget {
  const _ProfileActionConfig({
    required this.idController,
    required this.nameController,
  });

  final TextEditingController idController;
  final TextEditingController nameController;

  @override
  Widget build(BuildContext context) {
    return Column(
      children: [
        TextFormField(
          controller: nameController,
          decoration: const InputDecoration(
            labelText: '目标 Profile 名称',
            hintText: '选择要切换到的 Profile',
            prefixIcon: Icon(Icons.shield_outlined),
            border: OutlineInputBorder(),
          ),
          validator: (value) {
            if (value == null || value.trim().isEmpty) {
              return '请输入目标 Profile';
            }
            return null;
          },
        ),
        const SizedBox(height: 12),
        TextFormField(
          controller: idController,
          decoration: const InputDecoration(
            labelText: 'Profile ID',
            hintText: '自动填充或手动输入',
            prefixIcon: Icon(Icons.fingerprint),
            border: OutlineInputBorder(),
          ),
        ),
      ],
    );
  }
}

class _PluginActionConfig extends StatelessWidget {
  const _PluginActionConfig({
    required this.idController,
    required this.nameController,
  });

  final TextEditingController idController;
  final TextEditingController nameController;

  @override
  Widget build(BuildContext context) {
    return Column(
      children: [
        TextFormField(
          controller: nameController,
          decoration: const InputDecoration(
            labelText: '插件名称',
            hintText: '选择要运行的插件',
            prefixIcon: Icon(Icons.extension),
            border: OutlineInputBorder(),
          ),
          validator: (value) {
            if (value == null || value.trim().isEmpty) {
              return '请输入插件名称';
            }
            return null;
          },
        ),
        const SizedBox(height: 12),
        TextFormField(
          controller: idController,
          decoration: const InputDecoration(
            labelText: '插件 ID',
            hintText: '自动填充或手动输入',
            prefixIcon: Icon(Icons.fingerprint),
            border: OutlineInputBorder(),
          ),
        ),
      ],
    );
  }
}
