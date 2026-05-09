import 'package:freezed_annotation/freezed_annotation.dart';

part 'schedule_models.freezed.dart';
part 'schedule_models.g.dart';

/// Trigger types for schedule rules.
enum TriggerType {
  cron,
  wifi,
  location,
  battery,
  charging,
}

/// Action types that can be executed by schedule rules.
enum ActionType {
  switchProfile,
  randomizeLocation,
  startProxy,
  stopProxy,
  cleanData,
  generateData,
  runPlugin,
}

/// Execution result status.
enum ExecutionStatus {
  success,
  failure,
  skipped,
  running,
}

/// Immutable schedule rule model.
@freezed
class ScheduleRule with _$ScheduleRule {
  const factory ScheduleRule({
    required String id,
    required String name,
    required bool enabled,
    required TriggerType triggerType,
    required ActionType actionType,
    /// Cron expression (分 时 日 月 周) for cron triggers.
    String? cronExpression,
    /// WiFi SSID for wifi triggers.
    String? wifiSsid,
    /// Target latitude for location triggers.
    double? targetLatitude,
    /// Target longitude for location triggers.
    double? targetLongitude,
    /// Geofence radius in meters for location triggers.
    double? geofenceRadius,
    /// Battery level threshold (0-100) for battery triggers.
    int? batteryThreshold,
    /// Whether trigger fires below threshold (true) or above (false).
    @Default(true) bool batteryBelowThreshold,
    /// Profile ID for switchProfile action.
    String? targetProfileId,
    /// Profile name for display.
    String? targetProfileName,
    /// Plugin ID for runPlugin action.
    String? pluginId,
    /// Plugin name for display.
    String? pluginName,
    /// Last time this rule was triggered.
    DateTime? lastFiredAt,
    /// Result of last execution.
    ExecutionStatus? lastResult,
    /// Error message from last execution (if failed).
    String? lastError,
    /// Creation timestamp.
    required DateTime createdAt,
  }) = _ScheduleRule;

  factory ScheduleRule.fromJson(Map<String, dynamic> json) =>
      _$ScheduleRuleFromJson(json);
}

/// Execution history entry.
@freezed
class ExecutionHistoryEntry with _$ExecutionHistoryEntry {
  const factory ExecutionHistoryEntry({
    required String id,
    required String ruleId,
    required String ruleName,
    required DateTime executedAt,
    required ExecutionStatus status,
    required TriggerType triggerType,
    required ActionType actionType,
    /// Duration in milliseconds.
    int? durationMs,
    /// Error message if failed.
    String? error,
    /// Additional details about the execution.
    String? details,
  }) = _ExecutionHistoryEntry;

  factory ExecutionHistoryEntry.fromJson(Map<String, dynamic> json) =>
      _$ExecutionHistoryEntryFromJson(json);
}

/// Cron field descriptor for the visual builder.
class CronField {
  const CronField({
    required this.label,
    required this.shortLabel,
    required this.min,
    required this.max,
    required this.defaultValue,
  });

  final String label;
  final String shortLabel;
  final int min;
  final int max;
  final String defaultValue;
}

/// Predefined cron fields (分/时/日/月/周).
const cronFields = [
  CronField(label: '分钟', shortLabel: '分', min: 0, max: 59, defaultValue: '*'),
  CronField(label: '小时', shortLabel: '时', min: 0, max: 23, defaultValue: '*'),
  CronField(label: '日期', shortLabel: '日', min: 1, max: 31, defaultValue: '*'),
  CronField(label: '月份', shortLabel: '月', min: 1, max: 12, defaultValue: '*'),
  CronField(label: '星期', shortLabel: '周', min: 0, max: 6, defaultValue: '*'),
];
