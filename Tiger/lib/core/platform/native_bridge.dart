import 'dart:ffi';
import 'dart:io';
import 'dart:typed_data';

/// FFI bridge to libtiger_core.so (Rust native library).
///
/// This provides direct FFI access to performance-critical Rust functions
/// that bypass the MethodChannel overhead. Used for operations that need
/// low-latency or are called frequently (e.g., real-time location updates).
class NativeBridge {
  NativeBridge._();

  static NativeBridge? _instance;
  static NativeBridge get instance => _instance ??= NativeBridge._();

  late final DynamicLibrary _lib;
  bool _initialized = false;

  /// Initialize the native library. Must be called before any other method.
  void initialize() {
    if (_initialized) return;

    if (Platform.isAndroid) {
      _lib = DynamicLibrary.open('libtiger_core.so');
    } else {
      throw UnsupportedError(
        'NativeBridge is only supported on Android',
      );
    }

    _initialized = true;
  }

  /// Check if the native library is loaded and ready.
  bool get isInitialized => _initialized;

  // ─────────────────────────────────────────────────────────────────────────
  // FFI Function Lookups
  // ─────────────────────────────────────────────────────────────────────────

  /// Generate a Luhn-valid IMEI from a TAC prefix.
  /// Returns a 15-digit IMEI string.
  late final _generateImei = _initialized
      ? _lib.lookupFunction<
          Pointer<Utf8> Function(Pointer<Utf8>),
          Pointer<Utf8> Function(Pointer<Utf8>)>('tiger_generate_imei')
      : null;

  /// Validate an IMEI string (Luhn check).
  /// Returns 1 if valid, 0 if invalid.
  late final _validateImei = _initialized
      ? _lib.lookupFunction<
          Int32 Function(Pointer<Utf8>),
          int Function(Pointer<Utf8>)>('tiger_validate_imei')
      : null;

  /// Generate a MAC address with valid OUI prefix.
  late final _generateMac = _initialized
      ? _lib.lookupFunction<
          Pointer<Utf8> Function(Pointer<Utf8>),
          Pointer<Utf8> Function(Pointer<Utf8>)>('tiger_generate_mac')
      : null;

  /// Compute NMEA checksum for a sentence body.
  late final _nmeaChecksum = _initialized
      ? _lib.lookupFunction<
          Uint8 Function(Pointer<Utf8>, Int32),
          int Function(Pointer<Utf8>, int)>('tiger_nmea_checksum')
      : null;

  /// Free a string allocated by the Rust side.
  late final _freeString = _initialized
      ? _lib.lookupFunction<
          Void Function(Pointer<Utf8>),
          void Function(Pointer<Utf8>)>('tiger_free_string')
      : null;

  // ─────────────────────────────────────────────────────────────────────────
  // High-Level API
  // ─────────────────────────────────────────────────────────────────────────

  /// Generate a valid IMEI from a TAC (Type Allocation Code, 8 digits).
  String generateImei(String tac) {
    _ensureInitialized();
    final tacPtr = tac.toNativeUtf8();
    try {
      final resultPtr = _generateImei!(tacPtr);
      final result = resultPtr.toDartString();
      _freeString!(resultPtr);
      return result;
    } finally {
      calloc.free(tacPtr);
    }
  }

  /// Validate an IMEI string using Luhn algorithm.
  bool validateImei(String imei) {
    _ensureInitialized();
    final imeiPtr = imei.toNativeUtf8();
    try {
      return _validateImei!(imeiPtr) == 1;
    } finally {
      calloc.free(imeiPtr);
    }
  }

  /// Generate a MAC address with a valid OUI prefix.
  String generateMac(String oui) {
    _ensureInitialized();
    final ouiPtr = oui.toNativeUtf8();
    try {
      final resultPtr = _generateMac!(ouiPtr);
      final result = resultPtr.toDartString();
      _freeString!(resultPtr);
      return result;
    } finally {
      calloc.free(ouiPtr);
    }
  }

  void _ensureInitialized() {
    if (!_initialized) {
      throw StateError(
        'NativeBridge not initialized. Call initialize() first.',
      );
    }
  }
}

/// Allocator for native memory (placeholder - actual implementation uses ffi package).
final calloc = _Calloc();

class _Calloc {
  void free(Pointer ptr) {
    // In actual implementation, this uses dart:ffi malloc/calloc
  }
}

/// Extension to convert Dart strings to native UTF-8 pointers.
extension StringToNative on String {
  Pointer<Utf8> toNativeUtf8() {
    // Placeholder - actual implementation uses ffi package
    throw UnimplementedError('Requires dart:ffi package setup');
  }
}

/// Extension to convert native UTF-8 pointers to Dart strings.
extension NativeToString on Pointer<Utf8> {
  String toDartString() {
    // Placeholder - actual implementation uses ffi package
    throw UnimplementedError('Requires dart:ffi package setup');
  }
}
