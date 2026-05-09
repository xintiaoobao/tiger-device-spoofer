import 'dart:async';

import 'package:flutter/foundation.dart';
import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';

import 'core/app.dart';

/// Platform channel for crash reporting to native Bugly SDK.
const _crashChannel = MethodChannel('com.tiger.mask/crash');

void main() {
  // Capture all Flutter framework errors (rendering, layout, etc.)
  FlutterError.onError = (FlutterErrorDetails details) {
    FlutterError.presentError(details);
    _reportFlutterException(details);
  };

  // Capture all uncaught async errors via runZonedGuarded
  runZonedGuarded(
    () {
      WidgetsFlutterBinding.ensureInitialized();

      // Capture errors from the platform dispatcher (e.g., platform message failures)
      PlatformDispatcher.instance.onError = (error, stack) {
        _reportDartError(error, stack);
        return true;
      };

      runApp(
        const ProviderScope(
          child: TigerApp(),
        ),
      );
    },
    (error, stackTrace) {
      _reportDartError(error, stackTrace);
    },
  );
}

/// Report a Flutter framework error to the native Bugly SDK.
void _reportFlutterException(FlutterErrorDetails details) {
  try {
    _crashChannel.invokeMethod('reportFlutterException', {
      'exception': details.exceptionAsString(),
      'stackTrace': details.stack?.toString() ?? '',
      'library': details.library ?? 'unknown',
      'context': details.context?.toString() ?? '',
    });
  } catch (_) {
    // Silently ignore — crash reporting should never crash the app
  }
}

/// Report an uncaught Dart error to the native Bugly SDK.
void _reportDartError(Object error, StackTrace stackTrace) {
  try {
    _crashChannel.invokeMethod('reportFlutterException', {
      'exception': error.toString(),
      'stackTrace': stackTrace.toString(),
      'library': 'dart:async',
      'context': 'runZonedGuarded',
    });
  } catch (_) {
    // Silently ignore — crash reporting should never crash the app
  }
}
