import 'dart:async';
import 'dart:convert';

import 'package:flutter_riverpod/flutter_riverpod.dart';

import '../../../core/platform/method_channel.dart';
import '../models/schedule_models.dart';

// ─────────────────────────────────────────────────────────────────────────────
// State Models
// ─────────────────────────────────────────────────────────────────────────────

/// Schedule list state.
class ScheduleListState {
  const ScheduleListState({
    this.rules = const [],
    this.isLoading = false,
    this.error,
  });

  final List<ScheduleRule> rules;
  final bool isLoading;
  final String? error;

  ScheduleListState copyWith({
    List<ScheduleRule>? rules,
    bool? isLoading,
    String? error,
  }) {
    return ScheduleListState(
      rules: rules ?? this.rules,
      isLoading: isLoading ?? this.isLoading,
      error: error,
    );
  }
}

/// Execution history state.
class ExecutionHistoryState {
  const ExecutionHistoryState({
    this.entries = const [],
    this.isLoading = false,
    this.error,
  });

  final List<ExecutionHistoryEntry> entries;
  final bool isLoading;
  final String? error;

  ExecutionHistoryState copyWith({
    List<ExecutionHistoryEntry>? entries,
    bool? isLoading,
    String? error,
  }) {
    return ExecutionHistoryState(
      entries: entries ?? this.entries,
      isLoading: isLoading ?? this.isLoading,
      error: error,
    );
  }
}

/// Test rule execution state.
class TestRuleState {
  const TestRuleState({
    this.isRunning = false,
    this.result,
    this.error,
  });

  final bool isRunning;
  final Map<String, dynamic>? result;
  final String? error;

  TestRuleState copyWith({
    bool? isRunning,
    Map<String, dynamic>? result,
    String? error,
  }) {
    return TestRuleState(
      isRunning: isRunning ?? this.isRunning,
      result: result ?? this.result,
      error: error,
    );
  }
}

// ─────────────────────────────────────────────────────────────────────────────
// Providers
// ─────────────────────────────────────────────────────────────────────────────

/// Main schedule rules list provider.
final scheduleListProvider =
    StateNotifierProvider<ScheduleListNotifier, ScheduleListState>((ref) {
  return ScheduleListNotifier();
});

/// Execution history provider.
final executionHistoryProvider =
    StateNotifierProvider<ExecutionHistoryNotifier, ExecutionHistoryState>(
        (ref) {
  return ExecutionHistoryNotifier();
});

/// Test rule execution provider.
final testRuleProvider =
    StateNotifierProvider<TestRuleNotifier, TestRuleState>((ref) {
  return TestRuleNotifier();
});

// ─────────────────────────────────────────────────────────────────────────────
// Notifiers
// ─────────────────────────────────────────────────────────────────────────────

/// Manages the schedule rules list state.
class ScheduleListNotifier extends StateNotifier<ScheduleListState> {
  ScheduleListNotifier() : super(const ScheduleListState()) {
    loadRules();
  }

  /// Load all schedule rules from the platform layer.
  Future<void> loadRules() async {
    state = state.copyWith(isLoading: true, error: null);
    try {
      final result = await TigerPlatformBridge.listScheduleRules();
      final rules = result.map((json) => ScheduleRule.fromJson(json)).toList();
      state = state.copyWith(rules: rules, isLoading: false);
    } catch (e) {
      state = state.copyWith(isLoading: false, error: e.toString());
    }
  }

  /// Create a new schedule rule.
  Future<String?> createRule(ScheduleRule rule) async {
    try {
      final ruleJson = jsonEncode(rule.toJson());
      final newId = await TigerPlatformBridge.createScheduleRule(ruleJson);
      await loadRules();
      return newId;
    } catch (e) {
      state = state.copyWith(error: 'Failed to create rule: $e');
      return null;
    }
  }

  /// Update an existing schedule rule.
  Future<bool> updateRule(ScheduleRule rule) async {
    try {
      final ruleJson = jsonEncode(rule.toJson());
      await TigerPlatformBridge.updateScheduleRule(rule.id, ruleJson);
      await loadRules();
      return true;
    } catch (e) {
      state = state.copyWith(error: 'Failed to update rule: $e');
      return false;
    }
  }

  /// Toggle rule enabled/disabled state.
  Future<bool> toggleRule(String ruleId, bool enabled) async {
    try {
      await TigerPlatformBridge.toggleScheduleRule(ruleId, enabled);
      // Optimistic update
      final updatedRules = state.rules.map((r) {
        if (r.id == ruleId) {
          return r.copyWith(enabled: enabled);
        }
        return r;
      }).toList();
      state = state.copyWith(rules: updatedRules);
      return true;
    } catch (e) {
      state = state.copyWith(error: 'Failed to toggle rule: $e');
      await loadRules(); // Revert optimistic update
      return false;
    }
  }

  /// Delete a schedule rule.
  Future<bool> deleteRule(String ruleId) async {
    try {
      final success = await TigerPlatformBridge.deleteScheduleRule(ruleId);
      if (success) {
        await loadRules();
      }
      return success;
    } catch (e) {
      state = state.copyWith(error: 'Failed to delete rule: $e');
      return false;
    }
  }

  /// Clear error state.
  void clearError() {
    state = state.copyWith(error: null);
  }
}

/// Manages execution history state.
class ExecutionHistoryNotifier extends StateNotifier<ExecutionHistoryState> {
  ExecutionHistoryNotifier() : super(const ExecutionHistoryState());

  /// Load execution history.
  Future<void> loadHistory({int limit = 100}) async {
    state = state.copyWith(isLoading: true, error: null);
    try {
      final result = await TigerPlatformBridge.getScheduleHistory(limit: limit);
      final entries =
          result.map((json) => ExecutionHistoryEntry.fromJson(json)).toList();
      state = state.copyWith(entries: entries, isLoading: false);
    } catch (e) {
      state = state.copyWith(isLoading: false, error: e.toString());
    }
  }

  /// Clear all history.
  Future<void> clearHistory() async {
    try {
      await TigerPlatformBridge.clearScheduleHistory();
      state = state.copyWith(entries: []);
    } catch (e) {
      state = state.copyWith(error: 'Failed to clear history: $e');
    }
  }
}

/// Manages test rule execution state.
class TestRuleNotifier extends StateNotifier<TestRuleState> {
  TestRuleNotifier() : super(const TestRuleState());

  /// Execute a rule immediately for dry-run verification.
  Future<void> testRule(String ruleId) async {
    state = const TestRuleState(isRunning: true);
    try {
      final result = await TigerPlatformBridge.executeRuleNow(ruleId);
      state = TestRuleState(result: result);
    } catch (e) {
      state = TestRuleState(error: e.toString());
    }
  }

  /// Reset test state.
  void reset() {
    state = const TestRuleState();
  }
}
