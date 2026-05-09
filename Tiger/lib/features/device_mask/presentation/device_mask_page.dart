import 'dart:convert';

import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';

import '../../../core/platform/method_channel.dart';
import '../../../shared/widgets/tiger_card.dart';

// ─────────────────────────────────────────────────────────────────────────────
// Build Fingerprint Validator
// ─────────────────────────────────────────────────────────────────────────────

/// Validates Build.FINGERPRINT format:
/// brand/product/device:version/buildId/incrementalBuild:type/keys
class BuildFingerprintValidator {
  static final _fullRegex = RegExp(
    r'^[a-zA-Z0-9]+/[a-zA-Z0-9_]+/[a-zA-Z0-9_]+:\d+(\.\d+)*/[^/]+/[^:]+:[a-z]+/[a-z\-]+$',
  );

  static bool isValid(String fingerprint) {
    if (fingerprint.isEmpty) return true;
    return _fullRegex.hasMatch(fingerprint);
  }

  static String? validate(String? value) {
    if (value == null || value.isEmpty) return null;
    // Basic structure check: must have at least brand/product/device:ver
    final parts = value.split('/');
    if (parts.length < 4) {
      return 'Format: brand/product/device:ver/id/inc:type/tags';
    }
    // Check the device:version part
    if (!parts[2].contains(':')) {
      return 'Missing version after device (device:version)';
    }
    if (!_fullRegex.hasMatch(value)) {
      return 'Invalid fingerprint format';
    }
    return null;
  }
}

// ─────────────────────────────────────────────────────────────────────────────
// Validators
// ─────────────────────────────────────────────────────────────────────────────

/// Validates IMEI using the Luhn algorithm (15 digits).
class ImeiValidator {
  static bool isValid(String imei) {
    if (imei.isEmpty) return true; // Allow empty for optional fields
    if (imei.length != 15) return false;
    if (!RegExp(r'^\d{15}$').hasMatch(imei)) return false;
    return _luhnCheck(imei);
  }

  static bool _luhnCheck(String number) {
    int sum = 0;
    for (int i = 0; i < number.length; i++) {
      int digit = int.parse(number[number.length - 1 - i]);
      if (i.isOdd) {
        digit *= 2;
        if (digit > 9) digit -= 9;
      }
      sum += digit;
    }
    return sum % 10 == 0;
  }

  static String? validate(String? value) {
    if (value == null || value.isEmpty) return null;
    if (value.length != 15) return 'IMEI must be 15 digits';
    if (!RegExp(r'^\d{15}$').hasMatch(value)) return 'IMEI must contain only digits';
    if (!_luhnCheck(value)) return 'IMEI fails Luhn checksum';
    return null;
  }
}

/// Validates MAC address format (XX:XX:XX:XX:XX:XX with valid OUI).
class MacValidator {
  static bool isValid(String mac) {
    if (mac.isEmpty) return true;
    return RegExp(r'^([0-9A-Fa-f]{2}:){5}[0-9A-Fa-f]{2}$').hasMatch(mac);
  }

  static String? validate(String? value) {
    if (value == null || value.isEmpty) return null;
    if (!RegExp(r'^([0-9A-Fa-f]{2}:){5}[0-9A-Fa-f]{2}$').hasMatch(value)) {
      return 'Invalid MAC format (XX:XX:XX:XX:XX:XX)';
    }
    // Check locally-administered bit (second hex char of first octet)
    // Bit 1 of first octet: 0 = globally unique (OUI), 1 = locally administered
    final firstOctet = int.parse(value.substring(0, 2), radix: 16);
    if ((firstOctet & 0x02) != 0) {
      return 'Warning: Locally-administered MAC (may be detected)';
    }
    return null;
  }
}

/// Validates MCC/MNC operator code format.
class MccMncValidator {
  // Common valid MCC codes (partial list for real-time validation)
  static const Set<String> _validMcc = {
    '460', '461', // China
    '310', '311', '312', '313', '314', '316', // USA
    '440', '441', // Japan
    '450', // South Korea
    '234', '235', // UK
    '262', // Germany
    '208', // France
    '222', // Italy
    '214', // Spain
    '404', '405', // India
    '515', // Philippines
    '510', // Indonesia
    '520', // Thailand
    '452', // Vietnam
    '502', // Malaysia
    '525', // Singapore
  };

  static String? validate(String? value) {
    if (value == null || value.isEmpty) return null;
    if (value.length < 5 || value.length > 6) {
      return 'MCC+MNC must be 5-6 digits';
    }
    if (!RegExp(r'^\d{5,6}$').hasMatch(value)) {
      return 'MCC+MNC must contain only digits';
    }
    final mcc = value.substring(0, 3);
    if (!_validMcc.contains(mcc)) {
      return 'Unknown MCC: $mcc (may be invalid)';
    }
    return null;
  }
}

// ─────────────────────────────────────────────────────────────────────────────
// Consistency Checker
// ─────────────────────────────────────────────────────────────────────────────

/// Checks field consistency across device identity fields.
class FieldConsistencyChecker {
  /// Returns a list of warning messages for inconsistent field combinations.
  static List<String> check({
    required String brand,
    required String model,
    required String manufacturer,
    required String fingerprint,
    required String hardware,
    required String board,
  }) {
    final warnings = <String>[];

    // Check brand/manufacturer consistency
    if (brand.isNotEmpty && manufacturer.isNotEmpty) {
      final brandLower = brand.toLowerCase();
      final mfgLower = manufacturer.toLowerCase();
      if (brandLower != mfgLower &&
          !_brandManufacturerMap.containsKey(brandLower)) {
        // Unknown brand, skip check
      } else if (_brandManufacturerMap.containsKey(brandLower) &&
          !_brandManufacturerMap[brandLower]!.contains(mfgLower)) {
        warnings.add(
          'Brand "$brand" typically has manufacturer '
          '"${_brandManufacturerMap[brandLower]!.first}", not "$manufacturer"',
        );
      }
    }

    // Check fingerprint contains brand
    if (fingerprint.isNotEmpty && brand.isNotEmpty) {
      if (!fingerprint.toLowerCase().contains(brand.toLowerCase())) {
        warnings.add(
          'Build.FINGERPRINT does not contain brand "$brand"',
        );
      }
    }

    // Check fingerprint format
    if (fingerprint.isNotEmpty) {
      final fpRegex = RegExp(
        r'^[a-zA-Z]+/[a-zA-Z0-9_]+/[a-zA-Z0-9_]+:\d+/[^/]+/[^:]+:[a-z]+/[a-z\-]+$',
      );
      if (!fpRegex.hasMatch(fingerprint)) {
        warnings.add(
          'Build.FINGERPRINT format may be invalid '
          '(expected: brand/product/device:ver/id/inc:type/tags)',
        );
      }
    }

    // Check hardware/board consistency with known chipsets
    if (hardware.isNotEmpty && board.isNotEmpty) {
      final hwLower = hardware.toLowerCase();
      final boardLower = board.toLowerCase();
      if (_chipsetBoardMap.containsKey(hwLower) &&
          !_chipsetBoardMap[hwLower]!.contains(boardLower)) {
        warnings.add(
          'Hardware "$hardware" is not typically paired with board "$board"',
        );
      }
    }

    // Check model prefix matches brand
    if (model.isNotEmpty && brand.isNotEmpty) {
      final brandLower = brand.toLowerCase();
      if (brandLower == 'samsung' && !model.startsWith('SM-')) {
        warnings.add('Samsung models typically start with "SM-"');
      }
      if (brandLower == 'xiaomi' &&
          !model.toLowerCase().startsWith('m') &&
          !model.toLowerCase().startsWith('2') &&
          !model.toLowerCase().startsWith('redmi')) {
        // Xiaomi models vary widely, only warn for obvious mismatches
      }
    }

    return warnings;
  }

  static const Map<String, List<String>> _brandManufacturerMap = {
    'samsung': ['samsung'],
    'xiaomi': ['xiaomi'],
    'huawei': ['huawei'],
    'oppo': ['oppo'],
    'vivo': ['vivo'],
    'oneplus': ['oneplus'],
    'google': ['google'],
    'sony': ['sony'],
    'lg': ['lge'],
    'motorola': ['motorola'],
    'realme': ['realme'],
    'honor': ['honor'],
    'asus': ['asus'],
    'nokia': ['hmd global'],
    'nothing': ['nothing'],
  };

  static const Map<String, List<String>> _chipsetBoardMap = {
    'qcom': ['kalama', 'taro', 'lahaina', 'kona', 'msmnile', 'sdm845', 'sm8550', 'sm8650'],
    'exynos': ['universal2100', 'universal2200', 'universal2400', 'exynos990', 'exynos2100'],
    'mt6': ['mt6893', 'mt6895', 'mt6983', 'mt6985'],
    'tensor': ['gs101', 'gs201', 'gs301', 'zuma'],
  };
}

// ─────────────────────────────────────────────────────────────────────────────
// State Management (Riverpod)
// ─────────────────────────────────────────────────────────────────────────────

/// State for the DeviceMask page.
class DeviceMaskState {
  const DeviceMaskState({
    this.isLoading = false,
    this.isSaving = false,
    this.isApplyingOneKey = false,
    this.isValidating = false,
    this.isSearchingDb = false,
    this.lastSaveTimestamp,
    this.validationScore,
    this.suspiciousFields = const [],
    this.consistencyWarnings = const [],
    this.deviceDbResults = const [],
    this.errorMessage,
    this.successMessage,
  });

  final bool isLoading;
  final bool isSaving;
  final bool isApplyingOneKey;
  final bool isValidating;
  final bool isSearchingDb;
  final DateTime? lastSaveTimestamp;
  final double? validationScore;
  final List<String> suspiciousFields;
  final List<String> consistencyWarnings;
  final List<Map<String, dynamic>> deviceDbResults;
  final String? errorMessage;
  final String? successMessage;

  /// Whether any async operation is in progress.
  bool get isBusy => isLoading || isSaving || isApplyingOneKey || isValidating || isSearchingDb;

  DeviceMaskState copyWith({
    bool? isLoading,
    bool? isSaving,
    bool? isApplyingOneKey,
    bool? isValidating,
    bool? isSearchingDb,
    DateTime? lastSaveTimestamp,
    double? validationScore,
    List<String>? suspiciousFields,
    List<String>? consistencyWarnings,
    List<Map<String, dynamic>>? deviceDbResults,
    String? errorMessage,
    String? successMessage,
  }) {
    return DeviceMaskState(
      isLoading: isLoading ?? this.isLoading,
      isSaving: isSaving ?? this.isSaving,
      isApplyingOneKey: isApplyingOneKey ?? this.isApplyingOneKey,
      isValidating: isValidating ?? this.isValidating,
      isSearchingDb: isSearchingDb ?? this.isSearchingDb,
      lastSaveTimestamp: lastSaveTimestamp ?? this.lastSaveTimestamp,
      validationScore: validationScore ?? this.validationScore,
      suspiciousFields: suspiciousFields ?? this.suspiciousFields,
      consistencyWarnings: consistencyWarnings ?? this.consistencyWarnings,
      deviceDbResults: deviceDbResults ?? this.deviceDbResults,
      errorMessage: errorMessage,
      successMessage: successMessage,
    );
  }
}

/// Notifier for DeviceMask page state.
class DeviceMaskNotifier extends StateNotifier<DeviceMaskState> {
  DeviceMaskNotifier() : super(const DeviceMaskState());

  /// Generate a correlated fingerprint via Rust native layer.
  Future<Map<String, dynamic>?> generateFingerprint({
    String? brand,
    String? model,
  }) async {
    state = state.copyWith(isLoading: true, errorMessage: null);
    try {
      final resultJson = await TigerPlatformBridge.generateFingerprint(
        brand: brand,
        model: model,
      );
      final result = jsonDecode(resultJson) as Map<String, dynamic>;
      state = state.copyWith(isLoading: false);
      return result;
    } catch (e) {
      state = state.copyWith(
        isLoading: false,
        errorMessage: 'Failed to generate fingerprint: $e',
      );
      return null;
    }
  }

  /// One-key new device: generate + apply + persist in one action.
  ///
  /// Invokes the OneKeyProvider via MethodChannel to generate a complete
  /// correlated fingerprint, apply it as the active profile, persist to
  /// MMKV_Store, and notify ConfigProvider — all within 200ms target.
  /// Returns the generated profile data on success.
  Future<Map<String, dynamic>?> oneKeyNewDevice() async {
    state = state.copyWith(isApplyingOneKey: true, errorMessage: null);
    try {
      final stopwatch = Stopwatch()..start();

      // 1. Generate a complete correlated fingerprint via Rust core
      final resultJson = await TigerPlatformBridge.generateFingerprint();
      final profileData = jsonDecode(resultJson) as Map<String, dynamic>;

      // 2. Apply the profile: persist to MMKV and notify ConfigProvider
      //    This single call handles MMKV write + ContentProvider notify
      final applied = await TigerPlatformBridge.applyOneKeyProfile(resultJson);

      stopwatch.stop();
      final elapsed = stopwatch.elapsedMilliseconds;

      if (!applied) {
        state = state.copyWith(
          isApplyingOneKey: false,
          errorMessage: '一键换机失败：配置应用失败',
        );
        return null;
      }

      state = state.copyWith(
        isApplyingOneKey: false,
        lastSaveTimestamp: DateTime.now(),
        successMessage: '一键换机成功 (${elapsed}ms)',
      );
      return profileData;
    } catch (e) {
      state = state.copyWith(
        isApplyingOneKey: false,
        errorMessage: '一键换机失败: $e',
      );
      return null;
    }
  }

  /// Save current profile fields to MMKV_Store and notify ConfigProvider.
  ///
  /// Persists the given profile data via the platform layer which writes
  /// to MMKV in multi-process mode and triggers ContentProvider notification
  /// for all active Xposed hook instances to hot-reload.
  /// Target latency: < 200ms.
  Future<bool> saveProfile(Map<String, dynamic> profileData) async {
    state = state.copyWith(isSaving: true, errorMessage: null);
    try {
      final stopwatch = Stopwatch()..start();

      final profileJson = jsonEncode(profileData);
      final success = await TigerPlatformBridge.updateProfile(
        'active',
        profileJson,
      );

      // Notify ConfigProvider to propagate changes to Xposed hooks
      if (success) {
        await TigerPlatformBridge.activateProfile('active');
      }

      stopwatch.stop();
      final elapsed = stopwatch.elapsedMilliseconds;

      if (!success) {
        state = state.copyWith(
          isSaving: false,
          errorMessage: '保存失败：写入 MMKV 失败',
        );
        return false;
      }

      state = state.copyWith(
        isSaving: false,
        lastSaveTimestamp: DateTime.now(),
        successMessage: '已保存 (${elapsed}ms)',
      );
      return true;
    } catch (e) {
      state = state.copyWith(
        isSaving: false,
        errorMessage: '保存失败: $e',
      );
      return false;
    }
  }

  /// Validate the current profile via AI Validator.
  Future<void> validateProfile(Map<String, dynamic> profileData) async {
    state = state.copyWith(isValidating: true, errorMessage: null);
    try {
      final result = await TigerPlatformBridge.validateFingerprint(
        jsonEncode(profileData),
      );
      final score = (result['score'] as num?)?.toDouble() ?? 0.0;
      final suspicious = (result['suspiciousFields'] as List?)
              ?.cast<String>() ??
          [];
      state = state.copyWith(
        isValidating: false,
        validationScore: score,
        suspiciousFields: suspicious,
      );
    } catch (e) {
      state = state.copyWith(
        isValidating: false,
        errorMessage: 'Validation failed: $e',
      );
    }
  }

  /// Search DeviceDB for a model to fill fields.
  Future<void> searchDeviceDb(String query) async {
    if (query.trim().isEmpty) {
      state = state.copyWith(deviceDbResults: []);
      return;
    }
    state = state.copyWith(isSearchingDb: true, errorMessage: null);
    try {
      final results = await TigerPlatformBridge.searchDeviceDb(query);
      state = state.copyWith(
        isSearchingDb: false,
        deviceDbResults: results,
      );
    } catch (e) {
      state = state.copyWith(
        isSearchingDb: false,
        errorMessage: 'DeviceDB search failed: $e',
      );
    }
  }

  /// Update consistency warnings based on current field values.
  void updateConsistencyWarnings({
    required String brand,
    required String model,
    required String manufacturer,
    required String fingerprint,
    required String hardware,
    required String board,
  }) {
    final warnings = FieldConsistencyChecker.check(
      brand: brand,
      model: model,
      manufacturer: manufacturer,
      fingerprint: fingerprint,
      hardware: hardware,
      board: board,
    );
    state = state.copyWith(consistencyWarnings: warnings);
  }

  /// Clear validation results.
  void clearValidation() {
    state = state.copyWith(
      validationScore: null,
      suspiciousFields: [],
    );
  }

  /// Clear error message.
  void clearError() {
    state = state.copyWith(errorMessage: null);
  }

  /// Clear success message.
  void clearSuccess() {
    state = state.copyWith(successMessage: null);
  }
}

/// Provider for DeviceMask page state.
final deviceMaskProvider =
    StateNotifierProvider.autoDispose<DeviceMaskNotifier, DeviceMaskState>(
  (ref) => DeviceMaskNotifier(),
);

// ─────────────────────────────────────────────────────────────────────────────
// DeviceMaskPage Widget
// ─────────────────────────────────────────────────────────────────────────────

/// Page for editing device hardware identifiers with real-time validation.
///
/// Provides form fields for all Build.* properties, IMEI, MAC addresses,
/// and other hardware identifiers. Includes DeviceDB search, randomization,
/// and AI validation features.
class DeviceMaskPage extends ConsumerStatefulWidget {
  const DeviceMaskPage({super.key, this.initialConfig});

  /// Optional initial device configuration to populate fields.
  final Map<String, dynamic>? initialConfig;

  @override
  ConsumerState<DeviceMaskPage> createState() => _DeviceMaskPageState();
}

class _DeviceMaskPageState extends ConsumerState<DeviceMaskPage> {
  final _formKey = GlobalKey<FormState>();
  final _scrollController = ScrollController();

  // ── Build.* field controllers ──
  late final TextEditingController _brandController;
  late final TextEditingController _modelController;
  late final TextEditingController _manufacturerController;
  late final TextEditingController _productController;
  late final TextEditingController _deviceController;
  late final TextEditingController _hardwareController;
  late final TextEditingController _boardController;
  late final TextEditingController _displayController;
  late final TextEditingController _fingerprintController;
  late final TextEditingController _serialController;
  late final TextEditingController _hostController;
  late final TextEditingController _buildIdController;
  late final TextEditingController _tagsController;
  late final TextEditingController _typeController;
  late final TextEditingController _bootloaderController;
  late final TextEditingController _radioController;
  late final TextEditingController _userController;
  late final TextEditingController _cpuAbiController;
  late final TextEditingController _cpuAbi2Controller;
  late final TextEditingController _supportedAbisController;

  // ── Version fields ──
  late final TextEditingController _sdkIntController;
  late final TextEditingController _releaseController;
  late final TextEditingController _securityPatchController;
  late final TextEditingController _incrementalController;
  late final TextEditingController _codenameController;
  late final TextEditingController _baseOsController;

  // ── Identifier fields ──
  late final TextEditingController _androidIdController;
  late final TextEditingController _imeiController;
  late final TextEditingController _imei2Controller;
  late final TextEditingController _meidController;
  late final TextEditingController _macWifiController;
  late final TextEditingController _macBluetoothController;
  late final TextEditingController _macEthController;
  late final TextEditingController _widevineIdController;
  late final TextEditingController _gsfIdController;

  // ── DeviceDB search ──
  final _searchController = TextEditingController();
  bool _showDbSearchResults = false;

  @override
  void initState() {
    super.initState();
    _initControllers();
    if (widget.initialConfig != null) {
      _populateFromConfig(widget.initialConfig!);
    }
  }

  void _initControllers() {
    _brandController = TextEditingController();
    _modelController = TextEditingController();
    _manufacturerController = TextEditingController();
    _productController = TextEditingController();
    _deviceController = TextEditingController();
    _hardwareController = TextEditingController();
    _boardController = TextEditingController();
    _displayController = TextEditingController();
    _fingerprintController = TextEditingController();
    _serialController = TextEditingController();
    _hostController = TextEditingController();
    _buildIdController = TextEditingController();
    _tagsController = TextEditingController();
    _typeController = TextEditingController();
    _bootloaderController = TextEditingController();
    _radioController = TextEditingController();
    _userController = TextEditingController();
    _cpuAbiController = TextEditingController();
    _cpuAbi2Controller = TextEditingController();
    _supportedAbisController = TextEditingController();
    _sdkIntController = TextEditingController();
    _releaseController = TextEditingController();
    _securityPatchController = TextEditingController();
    _incrementalController = TextEditingController();
    _codenameController = TextEditingController();
    _baseOsController = TextEditingController();
    _androidIdController = TextEditingController();
    _imeiController = TextEditingController();
    _imei2Controller = TextEditingController();
    _meidController = TextEditingController();
    _macWifiController = TextEditingController();
    _macBluetoothController = TextEditingController();
    _macEthController = TextEditingController();
    _widevineIdController = TextEditingController();
    _gsfIdController = TextEditingController();
  }

  @override
  void dispose() {
    _scrollController.dispose();
    _brandController.dispose();
    _modelController.dispose();
    _manufacturerController.dispose();
    _productController.dispose();
    _deviceController.dispose();
    _hardwareController.dispose();
    _boardController.dispose();
    _displayController.dispose();
    _fingerprintController.dispose();
    _serialController.dispose();
    _hostController.dispose();
    _buildIdController.dispose();
    _tagsController.dispose();
    _typeController.dispose();
    _bootloaderController.dispose();
    _radioController.dispose();
    _userController.dispose();
    _cpuAbiController.dispose();
    _cpuAbi2Controller.dispose();
    _supportedAbisController.dispose();
    _sdkIntController.dispose();
    _releaseController.dispose();
    _securityPatchController.dispose();
    _incrementalController.dispose();
    _codenameController.dispose();
    _baseOsController.dispose();
    _androidIdController.dispose();
    _imeiController.dispose();
    _imei2Controller.dispose();
    _meidController.dispose();
    _macWifiController.dispose();
    _macBluetoothController.dispose();
    _macEthController.dispose();
    _widevineIdController.dispose();
    _gsfIdController.dispose();
    _searchController.dispose();
    super.dispose();
  }

  /// Populate all form fields from a config map (DeviceDB entry or generated fingerprint).
  void _populateFromConfig(Map<String, dynamic> config) {
    _brandController.text = config['brand'] as String? ?? '';
    _modelController.text = config['model'] as String? ?? '';
    _manufacturerController.text = config['manufacturer'] as String? ?? '';
    _productController.text = config['product'] as String? ?? '';
    _deviceController.text = config['device'] as String? ?? '';
    _hardwareController.text = config['hardware'] as String? ?? '';
    _boardController.text = config['board'] as String? ?? '';
    _displayController.text = config['display'] as String? ?? '';
    _fingerprintController.text = config['fingerprint'] as String? ?? '';
    _serialController.text = config['serial'] as String? ?? '';
    _hostController.text = config['host'] as String? ?? '';
    _buildIdController.text = config['buildId'] as String? ?? '';
    _tagsController.text = config['tags'] as String? ?? '';
    _typeController.text = config['type'] as String? ?? '';
    _bootloaderController.text = config['bootloader'] as String? ?? '';
    _radioController.text = config['radio'] as String? ?? '';
    _userController.text = config['user'] as String? ?? '';
    _cpuAbiController.text = config['cpuAbi'] as String? ?? '';
    _cpuAbi2Controller.text = config['cpuAbi2'] as String? ?? '';
    _supportedAbisController.text =
        (config['supportedAbis'] as List?)?.join(', ') ??
            config['supported_abis'] as String? ??
            '';
    _sdkIntController.text = (config['sdkInt'] ?? config['sdk_int'] ?? '').toString();
    _releaseController.text = config['release'] as String? ?? '';
    _securityPatchController.text =
        config['securityPatch'] as String? ?? config['security_patch'] as String? ?? '';
    _incrementalController.text = config['incremental'] as String? ?? '';
    _codenameController.text = config['codename'] as String? ?? '';
    _baseOsController.text = config['baseOs'] as String? ?? config['base_os'] as String? ?? '';
    _androidIdController.text = config['androidId'] as String? ?? config['android_id'] as String? ?? '';
    _imeiController.text = config['imei'] as String? ?? '';
    _imei2Controller.text = config['imei2'] as String? ?? '';
    _meidController.text = config['meid'] as String? ?? '';
    _macWifiController.text = config['macWifi'] as String? ?? config['mac_wifi'] as String? ?? '';
    _macBluetoothController.text =
        config['macBluetooth'] as String? ?? config['mac_bluetooth'] as String? ?? '';
    _macEthController.text = config['macEth'] as String? ?? config['mac_eth'] as String? ?? '';
    _widevineIdController.text =
        config['widevineId'] as String? ?? config['widevine_id'] as String? ?? '';
    _gsfIdController.text = config['gsfId'] as String? ?? config['gsf_id'] as String? ?? '';

    // Trigger consistency check after populating
    _checkConsistency();
  }

  /// Collect all form fields into a map for validation/saving.
  Map<String, dynamic> _collectFormData() {
    return {
      'brand': _brandController.text,
      'model': _modelController.text,
      'manufacturer': _manufacturerController.text,
      'product': _productController.text,
      'device': _deviceController.text,
      'hardware': _hardwareController.text,
      'board': _boardController.text,
      'display': _displayController.text,
      'fingerprint': _fingerprintController.text,
      'serial': _serialController.text,
      'host': _hostController.text,
      'buildId': _buildIdController.text,
      'tags': _tagsController.text,
      'type': _typeController.text,
      'bootloader': _bootloaderController.text,
      'radio': _radioController.text,
      'user': _userController.text,
      'cpuAbi': _cpuAbiController.text,
      'cpuAbi2': _cpuAbi2Controller.text,
      'supportedAbis': _supportedAbisController.text,
      'sdkInt': int.tryParse(_sdkIntController.text) ?? 0,
      'release': _releaseController.text,
      'securityPatch': _securityPatchController.text,
      'incremental': _incrementalController.text,
      'codename': _codenameController.text,
      'baseOs': _baseOsController.text,
      'androidId': _androidIdController.text,
      'imei': _imeiController.text,
      'imei2': _imei2Controller.text,
      'meid': _meidController.text,
      'macWifi': _macWifiController.text,
      'macBluetooth': _macBluetoothController.text,
      'macEth': _macEthController.text,
      'widevineId': _widevineIdController.text,
      'gsfId': _gsfIdController.text,
    };
  }

  /// Run consistency check on current field values.
  void _checkConsistency() {
    ref.read(deviceMaskProvider.notifier).updateConsistencyWarnings(
          brand: _brandController.text,
          model: _modelController.text,
          manufacturer: _manufacturerController.text,
          fingerprint: _fingerprintController.text,
          hardware: _hardwareController.text,
          board: _boardController.text,
        );
  }

  /// Handle "Generate from DeviceDB" button.
  Future<void> _onSearchDeviceDb() async {
    setState(() => _showDbSearchResults = true);
    await ref
        .read(deviceMaskProvider.notifier)
        .searchDeviceDb(_searchController.text);
  }

  /// Handle selecting a device from DeviceDB results.
  void _onSelectDevice(Map<String, dynamic> device) {
    // Map DeviceDB entry format to form fields
    final build = device['build'] as Map<String, dynamic>? ?? {};
    final mapped = <String, dynamic>{
      'brand': device['brand'] ?? '',
      'model': device['model'] ?? '',
      'manufacturer': device['brand'] ?? '', // Usually same as brand
      'product': build['product'] ?? '',
      'device': build['device'] ?? '',
      'hardware': build['hardware'] ?? '',
      'board': build['board'] ?? '',
      'display': build['display'] ?? '',
      'fingerprint': build['fingerprint'] ?? '',
      'bootloader': build['bootloader'] ?? '',
      'radio': build['radio'] ?? '',
      'sdkInt': build['sdk_int'] ?? build['sdkInt'] ?? '',
      'release': build['release'] ?? '',
      'securityPatch': build['security_patch'] ?? build['securityPatch'] ?? '',
      'incremental': build['incremental'] ?? '',
    };
    _populateFromConfig(mapped);
    setState(() => _showDbSearchResults = false);
    _searchController.clear();

    ScaffoldMessenger.of(context).showSnackBar(
      SnackBar(
        content: Text(
          'Filled from: ${device['marketing_name'] ?? device['model']}',
        ),
      ),
    );
  }

  /// Handle "Randomize" button — generate new correlated fingerprint via Rust.
  Future<void> _onRandomize() async {
    final result = await ref.read(deviceMaskProvider.notifier).generateFingerprint();
    if (result != null) {
      _populateFromConfig(result);
      ScaffoldMessenger.of(context).showSnackBar(
        const SnackBar(content: Text('Generated new correlated fingerprint')),
      );
    }
  }

  /// Handle "Validate" button — run AI validator.
  Future<void> _onValidate() async {
    final data = _collectFormData();
    await ref.read(deviceMaskProvider.notifier).validateProfile(data);
  }

  /// Handle "一键换机" FAB — generate + apply + persist in one action.
  Future<void> _onOneKeyNewDevice() async {
    final result = await ref.read(deviceMaskProvider.notifier).oneKeyNewDevice();
    if (result != null && mounted) {
      _populateFromConfig(result);
      ScaffoldMessenger.of(context).showSnackBar(
        SnackBar(
          content: const Text('一键换机成功 — 新设备指纹已生效'),
          backgroundColor: Theme.of(context).colorScheme.primaryContainer,
          behavior: SnackBarBehavior.floating,
        ),
      );
    }
  }

  /// Save the current form data — persist to MMKV and notify ConfigProvider.
  Future<void> _onSave() async {
    if (_formKey.currentState?.validate() ?? false) {
      final data = _collectFormData();
      final success = await ref.read(deviceMaskProvider.notifier).saveProfile(data);
      if (success && mounted) {
        ScaffoldMessenger.of(context).showSnackBar(
          SnackBar(
            content: const Text('配置已保存并同步至 Hook 模块'),
            backgroundColor: Theme.of(context).colorScheme.primaryContainer,
            behavior: SnackBarBehavior.floating,
          ),
        );
      }
    }
  }

  @override
  Widget build(BuildContext context) {
    final state = ref.watch(deviceMaskProvider);

    return Scaffold(
      appBar: AppBar(
        title: const Text('Device Mask'),
        actions: [
          if (state.isLoading || state.isValidating || state.isSaving)
            const Padding(
              padding: EdgeInsets.only(right: 16),
              child: SizedBox(
                width: 20,
                height: 20,
                child: CircularProgressIndicator(strokeWidth: 2),
              ),
            ),
          IconButton(
            icon: const Icon(Icons.save_outlined),
            tooltip: '保存配置',
            onPressed: state.isBusy ? null : _onSave,
          ),
        ],
      ),
      // ── 一键换机 FAB ──
      // Material Design 3 extended FAB with 48dp minimum touch target.
      floatingActionButton: FloatingActionButton.extended(
        onPressed: state.isApplyingOneKey ? null : _onOneKeyNewDevice,
        icon: state.isApplyingOneKey
            ? const SizedBox(
                width: 20,
                height: 20,
                child: CircularProgressIndicator(strokeWidth: 2),
              )
            : const Icon(Icons.phone_android),
        label: const Text('一键换机'),
        tooltip: '生成并应用全新设备指纹',
        // Ensure minimum 48dp touch target per Material Design 3 guidelines
      ),
      body: Form(
        key: _formKey,
        child: ListView(
          controller: _scrollController,
          padding: const EdgeInsets.all(16),
          children: [
            // ── Action Buttons Row ──
            _buildActionButtons(context, state),
            const SizedBox(height: 16),

            // ── Validation Score Display ──
            if (state.validationScore != null)
              _buildValidationScoreCard(context, state),
            if (state.validationScore != null) const SizedBox(height: 16),

            // ── Consistency Warnings ──
            if (state.consistencyWarnings.isNotEmpty)
              _buildConsistencyWarnings(context, state),
            if (state.consistencyWarnings.isNotEmpty) const SizedBox(height: 16),

            // ── Error Message ──
            if (state.errorMessage != null)
              _buildErrorBanner(context, state.errorMessage!),
            if (state.errorMessage != null) const SizedBox(height: 16),

            // ── DeviceDB Search Section ──
            _buildDeviceDbSearch(context, state),
            const SizedBox(height: 16),

            // ── Build Properties Section ──
            _buildSectionHeader(context, 'Build Properties', Icons.phone_android_outlined),
            const SizedBox(height: 8),
            _buildBuildPropertiesSection(context),
            const SizedBox(height: 24),

            // ── Version Section ──
            _buildSectionHeader(context, 'Version Info', Icons.system_update_outlined),
            const SizedBox(height: 8),
            _buildVersionSection(context),
            const SizedBox(height: 24),

            // ── Hardware Identifiers Section ──
            _buildSectionHeader(context, 'Hardware Identifiers', Icons.fingerprint_outlined),
            const SizedBox(height: 8),
            _buildIdentifiersSection(context),
            const SizedBox(height: 24),

            // ── Network Addresses Section ──
            _buildSectionHeader(context, 'Network Addresses', Icons.wifi_outlined),
            const SizedBox(height: 8),
            _buildNetworkSection(context),
            const SizedBox(height: 24),

            // ── DRM & Services Section ──
            _buildSectionHeader(context, 'DRM & Services', Icons.security_outlined),
            const SizedBox(height: 8),
            _buildDrmSection(context),
            const SizedBox(height: 32),
          ],
        ),
      ),
    );
  }

  // ─────────────────────────────────────────────────────────────────────────
  // Action Buttons
  // ─────────────────────────────────────────────────────────────────────────

  Widget _buildActionButtons(BuildContext context, DeviceMaskState state) {
    return Wrap(
      spacing: 8,
      runSpacing: 8,
      children: [
        FilledButton.icon(
          onPressed: state.isLoading ? null : _onRandomize,
          icon: const Icon(Icons.shuffle, size: 18),
          label: const Text('Randomize'),
          style: FilledButton.styleFrom(
            minimumSize: Size.zero,
            padding: const EdgeInsets.symmetric(horizontal: 16, vertical: 12),
          ),
        ),
        FilledButton.tonalIcon(
          onPressed: state.isValidating ? null : _onValidate,
          icon: const Icon(Icons.verified_outlined, size: 18),
          label: const Text('Validate'),
          style: FilledButton.styleFrom(
            minimumSize: Size.zero,
            padding: const EdgeInsets.symmetric(horizontal: 16, vertical: 12),
          ),
        ),
        OutlinedButton.icon(
          onPressed: () {
            // Clear all fields
            _formKey.currentState?.reset();
            _initControllers();
            ref.read(deviceMaskProvider.notifier).clearValidation();
            setState(() {});
          },
          icon: const Icon(Icons.clear_all, size: 18),
          label: const Text('Clear'),
          style: OutlinedButton.styleFrom(
            minimumSize: Size.zero,
            padding: const EdgeInsets.symmetric(horizontal: 16, vertical: 12),
          ),
        ),
      ],
    );
  }

  // ─────────────────────────────────────────────────────────────────────────
  // Validation Score Card
  // ─────────────────────────────────────────────────────────────────────────

  Widget _buildValidationScoreCard(BuildContext context, DeviceMaskState state) {
    final theme = Theme.of(context);
    final colorScheme = theme.colorScheme;
    final score = state.validationScore!;

    Color scoreColor;
    String scoreLabel;
    IconData scoreIcon;
    if (score >= 80) {
      scoreColor = Colors.green;
      scoreLabel = 'Excellent';
      scoreIcon = Icons.check_circle;
    } else if (score >= 70) {
      scoreColor = Colors.lightGreen;
      scoreLabel = 'Good';
      scoreIcon = Icons.check_circle_outline;
    } else if (score >= 50) {
      scoreColor = Colors.orange;
      scoreLabel = 'Fair';
      scoreIcon = Icons.warning_amber;
    } else {
      scoreColor = Colors.red;
      scoreLabel = 'Poor';
      scoreIcon = Icons.error_outline;
    }

    return TigerCard(
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          Row(
            children: [
              Icon(scoreIcon, color: scoreColor, size: 28),
              const SizedBox(width: 12),
              Expanded(
                child: Column(
                  crossAxisAlignment: CrossAxisAlignment.start,
                  children: [
                    Text(
                      'AI Naturalness Score',
                      style: theme.textTheme.titleSmall,
                    ),
                    const SizedBox(height: 4),
                    Text(
                      '$scoreLabel — ${score.toStringAsFixed(1)}/100',
                      style: theme.textTheme.headlineSmall?.copyWith(
                        color: scoreColor,
                        fontWeight: FontWeight.bold,
                      ),
                    ),
                  ],
                ),
              ),
            ],
          ),
          const SizedBox(height: 12),
          ClipRRect(
            borderRadius: BorderRadius.circular(4),
            child: LinearProgressIndicator(
              value: score / 100,
              backgroundColor: colorScheme.surfaceContainerHighest,
              color: scoreColor,
              minHeight: 8,
            ),
          ),
          if (state.suspiciousFields.isNotEmpty) ...[
            const SizedBox(height: 12),
            Text(
              'Suspicious Fields:',
              style: theme.textTheme.labelMedium?.copyWith(
                color: colorScheme.error,
              ),
            ),
            const SizedBox(height: 4),
            Wrap(
              spacing: 6,
              runSpacing: 4,
              children: state.suspiciousFields.map((field) {
                return Chip(
                  label: Text(field, style: const TextStyle(fontSize: 12)),
                  backgroundColor: colorScheme.errorContainer,
                  labelStyle: TextStyle(color: colorScheme.onErrorContainer),
                  visualDensity: VisualDensity.compact,
                  materialTapTargetSize: MaterialTapTargetSize.shrinkWrap,
                );
              }).toList(),
            ),
          ],
          if (score < 70) ...[
            const SizedBox(height: 12),
            Text(
              'Score below threshold (70). Consider using "Randomize" for a '
              'consistent fingerprint or fix the flagged fields.',
              style: theme.textTheme.bodySmall?.copyWith(
                color: colorScheme.onSurfaceVariant,
              ),
            ),
          ],
        ],
      ),
    );
  }

  // ─────────────────────────────────────────────────────────────────────────
  // Consistency Warnings
  // ─────────────────────────────────────────────────────────────────────────

  Widget _buildConsistencyWarnings(BuildContext context, DeviceMaskState state) {
    final theme = Theme.of(context);
    final colorScheme = theme.colorScheme;

    return Container(
      padding: const EdgeInsets.all(12),
      decoration: BoxDecoration(
        color: colorScheme.tertiaryContainer.withOpacity(0.3),
        borderRadius: BorderRadius.circular(12),
        border: Border.all(color: colorScheme.tertiary.withOpacity(0.5)),
      ),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          Row(
            children: [
              Icon(Icons.warning_amber, color: colorScheme.tertiary, size: 20),
              const SizedBox(width: 8),
              Text(
                'Consistency Warnings',
                style: theme.textTheme.titleSmall?.copyWith(
                  color: colorScheme.tertiary,
                ),
              ),
            ],
          ),
          const SizedBox(height: 8),
          ...state.consistencyWarnings.map(
            (warning) => Padding(
              padding: const EdgeInsets.only(bottom: 4),
              child: Row(
                crossAxisAlignment: CrossAxisAlignment.start,
                children: [
                  Text('• ', style: TextStyle(color: colorScheme.tertiary)),
                  Expanded(
                    child: Text(
                      warning,
                      style: theme.textTheme.bodySmall?.copyWith(
                        color: colorScheme.onTertiaryContainer,
                      ),
                    ),
                  ),
                ],
              ),
            ),
          ),
        ],
      ),
    );
  }

  // ─────────────────────────────────────────────────────────────────────────
  // Error Banner
  // ─────────────────────────────────────────────────────────────────────────

  Widget _buildErrorBanner(BuildContext context, String message) {
    final colorScheme = Theme.of(context).colorScheme;

    return MaterialBanner(
      content: Text(message),
      backgroundColor: colorScheme.errorContainer,
      leading: Icon(Icons.error_outline, color: colorScheme.error),
      actions: [
        TextButton(
          onPressed: () => ref.read(deviceMaskProvider.notifier).clearError(),
          child: const Text('Dismiss'),
        ),
      ],
    );
  }

  // ─────────────────────────────────────────────────────────────────────────
  // DeviceDB Search
  // ─────────────────────────────────────────────────────────────────────────

  Widget _buildDeviceDbSearch(BuildContext context, DeviceMaskState state) {
    final theme = Theme.of(context);
    final colorScheme = theme.colorScheme;

    return TigerCard(
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          Row(
            children: [
              Icon(Icons.storage_outlined, color: colorScheme.primary, size: 20),
              const SizedBox(width: 8),
              Text('Generate from DeviceDB', style: theme.textTheme.titleSmall),
            ],
          ),
          const SizedBox(height: 12),
          Row(
            children: [
              Expanded(
                child: TextField(
                  controller: _searchController,
                  decoration: const InputDecoration(
                    hintText: 'Search model (e.g., "Galaxy S23", "Pixel 8")',
                    prefixIcon: Icon(Icons.search, size: 20),
                    isDense: true,
                  ),
                  onSubmitted: (_) => _onSearchDeviceDb(),
                ),
              ),
              const SizedBox(width: 8),
              FilledButton.tonal(
                onPressed: state.isSearchingDb ? null : _onSearchDeviceDb,
                style: FilledButton.styleFrom(
                  minimumSize: Size.zero,
                  padding: const EdgeInsets.symmetric(
                    horizontal: 16,
                    vertical: 14,
                  ),
                ),
                child: state.isSearchingDb
                    ? const SizedBox(
                        width: 16,
                        height: 16,
                        child: CircularProgressIndicator(strokeWidth: 2),
                      )
                    : const Text('Search'),
              ),
            ],
          ),
          if (_showDbSearchResults && state.deviceDbResults.isNotEmpty) ...[
            const SizedBox(height: 12),
            const Divider(),
            ConstrainedBox(
              constraints: const BoxConstraints(maxHeight: 200),
              child: ListView.builder(
                shrinkWrap: true,
                itemCount: state.deviceDbResults.length,
                itemBuilder: (context, index) {
                  final device = state.deviceDbResults[index];
                  final name = device['marketing_name'] as String? ??
                      device['model'] as String? ??
                      'Unknown';
                  final brand = device['brand'] as String? ?? '';
                  final year = device['year']?.toString() ?? '';

                  return ListTile(
                    dense: true,
                    leading: Icon(
                      Icons.phone_android,
                      color: colorScheme.primary,
                      size: 20,
                    ),
                    title: Text(name),
                    subtitle: Text('$brand • $year'),
                    trailing: FilledButton.tonal(
                      onPressed: () => _onSelectDevice(device),
                      style: FilledButton.styleFrom(
                        minimumSize: Size.zero,
                        padding: const EdgeInsets.symmetric(
                          horizontal: 12,
                          vertical: 6,
                        ),
                      ),
                      child: const Text('Fill', style: TextStyle(fontSize: 12)),
                    ),
                    onTap: () => _onSelectDevice(device),
                  );
                },
              ),
            ),
          ],
          if (_showDbSearchResults && state.deviceDbResults.isEmpty && !state.isSearchingDb) ...[
            const SizedBox(height: 12),
            Text(
              'No devices found. Try a different search term.',
              style: theme.textTheme.bodySmall?.copyWith(
                color: colorScheme.onSurfaceVariant,
              ),
            ),
          ],
        ],
      ),
    );
  }

  // ─────────────────────────────────────────────────────────────────────────
  // Section Header
  // ─────────────────────────────────────────────────────────────────────────

  Widget _buildSectionHeader(BuildContext context, String title, IconData icon) {
    final theme = Theme.of(context);
    final colorScheme = theme.colorScheme;

    return Row(
      children: [
        Icon(icon, color: colorScheme.primary, size: 22),
        const SizedBox(width: 8),
        Text(
          title,
          style: theme.textTheme.titleMedium?.copyWith(
            fontWeight: FontWeight.w600,
          ),
        ),
      ],
    );
  }

  // ─────────────────────────────────────────────────────────────────────────
  // Build Properties Section
  // ─────────────────────────────────────────────────────────────────────────

  Widget _buildBuildPropertiesSection(BuildContext context) {
    return Column(
      children: [
        Row(
          children: [
            Expanded(
              child: _buildTextField(
                controller: _brandController,
                label: 'Brand',
                hint: 'e.g., Samsung',
                onChanged: (_) => _checkConsistency(),
              ),
            ),
            const SizedBox(width: 12),
            Expanded(
              child: _buildTextField(
                controller: _modelController,
                label: 'Model',
                hint: 'e.g., SM-S918B',
                onChanged: (_) => _checkConsistency(),
              ),
            ),
          ],
        ),
        const SizedBox(height: 12),
        Row(
          children: [
            Expanded(
              child: _buildTextField(
                controller: _manufacturerController,
                label: 'Manufacturer',
                hint: 'e.g., samsung',
                onChanged: (_) => _checkConsistency(),
              ),
            ),
            const SizedBox(width: 12),
            Expanded(
              child: _buildTextField(
                controller: _productController,
                label: 'Product',
                hint: 'e.g., dm3q',
              ),
            ),
          ],
        ),
        const SizedBox(height: 12),
        Row(
          children: [
            Expanded(
              child: _buildTextField(
                controller: _deviceController,
                label: 'Device',
                hint: 'e.g., dm3q',
              ),
            ),
            const SizedBox(width: 12),
            Expanded(
              child: _buildTextField(
                controller: _hardwareController,
                label: 'Hardware',
                hint: 'e.g., qcom',
                onChanged: (_) => _checkConsistency(),
              ),
            ),
          ],
        ),
        const SizedBox(height: 12),
        Row(
          children: [
            Expanded(
              child: _buildTextField(
                controller: _boardController,
                label: 'Board',
                hint: 'e.g., kalama',
                onChanged: (_) => _checkConsistency(),
              ),
            ),
            const SizedBox(width: 12),
            Expanded(
              child: _buildTextField(
                controller: _displayController,
                label: 'Display',
                hint: 'e.g., UP1A.231005.007',
              ),
            ),
          ],
        ),
        const SizedBox(height: 12),
        _buildTextField(
          controller: _fingerprintController,
          label: 'Build.FINGERPRINT',
          hint: 'brand/product/device:ver/id/inc:type/tags',
          maxLines: 2,
          onChanged: (_) => _checkConsistency(),
          validator: (value) {
            if (value == null || value.isEmpty) return null;
            final regex = RegExp(
              r'^[a-zA-Z0-9]+/[a-zA-Z0-9_]+/[a-zA-Z0-9_]+:\d+',
            );
            if (!regex.hasMatch(value)) {
              return 'Invalid fingerprint format';
            }
            return null;
          },
        ),
        const SizedBox(height: 12),
        Row(
          children: [
            Expanded(
              child: _buildTextField(
                controller: _serialController,
                label: 'Serial',
                hint: 'e.g., RF8N90XXXXX',
              ),
            ),
            const SizedBox(width: 12),
            Expanded(
              child: _buildTextField(
                controller: _hostController,
                label: 'Host',
                hint: 'e.g., 21DJFC1A',
              ),
            ),
          ],
        ),
        const SizedBox(height: 12),
        Row(
          children: [
            Expanded(
              child: _buildTextField(
                controller: _buildIdController,
                label: 'Build ID',
                hint: 'e.g., UP1A.231005.007',
              ),
            ),
            const SizedBox(width: 12),
            Expanded(
              child: _buildTextField(
                controller: _tagsController,
                label: 'Tags',
                hint: 'e.g., release-keys',
              ),
            ),
          ],
        ),
        const SizedBox(height: 12),
        Row(
          children: [
            Expanded(
              child: _buildTextField(
                controller: _typeController,
                label: 'Type',
                hint: 'e.g., user',
              ),
            ),
            const SizedBox(width: 12),
            Expanded(
              child: _buildTextField(
                controller: _bootloaderController,
                label: 'Bootloader',
                hint: 'e.g., S918BXXS5CXA1',
              ),
            ),
          ],
        ),
        const SizedBox(height: 12),
        Row(
          children: [
            Expanded(
              child: _buildTextField(
                controller: _radioController,
                label: 'Radio',
                hint: 'e.g., S918BXXS5CXA1',
              ),
            ),
            const SizedBox(width: 12),
            Expanded(
              child: _buildTextField(
                controller: _userController,
                label: 'User',
                hint: 'e.g., dpi',
              ),
            ),
          ],
        ),
        const SizedBox(height: 12),
        Row(
          children: [
            Expanded(
              child: _buildTextField(
                controller: _cpuAbiController,
                label: 'CPU ABI',
                hint: 'e.g., arm64-v8a',
              ),
            ),
            const SizedBox(width: 12),
            Expanded(
              child: _buildTextField(
                controller: _cpuAbi2Controller,
                label: 'CPU ABI2',
                hint: 'e.g., armeabi-v7a',
              ),
            ),
          ],
        ),
        const SizedBox(height: 12),
        _buildTextField(
          controller: _supportedAbisController,
          label: 'Supported ABIs',
          hint: 'e.g., arm64-v8a, armeabi-v7a, armeabi',
        ),
      ],
    );
  }

  // ─────────────────────────────────────────────────────────────────────────
  // Version Section
  // ─────────────────────────────────────────────────────────────────────────

  Widget _buildVersionSection(BuildContext context) {
    return Column(
      children: [
        Row(
          children: [
            Expanded(
              child: _buildTextField(
                controller: _sdkIntController,
                label: 'SDK Int',
                hint: 'e.g., 34',
                keyboardType: TextInputType.number,
                inputFormatters: [FilteringTextInputFormatter.digitsOnly],
                validator: (value) {
                  if (value == null || value.isEmpty) return null;
                  final sdk = int.tryParse(value);
                  if (sdk == null) return 'Must be a number';
                  if (sdk < 29 || sdk > 35) {
                    return 'SDK must be 29-35 (Android 10-15)';
                  }
                  return null;
                },
              ),
            ),
            const SizedBox(width: 12),
            Expanded(
              child: _buildTextField(
                controller: _releaseController,
                label: 'Version Release',
                hint: 'e.g., 14',
              ),
            ),
          ],
        ),
        const SizedBox(height: 12),
        Row(
          children: [
            Expanded(
              child: _buildTextField(
                controller: _securityPatchController,
                label: 'Security Patch',
                hint: 'e.g., 2024-01-01',
                validator: (value) {
                  if (value == null || value.isEmpty) return null;
                  if (!RegExp(r'^\d{4}-\d{2}-\d{2}$').hasMatch(value)) {
                    return 'Format: YYYY-MM-DD';
                  }
                  return null;
                },
              ),
            ),
            const SizedBox(width: 12),
            Expanded(
              child: _buildTextField(
                controller: _incrementalController,
                label: 'Incremental',
                hint: 'e.g., S918BXXS5CXA1',
              ),
            ),
          ],
        ),
        const SizedBox(height: 12),
        Row(
          children: [
            Expanded(
              child: _buildTextField(
                controller: _codenameController,
                label: 'Codename',
                hint: 'e.g., REL',
              ),
            ),
            const SizedBox(width: 12),
            Expanded(
              child: _buildTextField(
                controller: _baseOsController,
                label: 'Base OS',
                hint: '(usually empty)',
              ),
            ),
          ],
        ),
      ],
    );
  }

  // ─────────────────────────────────────────────────────────────────────────
  // Hardware Identifiers Section
  // ─────────────────────────────────────────────────────────────────────────

  Widget _buildIdentifiersSection(BuildContext context) {
    return Column(
      children: [
        _buildTextField(
          controller: _androidIdController,
          label: 'Android ID',
          hint: '16-character hex string',
          validator: (value) {
            if (value == null || value.isEmpty) return null;
            if (value.length != 16) return 'Android ID must be 16 hex chars';
            if (!RegExp(r'^[0-9a-fA-F]{16}$').hasMatch(value)) {
              return 'Must be hexadecimal characters only';
            }
            return null;
          },
        ),
        const SizedBox(height: 12),
        Row(
          children: [
            Expanded(
              child: _buildTextField(
                controller: _imeiController,
                label: 'IMEI (Slot 1)',
                hint: '15-digit Luhn-valid',
                keyboardType: TextInputType.number,
                inputFormatters: [
                  FilteringTextInputFormatter.digitsOnly,
                  LengthLimitingTextInputFormatter(15),
                ],
                validator: ImeiValidator.validate,
              ),
            ),
            const SizedBox(width: 12),
            Expanded(
              child: _buildTextField(
                controller: _imei2Controller,
                label: 'IMEI (Slot 2)',
                hint: '15-digit Luhn-valid',
                keyboardType: TextInputType.number,
                inputFormatters: [
                  FilteringTextInputFormatter.digitsOnly,
                  LengthLimitingTextInputFormatter(15),
                ],
                validator: ImeiValidator.validate,
              ),
            ),
          ],
        ),
        const SizedBox(height: 12),
        _buildTextField(
          controller: _meidController,
          label: 'MEID',
          hint: '14-digit hex',
          validator: (value) {
            if (value == null || value.isEmpty) return null;
            if (value.length != 14) return 'MEID must be 14 hex chars';
            if (!RegExp(r'^[0-9A-Fa-f]{14}$').hasMatch(value)) {
              return 'Must be hexadecimal characters only';
            }
            return null;
          },
        ),
      ],
    );
  }

  // ─────────────────────────────────────────────────────────────────────────
  // Network Addresses Section
  // ─────────────────────────────────────────────────────────────────────────

  Widget _buildNetworkSection(BuildContext context) {
    return Column(
      children: [
        _buildTextField(
          controller: _macWifiController,
          label: 'WiFi MAC',
          hint: 'XX:XX:XX:XX:XX:XX',
          validator: MacValidator.validate,
        ),
        const SizedBox(height: 12),
        _buildTextField(
          controller: _macBluetoothController,
          label: 'Bluetooth MAC',
          hint: 'XX:XX:XX:XX:XX:XX',
          validator: MacValidator.validate,
        ),
        const SizedBox(height: 12),
        _buildTextField(
          controller: _macEthController,
          label: 'Ethernet MAC',
          hint: 'XX:XX:XX:XX:XX:XX (optional)',
          validator: MacValidator.validate,
        ),
      ],
    );
  }

  // ─────────────────────────────────────────────────────────────────────────
  // DRM & Services Section
  // ─────────────────────────────────────────────────────────────────────────

  Widget _buildDrmSection(BuildContext context) {
    return Column(
      children: [
        _buildTextField(
          controller: _widevineIdController,
          label: 'Widevine DRM ID',
          hint: 'Base64-encoded device unique ID',
        ),
        const SizedBox(height: 12),
        _buildTextField(
          controller: _gsfIdController,
          label: 'GSF ID',
          hint: 'Google Services Framework ID',
        ),
      ],
    );
  }

  // ─────────────────────────────────────────────────────────────────────────
  // Reusable Text Field Builder
  // ─────────────────────────────────────────────────────────────────────────

  Widget _buildTextField({
    required TextEditingController controller,
    required String label,
    String? hint,
    int maxLines = 1,
    TextInputType? keyboardType,
    List<TextInputFormatter>? inputFormatters,
    String? Function(String?)? validator,
    void Function(String)? onChanged,
  }) {
    return TextFormField(
      controller: controller,
      maxLines: maxLines,
      keyboardType: keyboardType,
      inputFormatters: inputFormatters,
      decoration: InputDecoration(
        labelText: label,
        hintText: hint,
        isDense: true,
        contentPadding: const EdgeInsets.symmetric(
          horizontal: 12,
          vertical: 14,
        ),
      ),
      validator: validator,
      onChanged: onChanged,
      autovalidateMode: AutovalidateMode.onUserInteraction,
    );
  }
}
