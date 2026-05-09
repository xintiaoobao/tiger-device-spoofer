import 'dart:async';
import 'dart:convert';

import 'package:flutter/services.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';

import '../../../core/platform/method_channel.dart';
import '../../../shared/constants/app_constants.dart';
import '../models/hook_tracer_models.dart';

// ─────────────────────────────────────────────────────────────────────────────
// Constants
// ─────────────────────────────────────────────────────────────────────────────

/// EventChannel for real-time trace stream from Xposed module.
const EventChannel _traceEventChannel =
    EventChannel('com.tiger.mask/hook_tracer_stream');

/// MethodChannel for hook tracer commands.
const MethodChannel _tracerChannel = MethodChannel('com.tiger.mask/platform');

// ─────────────────────────────────────────────────────────────────────────────
// State Models
// ─────────────────────────────────────────────────────────────────────────────

/// Main hook tracer state.
class HookTracerState {
  const HookTracerState({
    this.isEnabled = false,
    this.entries = const [],
    this.filter = const TraceFilter(),
    this.isLoading = false,
    this.error,
    this.isPaused = false,
    this.totalEntriesReceived = 0,
  });

  /// Whether the hook tracer is currently enabled.
  final bool isEnabled;

  /// Current trace entries in the ring buffer.
  final List<TraceEntry> entries;

  /// Active filter criteria.
  final TraceFilter filter;

  /// Whether initial data is loading.
  final bool isLoading;

  /// Error message if any.
  final String? error;

  /// Whether the stream display is paused (entries still collected).
  final bool isPaused;

  /// Total entries received since tracer was enabled.
  final int totalEntriesReceived;

  /// Returns filtered entries based on current filter.
  List<TraceEntry> get filteredEntries {
    if (filter.isEmpty) return entries;
    return entries.where((e) => filter.matches(e)).toList();
  }

  /// Unique target apps in current entries (for filter dropdown).
  Set<String> get uniqueTargetApps =>
      entries.map((e) => e.targetApp).toSet();

  /// Unique hook points in current entries (for filter dropdown).
  Set<String> get uniqueHookPoints =>
      entries.map((e) => e.hookPoint).toSet();

  /// Unique caller classes in current entries (for filter dropdown).
  Set<String> get uniqueCallerClasses =>
      entries.map((e) => e.callerClass).toSet();

  HookTracerState copyWith({
    bool? isEnabled,
    List<TraceEntry>? entries,
    TraceFilter? filter,
    bool? isLoading,
    String? error,
    bool? isPaused,
    int? totalEntriesReceived,
  }) {
    return HookTracerState(
      isEnabled: isEnabled ?? this.isEnabled,
      entries: entries ?? this.entries,
      filter: filter ?? this.filter,
      isLoading: isLoading ?? this.isLoading,
      error: error,
      isPaused: isPaused ?? this.isPaused,
      totalEntriesReceived:
          totalEntriesReceived ?? this.totalEntriesReceived,
    );
  }
}

/// Breakpoint manager state.
class BreakpointManagerState {
  const BreakpointManagerState({
    this.breakpoints = const [],
    this.pendingHit,
    this.isLoading = false,
    this.error,
  });

  /// All configured conditional breakpoints.
  final List<ConditionalBreakpoint> breakpoints;

  /// Currently pending breakpoint hit awaiting user action.
  final BreakpointHitEvent? pendingHit;

  /// Whether breakpoints are loading.
  final bool isLoading;

  /// Error message if any.
  final String? error;

  BreakpointManagerState copyWith({
    List<ConditionalBreakpoint>? breakpoints,
    BreakpointHitEvent? pendingHit,
    bool? isLoading,
    String? error,
    bool clearPendingHit = false,
  }) {
    return BreakpointManagerState(
      breakpoints: breakpoints ?? this.breakpoints,
      pendingHit: clearPendingHit ? null : (pendingHit ?? this.pendingHit),
      isLoading: isLoading ?? this.isLoading,
      error: error,
    );
  }
}

// ─────────────────────────────────────────────────────────────────────────────
// Providers
// ─────────────────────────────────────────────────────────────────────────────

/// Main hook tracer state provider.
final hookTracerProvider =
    StateNotifierProvider<HookTracerNotifier, HookTracerState>((ref) {
  return HookTracerNotifier();
});

/// Breakpoint manager provider.
final breakpointManagerProvider =
    StateNotifierProvider<BreakpointManagerNotifier, BreakpointManagerState>(
        (ref) {
  return BreakpointManagerNotifier();
});

// ─────────────────────────────────────────────────────────────────────────────
// Hook Tracer Notifier
// ─────────────────────────────────────────────────────────────────────────────

/// Manages the hook tracer state including real-time stream subscription.
class HookTracerNotifier extends StateNotifier<HookTracerState> {
  HookTracerNotifier() : super(const HookTracerState()) {
    _initialize();
  }

  StreamSubscription<dynamic>? _traceSubscription;

  /// Initialize by checking current tracer status.
  Future<void> _initialize() async {
    state = state.copyWith(isLoading: true);
    try {
      // Load existing traces from ring buffer
      final traces = await TigerPlatformBridge.getHookTraces(limit: 100);
      final entries = traces.map((m) => TraceEntry.fromMap(m)).toList();

      state = state.copyWith(
        entries: entries,
        isLoading: false,
      );
    } on PlatformException catch (e) {
      state = state.copyWith(
        isLoading: false,
        error: e.message,
      );
    } catch (e) {
      state = state.copyWith(
        isLoading: false,
        error: e.toString(),
      );
    }
  }

  /// Enable or disable the hook tracer.
  Future<void> setEnabled(bool enabled) async {
    try {
      final success = await TigerPlatformBridge.setHookTracerEnabled(enabled);
      if (success) {
        state = state.copyWith(isEnabled: enabled, error: null);
        if (enabled) {
          _startListening();
        } else {
          _stopListening();
        }
      } else {
        state = state.copyWith(
          error: 'Failed to ${enabled ? "enable" : "disable"} hook tracer',
        );
      }
    } catch (e) {
      state = state.copyWith(error: e.toString());
    }
  }

  /// Start listening to the real-time trace EventChannel stream.
  void _startListening() {
    _traceSubscription?.cancel();
    _traceSubscription = _traceEventChannel
        .receiveBroadcastStream()
        .listen(_onTraceEvent, onError: _onStreamError);
  }

  /// Stop listening to the trace stream.
  void _stopListening() {
    _traceSubscription?.cancel();
    _traceSubscription = null;
  }

  /// Handle incoming trace event from the EventChannel.
  void _onTraceEvent(dynamic event) {
    if (state.isPaused) return;

    if (event is Map) {
      final entry = TraceEntry.fromMap(Map<String, dynamic>.from(event));
      final updatedEntries = List<TraceEntry>.from(state.entries);

      // Ring buffer behavior: cap at max entries
      updatedEntries.insert(0, entry);
      if (updatedEntries.length > AppConstants.hookTracerMaxEntries) {
        updatedEntries.removeLast();
      }

      state = state.copyWith(
        entries: updatedEntries,
        totalEntriesReceived: state.totalEntriesReceived + 1,
      );
    }
  }

  /// Handle stream errors.
  void _onStreamError(Object error) {
    state = state.copyWith(error: 'Stream error: $error');
  }

  /// Update the filter criteria.
  void setFilter(TraceFilter filter) {
    state = state.copyWith(filter: filter);
  }

  /// Clear a specific filter field.
  void clearFilter() {
    state = state.copyWith(filter: const TraceFilter());
  }

  /// Toggle pause/resume of the stream display.
  void togglePause() {
    state = state.copyWith(isPaused: !state.isPaused);
  }

  /// Clear all trace entries.
  void clearEntries() {
    state = state.copyWith(entries: [], totalEntriesReceived: 0);
  }

  /// Export trace entries in the specified format.
  Future<String> exportTraces(TraceExportFormat format) async {
    final entriesToExport = state.filteredEntries;

    switch (format) {
      case TraceExportFormat.json:
        final jsonList = entriesToExport.map((e) => e.toMap()).toList();
        return const JsonEncoder.withIndent('  ').convert(jsonList);

      case TraceExportFormat.prettyText:
        final buffer = StringBuffer();
        buffer.writeln('═══════════════════════════════════════════════════');
        buffer.writeln(' Tiger Hook Tracer Export');
        buffer.writeln(' Exported: ${DateTime.now().toIso8601String()}');
        buffer.writeln(' Entries: ${entriesToExport.length}');
        buffer.writeln('═══════════════════════════════════════════════════');
        buffer.writeln();

        for (final entry in entriesToExport) {
          buffer.writeln('───────────────────────────────────────────────────');
          buffer.writeln(
              '  Time: ${entry.timestamp.toIso8601String()}');
          buffer.writeln('  App:  ${entry.targetApp}');
          buffer.writeln('  Hook: ${entry.hookPoint}');
          buffer.writeln(
              '  Caller: ${entry.callerClass}.${entry.callerMethod}');
          if (entry.threadName != null) {
            buffer.writeln('  Thread: ${entry.threadName}');
          }
          if (entry.paramsSummary != null) {
            buffer.writeln('  Params: ${entry.paramsSummary}');
          }
          if (entry.returnValueSummary != null) {
            buffer.writeln('  Return: ${entry.returnValueSummary}');
          }
          if (entry.fullStackTrace != null) {
            buffer.writeln('  Stack Trace:');
            for (final line in entry.fullStackTrace!.split('\n')) {
              buffer.writeln('    $line');
            }
          }
          buffer.writeln();
        }
        return buffer.toString();
    }
  }

  @override
  void dispose() {
    _stopListening();
    super.dispose();
  }
}

// ─────────────────────────────────────────────────────────────────────────────
// Breakpoint Manager Notifier
// ─────────────────────────────────────────────────────────────────────────────

/// Manages conditional breakpoints and breakpoint hit events.
class BreakpointManagerNotifier extends StateNotifier<BreakpointManagerState> {
  BreakpointManagerNotifier() : super(const BreakpointManagerState()) {
    _initialize();
    _listenForBreakpointHits();
  }

  StreamSubscription<dynamic>? _breakpointHitSubscription;

  static const EventChannel _breakpointHitChannel =
      EventChannel('com.tiger.mask/hook_tracer_breakpoint_hits');

  /// Load existing breakpoints from platform.
  Future<void> _initialize() async {
    state = state.copyWith(isLoading: true);
    try {
      final result =
          await _tracerChannel.invokeMethod<List>('getBreakpoints');
      final breakpoints = (result ?? [])
          .map((m) =>
              ConditionalBreakpoint.fromMap(Map<String, dynamic>.from(m as Map)))
          .toList();
      state = state.copyWith(breakpoints: breakpoints, isLoading: false);
    } on PlatformException catch (e) {
      state = state.copyWith(isLoading: false, error: e.message);
    } catch (e) {
      state = state.copyWith(isLoading: false, error: e.toString());
    }
  }

  /// Listen for breakpoint hit events from the Xposed module.
  void _listenForBreakpointHits() {
    _breakpointHitSubscription = _breakpointHitChannel
        .receiveBroadcastStream()
        .listen(_onBreakpointHit, onError: _onHitError);
  }

  void _onBreakpointHit(dynamic event) {
    if (event is Map) {
      final hitEvent =
          BreakpointHitEvent.fromMap(Map<String, dynamic>.from(event));
      state = state.copyWith(pendingHit: hitEvent);
    }
  }

  void _onHitError(Object error) {
    state = state.copyWith(error: 'Breakpoint stream error: $error');
  }

  /// Add a new conditional breakpoint.
  Future<void> addBreakpoint({
    required String hookPoint,
    required String condition,
    String? description,
  }) async {
    try {
      final result =
          await _tracerChannel.invokeMethod<Map>('addBreakpoint', {
        'hookPoint': hookPoint,
        'condition': condition,
        if (description != null) 'description': description,
      });

      if (result != null) {
        final bp =
            ConditionalBreakpoint.fromMap(Map<String, dynamic>.from(result));
        state = state.copyWith(
          breakpoints: [...state.breakpoints, bp],
          error: null,
        );
      }
    } catch (e) {
      state = state.copyWith(error: 'Failed to add breakpoint: $e');
    }
  }

  /// Remove a breakpoint by ID.
  Future<void> removeBreakpoint(String breakpointId) async {
    try {
      await _tracerChannel.invokeMethod<void>('removeBreakpoint', {
        'id': breakpointId,
      });
      state = state.copyWith(
        breakpoints:
            state.breakpoints.where((bp) => bp.id != breakpointId).toList(),
        error: null,
      );
    } catch (e) {
      state = state.copyWith(error: 'Failed to remove breakpoint: $e');
    }
  }

  /// Toggle a breakpoint's enabled state.
  Future<void> toggleBreakpoint(String breakpointId, bool enabled) async {
    try {
      await _tracerChannel.invokeMethod<void>('toggleBreakpoint', {
        'id': breakpointId,
        'enabled': enabled,
      });
      state = state.copyWith(
        breakpoints: state.breakpoints.map((bp) {
          if (bp.id == breakpointId) {
            return bp.copyWith(enabled: enabled);
          }
          return bp;
        }).toList(),
        error: null,
      );
    } catch (e) {
      state = state.copyWith(error: 'Failed to toggle breakpoint: $e');
    }
  }

  /// Respond to a breakpoint hit with the chosen action.
  Future<void> respondToBreakpointHit({
    required BreakpointAction action,
    String? modifiedReturnValue,
    String? exceptionMessage,
  }) async {
    final pendingHit = state.pendingHit;
    if (pendingHit == null) return;

    try {
      await _tracerChannel.invokeMethod<void>('respondToBreakpoint', {
        'breakpointId': pendingHit.breakpointId,
        'action': action.name,
        if (modifiedReturnValue != null)
          'modifiedReturnValue': modifiedReturnValue,
        if (exceptionMessage != null) 'exceptionMessage': exceptionMessage,
      });

      // Increment hit count for the breakpoint
      state = state.copyWith(
        clearPendingHit: true,
        breakpoints: state.breakpoints.map((bp) {
          if (bp.id == pendingHit.breakpointId) {
            return bp.copyWith(hitCount: bp.hitCount + 1);
          }
          return bp;
        }).toList(),
      );
    } catch (e) {
      state = state.copyWith(error: 'Failed to respond to breakpoint: $e');
    }
  }

  /// Dismiss the pending breakpoint hit (continue execution).
  Future<void> dismissHit() async {
    await respondToBreakpointHit(action: BreakpointAction.continueExecution);
  }

  /// Clear error state.
  void clearError() {
    state = state.copyWith(error: null);
  }

  @override
  void dispose() {
    _breakpointHitSubscription?.cancel();
    super.dispose();
  }
}
