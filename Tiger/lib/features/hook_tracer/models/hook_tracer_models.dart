/// Data models for the Hook Tracer feature.
///
/// Requirements: 27.1, 27.2, 27.3, 27.4, 27.5, 27.6, 27.7

// ─────────────────────────────────────────────────────────────────────────────
// Trace Entry
// ─────────────────────────────────────────────────────────────────────────────

/// Represents a single hook call trace entry from the Xposed module ring buffer.
class TraceEntry {
  const TraceEntry({
    required this.id,
    required this.timestamp,
    required this.targetApp,
    required this.hookPoint,
    required this.callerClass,
    required this.callerMethod,
    this.paramsSummary,
    this.returnValueSummary,
    this.fullStackTrace,
    this.paramsJson,
    this.returnValueJson,
    this.threadName,
  });

  /// Unique trace entry ID.
  final String id;

  /// Timestamp when the hook was called.
  final DateTime timestamp;

  /// Target application package name.
  final String targetApp;

  /// Hook point: the method being hooked (e.g., "android.os.Build.MODEL").
  final String hookPoint;

  /// Caller class that invoked the hooked method.
  final String callerClass;

  /// Caller method name.
  final String callerMethod;

  /// Brief summary of parameters (for list display).
  final String? paramsSummary;

  /// Brief summary of return value (for list display).
  final String? returnValueSummary;

  /// Full stack trace (for detail view).
  final String? fullStackTrace;

  /// Full parameters as JSON string (for detail view).
  final String? paramsJson;

  /// Full return value as JSON string (for detail view).
  final String? returnValueJson;

  /// Thread name where the hook was called.
  final String? threadName;

  factory TraceEntry.fromMap(Map<String, dynamic> map) {
    return TraceEntry(
      id: map['id'] as String? ?? '',
      timestamp: map['timestamp'] != null
          ? DateTime.fromMillisecondsSinceEpoch(map['timestamp'] as int)
          : DateTime.now(),
      targetApp: map['targetApp'] as String? ?? '',
      hookPoint: map['hookPoint'] as String? ?? '',
      callerClass: map['callerClass'] as String? ?? '',
      callerMethod: map['callerMethod'] as String? ?? '',
      paramsSummary: map['paramsSummary'] as String?,
      returnValueSummary: map['returnValueSummary'] as String?,
      fullStackTrace: map['fullStackTrace'] as String?,
      paramsJson: map['paramsJson'] as String?,
      returnValueJson: map['returnValueJson'] as String?,
      threadName: map['threadName'] as String?,
    );
  }

  Map<String, dynamic> toMap() {
    return {
      'id': id,
      'timestamp': timestamp.millisecondsSinceEpoch,
      'targetApp': targetApp,
      'hookPoint': hookPoint,
      'callerClass': callerClass,
      'callerMethod': callerMethod,
      if (paramsSummary != null) 'paramsSummary': paramsSummary,
      if (returnValueSummary != null) 'returnValueSummary': returnValueSummary,
      if (fullStackTrace != null) 'fullStackTrace': fullStackTrace,
      if (paramsJson != null) 'paramsJson': paramsJson,
      if (returnValueJson != null) 'returnValueJson': returnValueJson,
      if (threadName != null) 'threadName': threadName,
    };
  }
}

// ─────────────────────────────────────────────────────────────────────────────
// Conditional Breakpoint
// ─────────────────────────────────────────────────────────────────────────────

/// Represents a conditional breakpoint that freezes execution when conditions are met.
class ConditionalBreakpoint {
  const ConditionalBreakpoint({
    required this.id,
    required this.hookPoint,
    required this.condition,
    this.enabled = true,
    this.description,
    this.hitCount = 0,
  });

  /// Unique breakpoint ID.
  final String id;

  /// Hook point to attach the breakpoint to (e.g., "android.os.Build.MODEL").
  final String hookPoint;

  /// Condition expression (e.g., "callerClass.contains('com.target')").
  final String condition;

  /// Whether this breakpoint is active.
  final bool enabled;

  /// Optional human-readable description.
  final String? description;

  /// Number of times this breakpoint has been hit.
  final int hitCount;

  ConditionalBreakpoint copyWith({
    String? hookPoint,
    String? condition,
    bool? enabled,
    String? description,
    int? hitCount,
  }) {
    return ConditionalBreakpoint(
      id: id,
      hookPoint: hookPoint ?? this.hookPoint,
      condition: condition ?? this.condition,
      enabled: enabled ?? this.enabled,
      description: description ?? this.description,
      hitCount: hitCount ?? this.hitCount,
    );
  }

  factory ConditionalBreakpoint.fromMap(Map<String, dynamic> map) {
    return ConditionalBreakpoint(
      id: map['id'] as String? ?? '',
      hookPoint: map['hookPoint'] as String? ?? '',
      condition: map['condition'] as String? ?? '',
      enabled: map['enabled'] as bool? ?? true,
      description: map['description'] as String?,
      hitCount: map['hitCount'] as int? ?? 0,
    );
  }

  Map<String, dynamic> toMap() {
    return {
      'id': id,
      'hookPoint': hookPoint,
      'condition': condition,
      'enabled': enabled,
      if (description != null) 'description': description,
      'hitCount': hitCount,
    };
  }
}

// ─────────────────────────────────────────────────────────────────────────────
// Breakpoint Hit Event
// ─────────────────────────────────────────────────────────────────────────────

/// Action to take when a breakpoint is hit.
enum BreakpointAction { continueExecution, modifyReturn, throwException }

/// Represents a breakpoint hit event requiring user action.
class BreakpointHitEvent {
  const BreakpointHitEvent({
    required this.breakpointId,
    required this.traceEntry,
    required this.hitTimestamp,
  });

  /// The breakpoint that was triggered.
  final String breakpointId;

  /// The trace entry that triggered the breakpoint.
  final TraceEntry traceEntry;

  /// When the breakpoint was hit.
  final DateTime hitTimestamp;

  factory BreakpointHitEvent.fromMap(Map<String, dynamic> map) {
    return BreakpointHitEvent(
      breakpointId: map['breakpointId'] as String? ?? '',
      traceEntry: TraceEntry.fromMap(
        (map['traceEntry'] as Map<String, dynamic>?) ?? {},
      ),
      hitTimestamp: map['hitTimestamp'] != null
          ? DateTime.fromMillisecondsSinceEpoch(map['hitTimestamp'] as int)
          : DateTime.now(),
    );
  }
}

// ─────────────────────────────────────────────────────────────────────────────
// Export Format
// ─────────────────────────────────────────────────────────────────────────────

/// Export format for trace data.
enum TraceExportFormat { json, prettyText }

// ─────────────────────────────────────────────────────────────────────────────
// Filter State
// ─────────────────────────────────────────────────────────────────────────────

/// Filter criteria for trace entries.
class TraceFilter {
  const TraceFilter({
    this.targetApp,
    this.hookPoint,
    this.callerClass,
  });

  /// Filter by target application package name.
  final String? targetApp;

  /// Filter by hook point method.
  final String? hookPoint;

  /// Filter by caller class.
  final String? callerClass;

  bool get isEmpty =>
      (targetApp == null || targetApp!.isEmpty) &&
      (hookPoint == null || hookPoint!.isEmpty) &&
      (callerClass == null || callerClass!.isEmpty);

  TraceFilter copyWith({
    String? targetApp,
    String? hookPoint,
    String? callerClass,
  }) {
    return TraceFilter(
      targetApp: targetApp ?? this.targetApp,
      hookPoint: hookPoint ?? this.hookPoint,
      callerClass: callerClass ?? this.callerClass,
    );
  }

  /// Check if a trace entry matches this filter.
  bool matches(TraceEntry entry) {
    if (targetApp != null && targetApp!.isNotEmpty) {
      if (!entry.targetApp.toLowerCase().contains(targetApp!.toLowerCase())) {
        return false;
      }
    }
    if (hookPoint != null && hookPoint!.isNotEmpty) {
      if (!entry.hookPoint.toLowerCase().contains(hookPoint!.toLowerCase())) {
        return false;
      }
    }
    if (callerClass != null && callerClass!.isNotEmpty) {
      if (!entry.callerClass
          .toLowerCase()
          .contains(callerClass!.toLowerCase())) {
        return false;
      }
    }
    return true;
  }
}
