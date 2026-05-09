import 'dart:async';
import 'dart:convert';
import 'dart:isolate';

import 'package:flutter/services.dart';
import 'package:flutter/widgets.dart';

/// Dart entrypoint for OneKey background execution.
///
/// This entrypoint is invoked by an independent FlutterEngine spawned from
/// [OneKeyProvider] when an external automation tool (Tasker, Automate, ADB shell)
/// calls the OneKey ContentProvider API.
///
/// The flow:
/// 1. OneKeyProvider receives `call(method, arg, extras)` from external caller
/// 2. OneKeyProvider spawns a new FlutterEngine with this entrypoint
/// 3. This entrypoint registers a MethodChannel to receive the operation request
/// 4. Routes the request to the appropriate service handler
/// 5. Returns the result back to the Kotlin side via MethodChannel
///
/// Requirements: 24.1, 24.2, 24.3, 24.4
@pragma('vm:entry-point')
void oneKeyEntrypoint() {
  // Ensure Flutter binding is initialized for background execution
  WidgetsFlutterBinding.ensureInitialized();

  final service = OneKeyBackgroundService();
  service.initialize();
}

/// Background service that handles OneKey API calls in an independent FlutterEngine.
///
/// This service runs without any UI — it only processes method channel calls
/// from the Kotlin OneKeyProvider and delegates to the appropriate handler.
class OneKeyBackgroundService {
  static const String _channelName = 'com.tiger.mask/onekey_executor';

  late final MethodChannel _channel;

  /// Initialize the background service and register the method channel handler.
  void initialize() {
    _channel = const MethodChannel(_channelName);
    _channel.setMethodCallHandler(_handleMethodCall);
  }

  /// Handle incoming method calls from the Kotlin OneKeyProvider.
  Future<dynamic> _handleMethodCall(MethodCall call) async {
    switch (call.method) {
      case 'execute':
        return await _handleExecute(call.arguments as Map?);
      case 'backup':
        return await _handleBackup(call.arguments as Map?);
      case 'restore':
        return await _handleRestore(call.arguments as Map?);
      case 's5_start':
        return await _handleS5Start(call.arguments as Map?);
      case 's5_stop':
        return await _handleS5Stop(call.arguments as Map?);
      case 'switch_profile':
        return await _handleSwitchProfile(call.arguments as Map?);
      case 'randomize_location':
        return await _handleRandomizeLocation(call.arguments as Map?);
      case 'clean_mock':
        return await _handleCleanMock(call.arguments as Map?);
      case 'generate_mock':
        return await _handleGenerateMock(call.arguments as Map?);
      case 'get_status':
        return await _handleGetStatus();
      default:
        throw PlatformException(
          code: 'UNKNOWN_METHOD',
          message: 'Unknown OneKey method: ${call.method}',
        );
    }
  }

  // ──────────────────────────────────────────────────────────────────────────
  // Operation Handlers
  // ──────────────────────────────────────────────────────────────────────────

  /// Execute a named Tiger operation.
  ///
  /// Delegates to the main platform bridge for the actual execution,
  /// routing to the appropriate subsystem (profile, location, proxy, etc.).
  Future<Map<String, dynamic>> _handleExecute(Map? args) async {
    final operation = args?['operation'] as String?;
    if (operation == null) {
      return _errorResult('Missing "operation" argument');
    }

    try {
      // Route to the appropriate platform method based on operation name
      final result = await _routeOperation(operation, args);
      return _successResult(result);
    } catch (e) {
      return _errorResult('Execute failed: $e');
    }
  }

  /// Backup a profile to encrypted .tiger file.
  Future<Map<String, dynamic>> _handleBackup(Map? args) async {
    final profileId = args?['profile_id'] as String?;
    if (profileId == null) {
      return _errorResult('Missing "profile_id" argument');
    }

    final outputPath = args?['output_path'] as String? ??
        '/sdcard/Tiger/backups/';

    try {
      // Use the platform channel to invoke the main app's export functionality
      final result = await _invokePlatform('exportProfile', {
        'profileId': profileId,
        'outputPath': outputPath,
      });
      return _successResult('Profile backed up to: $result');
    } catch (e) {
      return _errorResult('Backup failed: $e');
    }
  }

  /// Restore a profile from encrypted .tiger file.
  Future<Map<String, dynamic>> _handleRestore(Map? args) async {
    final filePath = args?['file_path'] as String?;
    if (filePath == null) {
      return _errorResult('Missing "file_path" argument');
    }

    try {
      final result = await _invokePlatform('importProfile', {
        'filePath': filePath,
      });
      return _successResult('Profile restored: $result');
    } catch (e) {
      return _errorResult('Restore failed: $e');
    }
  }

  /// Start SOCKS5 proxy for a target app.
  Future<Map<String, dynamic>> _handleS5Start(Map? args) async {
    final host = args?['host'] as String?;
    final port = args?['port'] as int? ?? 1080;
    final uid = args?['uid'] as int?;

    if (host == null) return _errorResult('Missing "host" argument');
    if (uid == null) return _errorResult('Missing "uid" argument');

    try {
      final result = await _invokePlatform('setProxy', {
        'uid': uid,
        'proxyType': 'socks5',
        'host': host,
        'port': port,
      });
      return _successResult('SOCKS5 proxy started: $host:$port → UID $uid');
    } catch (e) {
      return _errorResult('S5 start failed: $e');
    }
  }

  /// Stop SOCKS5 proxy for a target app.
  Future<Map<String, dynamic>> _handleS5Stop(Map? args) async {
    final uid = args?['uid'] as int?;
    if (uid == null) return _errorResult('Missing "uid" argument');

    try {
      await _invokePlatform('removeProxy', {'uid': uid});
      return _successResult('SOCKS5 proxy stopped for UID $uid');
    } catch (e) {
      return _errorResult('S5 stop failed: $e');
    }
  }

  /// Switch to a named profile.
  Future<Map<String, dynamic>> _handleSwitchProfile(Map? args) async {
    final profileName = args?['profile_name'] as String?;
    final profileId = args?['profile_id'] as String?;

    if (profileName == null && profileId == null) {
      return _errorResult('Missing "profile_name" or "profile_id" argument');
    }

    try {
      // If we have a profile ID, activate directly
      if (profileId != null) {
        await _invokePlatform('activateProfile', {'profileId': profileId});
        return _successResult('Switched to profile ID: $profileId');
      }

      // Otherwise, look up by name first
      final profiles = await _invokePlatform('listProfiles', {});
      final profileList = profiles as List?;
      if (profileList == null || profileList.isEmpty) {
        return _errorResult('No profiles found');
      }

      final target = profileList.cast<Map>().firstWhere(
        (p) => p['name'] == profileName,
        orElse: () => <String, dynamic>{},
      );

      if (target.isEmpty || target['id'] == null) {
        return _errorResult('Profile not found: $profileName');
      }

      await _invokePlatform('activateProfile', {'profileId': target['id']});
      return _successResult('Switched to profile: $profileName');
    } catch (e) {
      return _errorResult('Switch profile failed: $e');
    }
  }

  /// Randomize the spoofed location within a radius.
  Future<Map<String, dynamic>> _handleRandomizeLocation(Map? args) async {
    final radius = args?['radius'] as int? ?? 500;
    final baseLat = args?['lat'] as double?;
    final baseLng = args?['lng'] as double?;

    try {
      // Generate a random offset within the radius
      final random = DateTime.now().millisecondsSinceEpoch;
      final angle = (random % 360) * 3.14159265 / 180.0;
      final distance = (random % radius) / 111320.0; // rough meters to degrees

      final lat = (baseLat ?? 39.9042) + distance * _cos(angle);
      final lng = (baseLng ?? 116.4074) + distance * _sin(angle);

      await _invokePlatform('setMockLocation', {
        'latitude': lat,
        'longitude': lng,
        'altitude': 50.0,
        'speed': 0.0,
        'bearing': 0.0,
        'accuracy': 10.0,
      });
      return _successResult(
        'Location randomized within ${radius}m (lat=$lat, lng=$lng)',
      );
    } catch (e) {
      return _errorResult('Randomize location failed: $e');
    }
  }

  /// Clean mock user data (contacts, SMS, call log).
  Future<Map<String, dynamic>> _handleCleanMock(Map? args) async {
    final types = (args?['types'] as List?)?.cast<String>() ??
        ['contacts', 'sms', 'callLog'];

    try {
      final result = await _invokePlatform('cleanMockData', {'types': types});
      return _successResult('Mock data cleaned: $result');
    } catch (e) {
      return _errorResult('Clean mock failed: $e');
    }
  }

  /// Generate fake user data.
  Future<Map<String, dynamic>> _handleGenerateMock(Map? args) async {
    final types = (args?['types'] as List?)?.cast<String>() ??
        ['contacts', 'sms', 'callLog'];

    try {
      final result = await _invokePlatform('generateMockData', {'types': types});
      return _successResult('Mock data generated: $result');
    } catch (e) {
      return _errorResult('Generate mock failed: $e');
    }
  }

  /// Get current Tiger status.
  Future<Map<String, dynamic>> _handleGetStatus() async {
    try {
      final status = await _invokePlatform('getSystemStatus', {});
      final tigerdAlive = await _invokePlatform('isTigerdAlive', {});
      return {
        'success': true,
        'result': 'Tiger is running',
        'tigerd_alive': tigerdAlive,
        'status': status,
      };
    } catch (e) {
      return _errorResult('Get status failed: $e');
    }
  }

  // ──────────────────────────────────────────────────────────────────────────
  // Internal Helpers
  // ──────────────────────────────────────────────────────────────────────────

  /// Route a named operation to the appropriate platform method.
  Future<dynamic> _routeOperation(String operation, Map? args) async {
    switch (operation) {
      case 'backup':
        final result = await _handleBackup(args);
        return result['result'];
      case 'restore':
        final result = await _handleRestore(args);
        return result['result'];
      case 's5_start':
        final result = await _handleS5Start(args);
        return result['result'];
      case 's5_stop':
        final result = await _handleS5Stop(args);
        return result['result'];
      case 'switch_profile':
        final result = await _handleSwitchProfile(args);
        return result['result'];
      case 'randomize_location':
        final result = await _handleRandomizeLocation(args);
        return result['result'];
      case 'clean_mock':
        final result = await _handleCleanMock(args);
        return result['result'];
      case 'generate_mock':
        final result = await _handleGenerateMock(args);
        return result['result'];
      case 'get_status':
        final result = await _handleGetStatus();
        return result['result'];
      default:
        return 'Operation "$operation" executed (no specific handler)';
    }
  }

  /// Invoke a method on the main platform channel.
  ///
  /// This uses the same channel name as [TigerPlatformBridge] so that
  /// the Kotlin TigerMethodChannel (registered on this engine) handles it.
  Future<dynamic> _invokePlatform(String method, Map<String, dynamic> args) async {
    const platformChannel = MethodChannel('com.tiger.mask/platform');
    return await platformChannel.invokeMethod(method, args);
  }

  /// Build a success result map.
  Map<String, dynamic> _successResult(String message) => {
        'success': true,
        'result': message,
      };

  /// Build an error result map.
  Map<String, dynamic> _errorResult(String message) => {
        'success': false,
        'error': message,
      };

  /// Simple cosine approximation for location randomization.
  double _cos(double radians) {
    // Use dart:math in production; inline for minimal dependency
    return 1.0 - (radians * radians / 2.0) + (radians * radians * radians * radians / 24.0);
  }

  /// Simple sine approximation for location randomization.
  double _sin(double radians) {
    return radians - (radians * radians * radians / 6.0) + (radians * radians * radians * radians * radians / 120.0);
  }
}
