import 'dart:convert';
import 'dart:math';

import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';

import '../../../core/platform/method_channel.dart';
import '../../../shared/widgets/tiger_card.dart';

// ─────────────────────────────────────────────────────────────────────────────
// Data Models
// ─────────────────────────────────────────────────────────────────────────────

/// Defense category toggles for WebView fingerprint protection.
class WebViewDefenseConfig {
  final bool screenEnabled;
  final bool canvasEnabled;
  final bool webglEnabled;
  final bool audioEnabled;
  final bool fontEnabled;
  final bool navigatorEnabled;
  final bool batteryEnabled;

  const WebViewDefenseConfig({
    this.screenEnabled = true,
    this.canvasEnabled = true,
    this.webglEnabled = true,
    this.audioEnabled = true,
    this.fontEnabled = true,
    this.navigatorEnabled = true,
    this.batteryEnabled = true,
  });

  WebViewDefenseConfig copyWith({
    bool? screenEnabled,
    bool? canvasEnabled,
    bool? webglEnabled,
    bool? audioEnabled,
    bool? fontEnabled,
    bool? navigatorEnabled,
    bool? batteryEnabled,
  }) {
    return WebViewDefenseConfig(
      screenEnabled: screenEnabled ?? this.screenEnabled,
      canvasEnabled: canvasEnabled ?? this.canvasEnabled,
      webglEnabled: webglEnabled ?? this.webglEnabled,
      audioEnabled: audioEnabled ?? this.audioEnabled,
      fontEnabled: fontEnabled ?? this.fontEnabled,
      navigatorEnabled: navigatorEnabled ?? this.navigatorEnabled,
      batteryEnabled: batteryEnabled ?? this.batteryEnabled,
    );
  }

  Map<String, dynamic> toJson() => {
        'screenEnabled': screenEnabled,
        'canvasEnabled': canvasEnabled,
        'webglEnabled': webglEnabled,
        'audioEnabled': audioEnabled,
        'fontEnabled': fontEnabled,
        'navigatorEnabled': navigatorEnabled,
        'batteryEnabled': batteryEnabled,
      };

  factory WebViewDefenseConfig.fromJson(Map<String, dynamic> json) {
    return WebViewDefenseConfig(
      screenEnabled: json['screenEnabled'] as bool? ?? true,
      canvasEnabled: json['canvasEnabled'] as bool? ?? true,
      webglEnabled: json['webglEnabled'] as bool? ?? true,
      audioEnabled: json['audioEnabled'] as bool? ?? true,
      fontEnabled: json['fontEnabled'] as bool? ?? true,
      navigatorEnabled: json['navigatorEnabled'] as bool? ?? true,
      batteryEnabled: json['batteryEnabled'] as bool? ?? true,
    );
  }
}

/// Per-Profile noise seed configuration for deterministic fingerprint noise.
class NoiseSeedConfig {
  final int canvasSeed;
  final int audioSeed;

  const NoiseSeedConfig({
    this.canvasSeed = 0,
    this.audioSeed = 0,
  });

  NoiseSeedConfig copyWith({
    int? canvasSeed,
    int? audioSeed,
  }) {
    return NoiseSeedConfig(
      canvasSeed: canvasSeed ?? this.canvasSeed,
      audioSeed: audioSeed ?? this.audioSeed,
    );
  }

  Map<String, dynamic> toJson() => {
        'canvasSeed': canvasSeed,
        'audioSeed': audioSeed,
      };

  factory NoiseSeedConfig.fromJson(Map<String, dynamic> json) {
    return NoiseSeedConfig(
      canvasSeed: json['canvasSeed'] as int? ?? 0,
      audioSeed: json['audioSeed'] as int? ?? 0,
    );
  }
}

/// GPU information for WebGL spoofing.
class GpuInfo {
  final String vendor;
  final String renderer;

  const GpuInfo({
    this.vendor = '',
    this.renderer = '',
  });

  GpuInfo copyWith({
    String? vendor,
    String? renderer,
  }) {
    return GpuInfo(
      vendor: vendor ?? this.vendor,
      renderer: renderer ?? this.renderer,
    );
  }

  Map<String, dynamic> toJson() => {
        'vendor': vendor,
        'renderer': renderer,
      };

  factory GpuInfo.fromJson(Map<String, dynamic> json) {
    return GpuInfo(
      vendor: json['vendor'] as String? ?? '',
      renderer: json['renderer'] as String? ?? '',
    );
  }
}

/// User-Agent template with variable substitution support.
class UserAgentTemplate {
  final String template;
  final String? preview;

  const UserAgentTemplate({
    this.template = '',
    this.preview,
  });

  Map<String, dynamic> toJson() => {
        'template': template,
        if (preview != null) 'preview': preview,
      };

  factory UserAgentTemplate.fromJson(Map<String, dynamic> json) {
    return UserAgentTemplate(
      template: json['template'] as String? ?? '',
      preview: json['preview'] as String?,
    );
  }
}

/// Complete WebView shield configuration for a profile.
class WebViewShieldConfig {
  final WebViewDefenseConfig defense;
  final NoiseSeedConfig noiseSeed;
  final GpuInfo gpuInfo;
  final List<String> fontList;
  final UserAgentTemplate userAgent;
  final int hardwareConcurrency;
  final int deviceMemory;
  final String platform;
  final List<String> languages;

  const WebViewShieldConfig({
    this.defense = const WebViewDefenseConfig(),
    this.noiseSeed = const NoiseSeedConfig(),
    this.gpuInfo = const GpuInfo(),
    this.fontList = const [],
    this.userAgent = const UserAgentTemplate(),
    this.hardwareConcurrency = 8,
    this.deviceMemory = 8,
    this.platform = 'Linux armv8l',
    this.languages = const ['zh-CN', 'zh', 'en-US', 'en'],
  });

  WebViewShieldConfig copyWith({
    WebViewDefenseConfig? defense,
    NoiseSeedConfig? noiseSeed,
    GpuInfo? gpuInfo,
    List<String>? fontList,
    UserAgentTemplate? userAgent,
    int? hardwareConcurrency,
    int? deviceMemory,
    String? platform,
    List<String>? languages,
  }) {
    return WebViewShieldConfig(
      defense: defense ?? this.defense,
      noiseSeed: noiseSeed ?? this.noiseSeed,
      gpuInfo: gpuInfo ?? this.gpuInfo,
      fontList: fontList ?? this.fontList,
      userAgent: userAgent ?? this.userAgent,
      hardwareConcurrency: hardwareConcurrency ?? this.hardwareConcurrency,
      deviceMemory: deviceMemory ?? this.deviceMemory,
      platform: platform ?? this.platform,
      languages: languages ?? this.languages,
    );
  }

  Map<String, dynamic> toJson() => {
        'defense': defense.toJson(),
        'noiseSeed': noiseSeed.toJson(),
        'gpuInfo': gpuInfo.toJson(),
        'fontList': fontList,
        'userAgent': userAgent.toJson(),
        'hardwareConcurrency': hardwareConcurrency,
        'deviceMemory': deviceMemory,
        'platform': platform,
        'languages': languages,
      };

  factory WebViewShieldConfig.fromJson(Map<String, dynamic> json) {
    return WebViewShieldConfig(
      defense: json['defense'] != null
          ? WebViewDefenseConfig.fromJson(json['defense'] as Map<String, dynamic>)
          : const WebViewDefenseConfig(),
      noiseSeed: json['noiseSeed'] != null
          ? NoiseSeedConfig.fromJson(json['noiseSeed'] as Map<String, dynamic>)
          : const NoiseSeedConfig(),
      gpuInfo: json['gpuInfo'] != null
          ? GpuInfo.fromJson(json['gpuInfo'] as Map<String, dynamic>)
          : const GpuInfo(),
      fontList: (json['fontList'] as List?)?.cast<String>() ?? [],
      userAgent: json['userAgent'] != null
          ? UserAgentTemplate.fromJson(json['userAgent'] as Map<String, dynamic>)
          : const UserAgentTemplate(),
      hardwareConcurrency: json['hardwareConcurrency'] as int? ?? 8,
      deviceMemory: json['deviceMemory'] as int? ?? 8,
      platform: json['platform'] as String? ?? 'Linux armv8l',
      languages: (json['languages'] as List?)?.cast<String>() ??
          const ['zh-CN', 'zh', 'en-US', 'en'],
    );
  }
}


// ─────────────────────────────────────────────────────────────────────────────
// GPU Presets (from DeviceDB common entries)
// ─────────────────────────────────────────────────────────────────────────────

/// Common GPU vendor/renderer combinations from real devices.
class GpuPreset {
  final String label;
  final String vendor;
  final String renderer;

  const GpuPreset({
    required this.label,
    required this.vendor,
    required this.renderer,
  });
}

const List<GpuPreset> _gpuPresets = [
  GpuPreset(
    label: 'Qualcomm Adreno 740 (Snapdragon 8 Gen 2)',
    vendor: 'Qualcomm',
    renderer: 'Adreno (TM) 740',
  ),
  GpuPreset(
    label: 'Qualcomm Adreno 730 (Snapdragon 8 Gen 1)',
    vendor: 'Qualcomm',
    renderer: 'Adreno (TM) 730',
  ),
  GpuPreset(
    label: 'Qualcomm Adreno 660 (Snapdragon 888)',
    vendor: 'Qualcomm',
    renderer: 'Adreno (TM) 660',
  ),
  GpuPreset(
    label: 'Qualcomm Adreno 650 (Snapdragon 865)',
    vendor: 'Qualcomm',
    renderer: 'Adreno (TM) 650',
  ),
  GpuPreset(
    label: 'Qualcomm Adreno 620 (Snapdragon 765G)',
    vendor: 'Qualcomm',
    renderer: 'Adreno (TM) 620',
  ),
  GpuPreset(
    label: 'ARM Mali-G710 MC10 (Exynos 2200)',
    vendor: 'ARM',
    renderer: 'Mali-G710 MC10',
  ),
  GpuPreset(
    label: 'ARM Mali-G78 MP24 (Exynos 2100)',
    vendor: 'ARM',
    renderer: 'Mali-G78 MP24',
  ),
  GpuPreset(
    label: 'ARM Mali-G77 MC9 (Exynos 990)',
    vendor: 'ARM',
    renderer: 'Mali-G77 MC9',
  ),
  GpuPreset(
    label: 'ARM Mali-G610 MC6 (Dimensity 9200)',
    vendor: 'ARM',
    renderer: 'Mali-G610 MC6',
  ),
  GpuPreset(
    label: 'ARM Mali-G510 MC6 (Dimensity 8100)',
    vendor: 'ARM',
    renderer: 'Mali-G510 MC6',
  ),
  GpuPreset(
    label: 'Google Custom GPU (Tensor G3)',
    vendor: 'ARM',
    renderer: 'Mali-G715 MC7',
  ),
  GpuPreset(
    label: 'Google Custom GPU (Tensor G2)',
    vendor: 'ARM',
    renderer: 'Mali-G710 MP7',
  ),
];

// ─────────────────────────────────────────────────────────────────────────────
// Default Font Lists (by device brand)
// ─────────────────────────────────────────────────────────────────────────────

const Map<String, List<String>> _defaultFontLists = {
  'Samsung': [
    'Roboto', 'Noto Sans', 'Noto Sans CJK', 'SamsungOne',
    'SEC One UI', 'DroidSans', 'DroidSansMono', 'DroidSerif',
    'NotoColorEmoji', 'NotoSansSymbols', 'Cutive Mono',
    'Dancing Script', 'Carrois Gothic SC', 'Coming Soon',
  ],
  'Xiaomi': [
    'Roboto', 'Noto Sans', 'Noto Sans CJK', 'MiSans',
    'MiLanPro', 'DroidSans', 'DroidSansMono', 'DroidSerif',
    'NotoColorEmoji', 'NotoSansSymbols', 'Cutive Mono',
    'Dancing Script', 'Carrois Gothic SC', 'Coming Soon',
  ],
  'Google Pixel': [
    'Roboto', 'Noto Sans', 'Noto Sans CJK', 'Google Sans',
    'Product Sans', 'DroidSans', 'DroidSansMono', 'DroidSerif',
    'NotoColorEmoji', 'NotoSansSymbols', 'Cutive Mono',
    'Dancing Script', 'Carrois Gothic SC', 'Coming Soon',
  ],
  'AOSP (Generic)': [
    'Roboto', 'Noto Sans', 'Noto Sans CJK',
    'DroidSans', 'DroidSansMono', 'DroidSerif',
    'NotoColorEmoji', 'NotoSansSymbols', 'Cutive Mono',
    'Dancing Script', 'Carrois Gothic SC', 'Coming Soon',
  ],
};

// ─────────────────────────────────────────────────────────────────────────────
// User-Agent Templates
// ─────────────────────────────────────────────────────────────────────────────

/// Predefined UA templates with variable placeholders.
class UaTemplatePreset {
  final String label;
  final String template;

  const UaTemplatePreset({required this.label, required this.template});
}

const List<UaTemplatePreset> _uaTemplatePresets = [
  UaTemplatePreset(
    label: 'Chrome Android (Default)',
    template:
        'Mozilla/5.0 (Linux; Android {VERSION}; {MODEL} Build/{BUILD_ID}) '
        'AppleWebKit/537.36 (KHTML, like Gecko) Chrome/{CHROME_VER} Mobile Safari/537.36',
  ),
  UaTemplatePreset(
    label: 'Chrome Android Tablet',
    template:
        'Mozilla/5.0 (Linux; Android {VERSION}; {MODEL} Build/{BUILD_ID}) '
        'AppleWebKit/537.36 (KHTML, like Gecko) Chrome/{CHROME_VER} Safari/537.36',
  ),
  UaTemplatePreset(
    label: 'Samsung Browser',
    template:
        'Mozilla/5.0 (Linux; Android {VERSION}; {MODEL} Build/{BUILD_ID}) '
        'AppleWebKit/537.36 (KHTML, like Gecko) SamsungBrowser/23.0 Chrome/{CHROME_VER} Mobile Safari/537.36',
  ),
  UaTemplatePreset(
    label: 'Firefox Android',
    template:
        'Mozilla/5.0 (Android {VERSION}; Mobile; rv:121.0) Gecko/121.0 Firefox/121.0',
  ),
  UaTemplatePreset(
    label: 'WebView (System)',
    template:
        'Mozilla/5.0 (Linux; Android {VERSION}; {MODEL} Build/{BUILD_ID}; wv) '
        'AppleWebKit/537.36 (KHTML, like Gecko) Version/4.0 Chrome/{CHROME_VER} Mobile Safari/537.36',
  ),
];

// ─────────────────────────────────────────────────────────────────────────────
// State Management (Riverpod)
// ─────────────────────────────────────────────────────────────────────────────

/// State for the WebViewShield page.
class WebViewShieldState {
  const WebViewShieldState({
    this.isLoading = false,
    this.isSaving = false,
    this.config = const WebViewShieldConfig(),
    this.errorMessage,
    this.successMessage,
  });

  final bool isLoading;
  final bool isSaving;
  final WebViewShieldConfig config;
  final String? errorMessage;
  final String? successMessage;

  WebViewShieldState copyWith({
    bool? isLoading,
    bool? isSaving,
    WebViewShieldConfig? config,
    String? errorMessage,
    String? successMessage,
  }) {
    return WebViewShieldState(
      isLoading: isLoading ?? this.isLoading,
      isSaving: isSaving ?? this.isSaving,
      config: config ?? this.config,
      errorMessage: errorMessage,
      successMessage: successMessage,
    );
  }
}

/// Notifier for WebViewShield page state.
class WebViewShieldNotifier extends StateNotifier<WebViewShieldState> {
  WebViewShieldNotifier() : super(const WebViewShieldState());

  /// Load WebView shield config from the active profile.
  Future<void> loadConfig() async {
    state = state.copyWith(isLoading: true, errorMessage: null);
    try {
      final activeId = await TigerPlatformBridge.getActiveProfileId();
      if (activeId == null) {
        state = state.copyWith(
          isLoading: false,
          errorMessage: 'No active profile. Please activate a profile first.',
        );
        return;
      }
      final profileJson = await TigerPlatformBridge.loadProfile(activeId);
      if (profileJson != null) {
        final profileData = jsonDecode(profileJson) as Map<String, dynamic>;
        final webviewData = profileData['webview'] as Map<String, dynamic>?;
        if (webviewData != null) {
          state = state.copyWith(
            isLoading: false,
            config: WebViewShieldConfig.fromJson(webviewData),
          );
        } else {
          state = state.copyWith(isLoading: false);
        }
      } else {
        state = state.copyWith(isLoading: false);
      }
    } catch (e) {
      state = state.copyWith(
        isLoading: false,
        errorMessage: 'Failed to load config: $e',
      );
    }
  }

  /// Save WebView shield config to the active profile.
  Future<void> saveConfig() async {
    state = state.copyWith(isSaving: true, errorMessage: null);
    try {
      final activeId = await TigerPlatformBridge.getActiveProfileId();
      if (activeId == null) {
        state = state.copyWith(
          isSaving: false,
          errorMessage: 'No active profile.',
        );
        return;
      }
      final profileJson = await TigerPlatformBridge.loadProfile(activeId);
      final profileData = profileJson != null
          ? jsonDecode(profileJson) as Map<String, dynamic>
          : <String, dynamic>{};
      profileData['webview'] = state.config.toJson();
      final success = await TigerPlatformBridge.updateProfile(
        activeId,
        jsonEncode(profileData),
      );
      state = state.copyWith(
        isSaving: false,
        successMessage: success ? 'Configuration saved' : null,
        errorMessage: success ? null : 'Failed to save configuration',
      );
    } catch (e) {
      state = state.copyWith(
        isSaving: false,
        errorMessage: 'Save failed: $e',
      );
    }
  }

  /// Auto-fill GPU info from DeviceDB based on current profile's device model.
  Future<void> autoFillGpuFromDeviceDb() async {
    state = state.copyWith(isLoading: true, errorMessage: null);
    try {
      final activeId = await TigerPlatformBridge.getActiveProfileId();
      if (activeId == null) {
        state = state.copyWith(
          isLoading: false,
          errorMessage: 'No active profile.',
        );
        return;
      }
      final profileJson = await TigerPlatformBridge.loadProfile(activeId);
      if (profileJson == null) {
        state = state.copyWith(isLoading: false);
        return;
      }
      final profileData = jsonDecode(profileJson) as Map<String, dynamic>;
      final model = profileData['model'] as String? ?? '';
      if (model.isEmpty) {
        state = state.copyWith(
          isLoading: false,
          errorMessage: 'No device model set in profile. Set device model first.',
        );
        return;
      }
      final results = await TigerPlatformBridge.searchDeviceDb(model);
      if (results.isNotEmpty) {
        final device = results.first;
        final gpuData = device['gpu'] as Map<String, dynamic>?;
        if (gpuData != null) {
          final newGpu = GpuInfo(
            vendor: gpuData['vendor'] as String? ?? '',
            renderer: gpuData['renderer'] as String? ?? '',
          );
          state = state.copyWith(
            isLoading: false,
            config: state.config.copyWith(gpuInfo: newGpu),
            successMessage: 'GPU info filled from DeviceDB: ${device['model']}',
          );
          return;
        }
      }
      state = state.copyWith(
        isLoading: false,
        errorMessage: 'No GPU info found in DeviceDB for model: $model',
      );
    } catch (e) {
      state = state.copyWith(
        isLoading: false,
        errorMessage: 'Auto-fill failed: $e',
      );
    }
  }

  /// Update defense toggle.
  void updateDefense(WebViewDefenseConfig defense) {
    state = state.copyWith(config: state.config.copyWith(defense: defense));
  }

  /// Update noise seed config.
  void updateNoiseSeed(NoiseSeedConfig seed) {
    state = state.copyWith(config: state.config.copyWith(noiseSeed: seed));
  }

  /// Randomize noise seeds.
  void randomizeSeeds() {
    final rng = Random.secure();
    final newSeed = NoiseSeedConfig(
      canvasSeed: rng.nextInt(0x7FFFFFFF),
      audioSeed: rng.nextInt(0x7FFFFFFF),
    );
    state = state.copyWith(config: state.config.copyWith(noiseSeed: newSeed));
  }

  /// Update GPU info.
  void updateGpuInfo(GpuInfo gpu) {
    state = state.copyWith(config: state.config.copyWith(gpuInfo: gpu));
  }

  /// Update font list.
  void updateFontList(List<String> fonts) {
    state = state.copyWith(config: state.config.copyWith(fontList: fonts));
  }

  /// Update user agent template.
  void updateUserAgent(UserAgentTemplate ua) {
    state = state.copyWith(config: state.config.copyWith(userAgent: ua));
  }

  /// Update navigator properties.
  void updateNavigatorProps({
    int? hardwareConcurrency,
    int? deviceMemory,
    String? platform,
    List<String>? languages,
  }) {
    state = state.copyWith(
      config: state.config.copyWith(
        hardwareConcurrency: hardwareConcurrency,
        deviceMemory: deviceMemory,
        platform: platform,
        languages: languages,
      ),
    );
  }

  /// Clear messages.
  void clearMessages() {
    state = state.copyWith(errorMessage: null, successMessage: null);
  }
}

/// Provider for WebViewShield page state.
final webViewShieldProvider =
    StateNotifierProvider.autoDispose<WebViewShieldNotifier, WebViewShieldState>(
  (ref) => WebViewShieldNotifier(),
);


// ─────────────────────────────────────────────────────────────────────────────
// WebViewShieldPage Widget
// ─────────────────────────────────────────────────────────────────────────────

/// Page for configuring WebView fingerprint defense settings.
///
/// Provides toggle switches for each defense category (Screen, Canvas, WebGL,
/// Audio, Font, Navigator, Battery), per-Profile noise seed configuration,
/// GPU info fields, font list editor, and User-Agent template editor.
class WebViewShieldPage extends ConsumerStatefulWidget {
  const WebViewShieldPage({super.key, this.initialConfig});

  /// Optional initial configuration to populate fields.
  final Map<String, dynamic>? initialConfig;

  @override
  ConsumerState<WebViewShieldPage> createState() => _WebViewShieldPageState();
}

class _WebViewShieldPageState extends ConsumerState<WebViewShieldPage> {
  final _scrollController = ScrollController();

  // ── GPU info controllers ──
  late final TextEditingController _gpuVendorController;
  late final TextEditingController _gpuRendererController;

  // ── Noise seed controllers ──
  late final TextEditingController _canvasSeedController;
  late final TextEditingController _audioSeedController;

  // ── User-Agent controllers ──
  late final TextEditingController _uaTemplateController;

  // ── Navigator controllers ──
  late final TextEditingController _hardwareConcurrencyController;
  late final TextEditingController _deviceMemoryController;
  late final TextEditingController _platformController;
  late final TextEditingController _languagesController;

  // ── Font list state ──
  late final TextEditingController _newFontController;

  @override
  void initState() {
    super.initState();
    _initControllers();

    // Load config on init
    WidgetsBinding.instance.addPostFrameCallback((_) {
      if (widget.initialConfig != null) {
        final config = WebViewShieldConfig.fromJson(widget.initialConfig!);
        ref.read(webViewShieldProvider.notifier)
          ..updateDefense(config.defense)
          ..updateNoiseSeed(config.noiseSeed)
          ..updateGpuInfo(config.gpuInfo)
          ..updateFontList(config.fontList)
          ..updateUserAgent(config.userAgent)
          ..updateNavigatorProps(
            hardwareConcurrency: config.hardwareConcurrency,
            deviceMemory: config.deviceMemory,
            platform: config.platform,
            languages: config.languages,
          );
        _syncControllersFromConfig(config);
      } else {
        ref.read(webViewShieldProvider.notifier).loadConfig().then((_) {
          final config = ref.read(webViewShieldProvider).config;
          _syncControllersFromConfig(config);
        });
      }
    });
  }

  void _initControllers() {
    _gpuVendorController = TextEditingController();
    _gpuRendererController = TextEditingController();
    _canvasSeedController = TextEditingController();
    _audioSeedController = TextEditingController();
    _uaTemplateController = TextEditingController();
    _hardwareConcurrencyController = TextEditingController(text: '8');
    _deviceMemoryController = TextEditingController(text: '8');
    _platformController = TextEditingController(text: 'Linux armv8l');
    _languagesController = TextEditingController(text: 'zh-CN, zh, en-US, en');
    _newFontController = TextEditingController();
  }

  void _syncControllersFromConfig(WebViewShieldConfig config) {
    _gpuVendorController.text = config.gpuInfo.vendor;
    _gpuRendererController.text = config.gpuInfo.renderer;
    _canvasSeedController.text =
        config.noiseSeed.canvasSeed == 0 ? '' : config.noiseSeed.canvasSeed.toString();
    _audioSeedController.text =
        config.noiseSeed.audioSeed == 0 ? '' : config.noiseSeed.audioSeed.toString();
    _uaTemplateController.text = config.userAgent.template;
    _hardwareConcurrencyController.text = config.hardwareConcurrency.toString();
    _deviceMemoryController.text = config.deviceMemory.toString();
    _platformController.text = config.platform;
    _languagesController.text = config.languages.join(', ');
  }

  @override
  void dispose() {
    _scrollController.dispose();
    _gpuVendorController.dispose();
    _gpuRendererController.dispose();
    _canvasSeedController.dispose();
    _audioSeedController.dispose();
    _uaTemplateController.dispose();
    _hardwareConcurrencyController.dispose();
    _deviceMemoryController.dispose();
    _platformController.dispose();
    _languagesController.dispose();
    _newFontController.dispose();
    super.dispose();
  }

  /// Generate a UA preview by substituting template variables.
  String _generateUaPreview(String template) {
    if (template.isEmpty) return '(empty template)';
    return template
        .replaceAll('{VERSION}', '14')
        .replaceAll('{MODEL}', 'SM-S918B')
        .replaceAll('{BUILD_ID}', 'UP1A.231005.007')
        .replaceAll('{CHROME_VER}', '120.0.6099.230');
  }

  /// Save current form state to the notifier.
  void _syncFormToState() {
    final notifier = ref.read(webViewShieldProvider.notifier);

    // GPU
    notifier.updateGpuInfo(GpuInfo(
      vendor: _gpuVendorController.text,
      renderer: _gpuRendererController.text,
    ));

    // Noise seeds
    notifier.updateNoiseSeed(NoiseSeedConfig(
      canvasSeed: int.tryParse(_canvasSeedController.text) ?? 0,
      audioSeed: int.tryParse(_audioSeedController.text) ?? 0,
    ));

    // User-Agent
    notifier.updateUserAgent(UserAgentTemplate(
      template: _uaTemplateController.text,
      preview: _generateUaPreview(_uaTemplateController.text),
    ));

    // Navigator
    notifier.updateNavigatorProps(
      hardwareConcurrency: int.tryParse(_hardwareConcurrencyController.text) ?? 8,
      deviceMemory: int.tryParse(_deviceMemoryController.text) ?? 8,
      platform: _platformController.text,
      languages: _languagesController.text
          .split(',')
          .map((s) => s.trim())
          .where((s) => s.isNotEmpty)
          .toList(),
    );
  }

  /// Handle save action.
  Future<void> _onSave() async {
    _syncFormToState();
    await ref.read(webViewShieldProvider.notifier).saveConfig();
    final state = ref.read(webViewShieldProvider);
    if (mounted) {
      if (state.successMessage != null) {
        ScaffoldMessenger.of(context).showSnackBar(
          SnackBar(content: Text(state.successMessage!)),
        );
      } else if (state.errorMessage != null) {
        ScaffoldMessenger.of(context).showSnackBar(
          SnackBar(
            content: Text(state.errorMessage!),
            backgroundColor: Theme.of(context).colorScheme.error,
          ),
        );
      }
    }
  }

  /// Return config data to caller (for embedding in profile editor).
  void _onDone() {
    _syncFormToState();
    final config = ref.read(webViewShieldProvider).config;
    Navigator.of(context).pop(config.toJson());
  }

  @override
  Widget build(BuildContext context) {
    final state = ref.watch(webViewShieldProvider);
    final theme = Theme.of(context);

    return Scaffold(
      appBar: AppBar(
        title: const Text('WebView Shield'),
        actions: [
          if (state.isLoading || state.isSaving)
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
            tooltip: 'Save',
            onPressed: state.isSaving ? null : _onSave,
          ),
          IconButton(
            icon: const Icon(Icons.check),
            tooltip: 'Done',
            onPressed: _onDone,
          ),
        ],
      ),
      body: state.isLoading
          ? const Center(child: CircularProgressIndicator())
          : ListView(
              controller: _scrollController,
              padding: const EdgeInsets.all(16),
              children: [
                // ── Error/Success Messages ──
                if (state.errorMessage != null) ...[
                  _buildErrorBanner(context, state.errorMessage!),
                  const SizedBox(height: 12),
                ],

                // ── Defense Category Toggles ──
                _buildSectionHeader(context, 'Defense Categories', Icons.shield_outlined),
                const SizedBox(height: 8),
                _buildDefenseToggles(context, state),
                const SizedBox(height: 24),

                // ── Noise Seed Configuration ──
                _buildSectionHeader(context, 'Noise Seeds (Per-Profile)', Icons.grain_outlined),
                const SizedBox(height: 8),
                _buildNoiseSeedSection(context, state),
                const SizedBox(height: 24),

                // ── GPU Info ──
                _buildSectionHeader(context, 'GPU Information (WebGL)', Icons.memory_outlined),
                const SizedBox(height: 8),
                _buildGpuSection(context, state),
                const SizedBox(height: 24),

                // ── Font List Editor ──
                _buildSectionHeader(context, 'Font List', Icons.font_download_outlined),
                const SizedBox(height: 8),
                _buildFontListSection(context, state),
                const SizedBox(height: 24),

                // ── User-Agent Template Editor ──
                _buildSectionHeader(context, 'User-Agent Template', Icons.web_outlined),
                const SizedBox(height: 8),
                _buildUserAgentSection(context, state),
                const SizedBox(height: 24),

                // ── Navigator Properties ──
                _buildSectionHeader(context, 'Navigator Properties', Icons.explore_outlined),
                const SizedBox(height: 8),
                _buildNavigatorSection(context, state),
                const SizedBox(height: 32),
              ],
            ),
    );
  }


  // ─────────────────────────────────────────────────────────────────────────
  // Section Builders
  // ─────────────────────────────────────────────────────────────────────────

  Widget _buildSectionHeader(BuildContext context, String title, IconData icon) {
    final theme = Theme.of(context);
    return Row(
      children: [
        Icon(icon, size: 20, color: theme.colorScheme.primary),
        const SizedBox(width: 8),
        Text(
          title,
          style: theme.textTheme.titleMedium?.copyWith(
            fontWeight: FontWeight.w600,
            color: theme.colorScheme.primary,
          ),
        ),
      ],
    );
  }

  Widget _buildErrorBanner(BuildContext context, String message) {
    final theme = Theme.of(context);
    return Container(
      padding: const EdgeInsets.all(12),
      decoration: BoxDecoration(
        color: theme.colorScheme.errorContainer,
        borderRadius: BorderRadius.circular(8),
      ),
      child: Row(
        children: [
          Icon(Icons.error_outline, color: theme.colorScheme.error, size: 20),
          const SizedBox(width: 8),
          Expanded(
            child: Text(
              message,
              style: TextStyle(color: theme.colorScheme.onErrorContainer),
            ),
          ),
          IconButton(
            icon: const Icon(Icons.close, size: 18),
            onPressed: () =>
                ref.read(webViewShieldProvider.notifier).clearMessages(),
          ),
        ],
      ),
    );
  }

  // ─────────────────────────────────────────────────────────────────────────
  // Defense Category Toggles
  // ─────────────────────────────────────────────────────────────────────────

  Widget _buildDefenseToggles(BuildContext context, WebViewShieldState state) {
    final defense = state.config.defense;
    final notifier = ref.read(webViewShieldProvider.notifier);

    return TigerCard(
      child: Column(
        children: [
          _buildDefenseToggle(
            context,
            icon: Icons.screenshot_monitor_outlined,
            title: 'Screen',
            subtitle: 'screen.width/height, innerWidth/outerWidth, devicePixelRatio',
            value: defense.screenEnabled,
            onChanged: (v) => notifier.updateDefense(defense.copyWith(screenEnabled: v)),
          ),
          const Divider(height: 1),
          _buildDefenseToggle(
            context,
            icon: Icons.brush_outlined,
            title: 'Canvas',
            subtitle: 'toDataURL(), getImageData() noise injection',
            value: defense.canvasEnabled,
            onChanged: (v) => notifier.updateDefense(defense.copyWith(canvasEnabled: v)),
          ),
          const Divider(height: 1),
          _buildDefenseToggle(
            context,
            icon: Icons.threed_rotation_outlined,
            title: 'WebGL',
            subtitle: 'UNMASKED_VENDOR/RENDERER, extensions, parameters',
            value: defense.webglEnabled,
            onChanged: (v) => notifier.updateDefense(defense.copyWith(webglEnabled: v)),
          ),
          const Divider(height: 1),
          _buildDefenseToggle(
            context,
            icon: Icons.audiotrack_outlined,
            title: 'Audio',
            subtitle: 'AudioContext getChannelData/getFloatFrequencyData noise',
            value: defense.audioEnabled,
            onChanged: (v) => notifier.updateDefense(defense.copyWith(audioEnabled: v)),
          ),
          const Divider(height: 1),
          _buildDefenseToggle(
            context,
            icon: Icons.font_download_outlined,
            title: 'Font',
            subtitle: 'Font enumeration defense (DOM offsetWidth, document.fonts)',
            value: defense.fontEnabled,
            onChanged: (v) => notifier.updateDefense(defense.copyWith(fontEnabled: v)),
          ),
          const Divider(height: 1),
          _buildDefenseToggle(
            context,
            icon: Icons.explore_outlined,
            title: 'Navigator',
            subtitle: 'hardwareConcurrency, deviceMemory, platform, userAgentData',
            value: defense.navigatorEnabled,
            onChanged: (v) => notifier.updateDefense(defense.copyWith(navigatorEnabled: v)),
          ),
          const Divider(height: 1),
          _buildDefenseToggle(
            context,
            icon: Icons.battery_full_outlined,
            title: 'Battery',
            subtitle: 'navigator.getBattery() spoofing',
            value: defense.batteryEnabled,
            onChanged: (v) => notifier.updateDefense(defense.copyWith(batteryEnabled: v)),
          ),
        ],
      ),
    );
  }

  Widget _buildDefenseToggle(
    BuildContext context, {
    required IconData icon,
    required String title,
    required String subtitle,
    required bool value,
    required ValueChanged<bool> onChanged,
  }) {
    return Padding(
      padding: const EdgeInsets.symmetric(vertical: 4),
      child: SwitchListTile(
        secondary: Icon(icon, size: 22),
        title: Text(title, style: const TextStyle(fontWeight: FontWeight.w500)),
        subtitle: Text(subtitle, style: Theme.of(context).textTheme.bodySmall),
        value: value,
        onChanged: onChanged,
        contentPadding: EdgeInsets.zero,
      ),
    );
  }

  // ─────────────────────────────────────────────────────────────────────────
  // Noise Seed Configuration
  // ─────────────────────────────────────────────────────────────────────────

  Widget _buildNoiseSeedSection(BuildContext context, WebViewShieldState state) {
    return TigerCard(
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          Text(
            'Deterministic noise seeds ensure the same Profile always produces '
            'identical fingerprint noise. Different Profiles produce different noise.',
            style: Theme.of(context).textTheme.bodySmall?.copyWith(
                  color: Theme.of(context).colorScheme.onSurfaceVariant,
                ),
          ),
          const SizedBox(height: 16),
          Row(
            children: [
              Expanded(
                child: TextFormField(
                  controller: _canvasSeedController,
                  decoration: const InputDecoration(
                    labelText: 'Canvas Seed',
                    hintText: '0 = random each session',
                    border: OutlineInputBorder(),
                    prefixIcon: Icon(Icons.brush_outlined, size: 20),
                  ),
                  keyboardType: TextInputType.number,
                  inputFormatters: [FilteringTextInputFormatter.digitsOnly],
                ),
              ),
              const SizedBox(width: 12),
              Expanded(
                child: TextFormField(
                  controller: _audioSeedController,
                  decoration: const InputDecoration(
                    labelText: 'Audio Seed',
                    hintText: '0 = random each session',
                    border: OutlineInputBorder(),
                    prefixIcon: Icon(Icons.audiotrack_outlined, size: 20),
                  ),
                  keyboardType: TextInputType.number,
                  inputFormatters: [FilteringTextInputFormatter.digitsOnly],
                ),
              ),
            ],
          ),
          const SizedBox(height: 12),
          Align(
            alignment: Alignment.centerRight,
            child: FilledButton.tonalIcon(
              onPressed: () {
                ref.read(webViewShieldProvider.notifier).randomizeSeeds();
                final config = ref.read(webViewShieldProvider).config;
                _canvasSeedController.text = config.noiseSeed.canvasSeed.toString();
                _audioSeedController.text = config.noiseSeed.audioSeed.toString();
              },
              icon: const Icon(Icons.shuffle, size: 18),
              label: const Text('Randomize Seeds'),
            ),
          ),
        ],
      ),
    );
  }

  // ─────────────────────────────────────────────────────────────────────────
  // GPU Information Section
  // ─────────────────────────────────────────────────────────────────────────

  Widget _buildGpuSection(BuildContext context, WebViewShieldState state) {
    return TigerCard(
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          Text(
            'WebGL UNMASKED_VENDOR and UNMASKED_RENDERER values. '
            'Use "Auto-fill from DeviceDB" to match your profile\'s device model.',
            style: Theme.of(context).textTheme.bodySmall?.copyWith(
                  color: Theme.of(context).colorScheme.onSurfaceVariant,
                ),
          ),
          const SizedBox(height: 16),
          TextFormField(
            controller: _gpuVendorController,
            decoration: const InputDecoration(
              labelText: 'GPU Vendor',
              hintText: 'e.g. Qualcomm, ARM',
              border: OutlineInputBorder(),
              prefixIcon: Icon(Icons.memory_outlined, size: 20),
            ),
          ),
          const SizedBox(height: 12),
          TextFormField(
            controller: _gpuRendererController,
            decoration: const InputDecoration(
              labelText: 'GPU Renderer',
              hintText: 'e.g. Adreno (TM) 740',
              border: OutlineInputBorder(),
              prefixIcon: Icon(Icons.graphic_eq_outlined, size: 20),
            ),
          ),
          const SizedBox(height: 12),
          Wrap(
            spacing: 8,
            runSpacing: 8,
            children: [
              FilledButton.tonalIcon(
                onPressed: () async {
                  await ref
                      .read(webViewShieldProvider.notifier)
                      .autoFillGpuFromDeviceDb();
                  final config = ref.read(webViewShieldProvider).config;
                  _gpuVendorController.text = config.gpuInfo.vendor;
                  _gpuRendererController.text = config.gpuInfo.renderer;
                },
                icon: const Icon(Icons.auto_fix_high, size: 18),
                label: const Text('Auto-fill from DeviceDB'),
              ),
              OutlinedButton.icon(
                onPressed: () => _showGpuPresetPicker(context),
                icon: const Icon(Icons.list_alt, size: 18),
                label: const Text('GPU Presets'),
              ),
            ],
          ),
        ],
      ),
    );
  }

  void _showGpuPresetPicker(BuildContext context) {
    showModalBottomSheet(
      context: context,
      isScrollControlled: true,
      builder: (ctx) => DraggableScrollableSheet(
        initialChildSize: 0.6,
        minChildSize: 0.3,
        maxChildSize: 0.9,
        expand: false,
        builder: (_, scrollController) => Column(
          children: [
            Padding(
              padding: const EdgeInsets.all(16),
              child: Text(
                'Select GPU Preset',
                style: Theme.of(context).textTheme.titleMedium,
              ),
            ),
            const Divider(height: 1),
            Expanded(
              child: ListView.builder(
                controller: scrollController,
                itemCount: _gpuPresets.length,
                itemBuilder: (_, index) {
                  final preset = _gpuPresets[index];
                  return ListTile(
                    title: Text(preset.label),
                    subtitle: Text('${preset.vendor} — ${preset.renderer}'),
                    onTap: () {
                      _gpuVendorController.text = preset.vendor;
                      _gpuRendererController.text = preset.renderer;
                      ref.read(webViewShieldProvider.notifier).updateGpuInfo(
                            GpuInfo(vendor: preset.vendor, renderer: preset.renderer),
                          );
                      Navigator.of(ctx).pop();
                    },
                  );
                },
              ),
            ),
          ],
        ),
      ),
    );
  }


  // ─────────────────────────────────────────────────────────────────────────
  // Font List Editor
  // ─────────────────────────────────────────────────────────────────────────

  Widget _buildFontListSection(BuildContext context, WebViewShieldState state) {
    final fonts = state.config.fontList;
    final theme = Theme.of(context);

    return TigerCard(
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          Text(
            'Fonts reported by the browser for fingerprint enumeration. '
            'Use a preset or manually add/remove fonts.',
            style: theme.textTheme.bodySmall?.copyWith(
                  color: theme.colorScheme.onSurfaceVariant,
                ),
          ),
          const SizedBox(height: 12),

          // Preset buttons
          Wrap(
            spacing: 8,
            runSpacing: 8,
            children: _defaultFontLists.entries.map((entry) {
              return OutlinedButton(
                onPressed: () {
                  ref
                      .read(webViewShieldProvider.notifier)
                      .updateFontList(List<String>.from(entry.value));
                },
                child: Text(entry.key, style: const TextStyle(fontSize: 12)),
              );
            }).toList(),
          ),
          const SizedBox(height: 16),

          // Add font input
          Row(
            children: [
              Expanded(
                child: TextFormField(
                  controller: _newFontController,
                  decoration: const InputDecoration(
                    labelText: 'Add Font',
                    hintText: 'Font family name',
                    border: OutlineInputBorder(),
                    isDense: true,
                  ),
                  onFieldSubmitted: (_) => _addFont(),
                ),
              ),
              const SizedBox(width: 8),
              IconButton.filled(
                onPressed: _addFont,
                icon: const Icon(Icons.add, size: 20),
                tooltip: 'Add font',
              ),
            ],
          ),
          const SizedBox(height: 12),

          // Font list display
          if (fonts.isEmpty)
            Padding(
              padding: const EdgeInsets.symmetric(vertical: 16),
              child: Center(
                child: Text(
                  'No fonts configured. Select a preset or add manually.',
                  style: theme.textTheme.bodySmall?.copyWith(
                    color: theme.colorScheme.onSurfaceVariant,
                  ),
                ),
              ),
            )
          else
            Container(
              constraints: const BoxConstraints(maxHeight: 200),
              child: SingleChildScrollView(
                child: Wrap(
                  spacing: 6,
                  runSpacing: 6,
                  children: fonts.asMap().entries.map((entry) {
                    return Chip(
                      label: Text(entry.value, style: const TextStyle(fontSize: 12)),
                      deleteIcon: const Icon(Icons.close, size: 16),
                      onDeleted: () => _removeFont(entry.key),
                      materialTapTargetSize: MaterialTapTargetSize.shrinkWrap,
                      visualDensity: VisualDensity.compact,
                    );
                  }).toList(),
                ),
              ),
            ),

          if (fonts.isNotEmpty) ...[
            const SizedBox(height: 8),
            Row(
              mainAxisAlignment: MainAxisAlignment.spaceBetween,
              children: [
                Text(
                  '${fonts.length} font(s)',
                  style: theme.textTheme.bodySmall,
                ),
                TextButton.icon(
                  onPressed: () {
                    ref.read(webViewShieldProvider.notifier).updateFontList([]);
                  },
                  icon: const Icon(Icons.clear_all, size: 18),
                  label: const Text('Clear All'),
                ),
              ],
            ),
          ],
        ],
      ),
    );
  }

  void _addFont() {
    final fontName = _newFontController.text.trim();
    if (fontName.isEmpty) return;

    final currentFonts = ref.read(webViewShieldProvider).config.fontList;
    if (currentFonts.contains(fontName)) {
      ScaffoldMessenger.of(context).showSnackBar(
        SnackBar(content: Text('Font "$fontName" already in list')),
      );
      return;
    }

    ref
        .read(webViewShieldProvider.notifier)
        .updateFontList([...currentFonts, fontName]);
    _newFontController.clear();
  }

  void _removeFont(int index) {
    final currentFonts =
        List<String>.from(ref.read(webViewShieldProvider).config.fontList);
    currentFonts.removeAt(index);
    ref.read(webViewShieldProvider.notifier).updateFontList(currentFonts);
  }

  // ─────────────────────────────────────────────────────────────────────────
  // User-Agent Template Editor
  // ─────────────────────────────────────────────────────────────────────────

  Widget _buildUserAgentSection(BuildContext context, WebViewShieldState state) {
    final theme = Theme.of(context);
    final preview = _generateUaPreview(_uaTemplateController.text);

    return TigerCard(
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          Text(
            'Template variables: {VERSION}, {MODEL}, {BUILD_ID}, {CHROME_VER}. '
            'These are substituted from the active Profile at runtime.',
            style: theme.textTheme.bodySmall?.copyWith(
                  color: theme.colorScheme.onSurfaceVariant,
                ),
          ),
          const SizedBox(height: 12),

          // Preset selector
          Wrap(
            spacing: 8,
            runSpacing: 8,
            children: _uaTemplatePresets.map((preset) {
              return OutlinedButton(
                onPressed: () {
                  _uaTemplateController.text = preset.template;
                  setState(() {}); // Refresh preview
                },
                child: Text(preset.label, style: const TextStyle(fontSize: 12)),
              );
            }).toList(),
          ),
          const SizedBox(height: 16),

          // Template input
          TextFormField(
            controller: _uaTemplateController,
            decoration: const InputDecoration(
              labelText: 'User-Agent Template',
              border: OutlineInputBorder(),
              prefixIcon: Icon(Icons.web_outlined, size: 20),
            ),
            maxLines: 3,
            onChanged: (_) => setState(() {}), // Refresh preview
          ),
          const SizedBox(height: 12),

          // Preview
          Container(
            width: double.infinity,
            padding: const EdgeInsets.all(12),
            decoration: BoxDecoration(
              color: theme.colorScheme.surfaceContainerHighest,
              borderRadius: BorderRadius.circular(8),
              border: Border.all(color: theme.colorScheme.outlineVariant),
            ),
            child: Column(
              crossAxisAlignment: CrossAxisAlignment.start,
              children: [
                Row(
                  children: [
                    Icon(Icons.preview_outlined,
                        size: 16, color: theme.colorScheme.primary),
                    const SizedBox(width: 4),
                    Text(
                      'Preview',
                      style: theme.textTheme.labelSmall?.copyWith(
                        color: theme.colorScheme.primary,
                        fontWeight: FontWeight.w600,
                      ),
                    ),
                  ],
                ),
                const SizedBox(height: 4),
                SelectableText(
                  preview,
                  style: theme.textTheme.bodySmall?.copyWith(
                    fontFamily: 'monospace',
                    fontSize: 11,
                  ),
                ),
              ],
            ),
          ),
        ],
      ),
    );
  }

  // ─────────────────────────────────────────────────────────────────────────
  // Navigator Properties Section
  // ─────────────────────────────────────────────────────────────────────────

  Widget _buildNavigatorSection(BuildContext context, WebViewShieldState state) {
    return TigerCard(
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          Text(
            'Properties exposed via navigator object in WebView JavaScript context.',
            style: Theme.of(context).textTheme.bodySmall?.copyWith(
                  color: Theme.of(context).colorScheme.onSurfaceVariant,
                ),
          ),
          const SizedBox(height: 16),
          Row(
            children: [
              Expanded(
                child: TextFormField(
                  controller: _hardwareConcurrencyController,
                  decoration: const InputDecoration(
                    labelText: 'hardwareConcurrency',
                    hintText: 'CPU cores (e.g. 8)',
                    border: OutlineInputBorder(),
                    isDense: true,
                  ),
                  keyboardType: TextInputType.number,
                  inputFormatters: [FilteringTextInputFormatter.digitsOnly],
                ),
              ),
              const SizedBox(width: 12),
              Expanded(
                child: TextFormField(
                  controller: _deviceMemoryController,
                  decoration: const InputDecoration(
                    labelText: 'deviceMemory (GB)',
                    hintText: 'RAM in GB (e.g. 8)',
                    border: OutlineInputBorder(),
                    isDense: true,
                  ),
                  keyboardType: TextInputType.number,
                  inputFormatters: [FilteringTextInputFormatter.digitsOnly],
                ),
              ),
            ],
          ),
          const SizedBox(height: 12),
          TextFormField(
            controller: _platformController,
            decoration: const InputDecoration(
              labelText: 'navigator.platform',
              hintText: 'e.g. Linux armv8l',
              border: OutlineInputBorder(),
              isDense: true,
            ),
          ),
          const SizedBox(height: 12),
          TextFormField(
            controller: _languagesController,
            decoration: const InputDecoration(
              labelText: 'navigator.languages',
              hintText: 'Comma-separated: zh-CN, zh, en-US, en',
              border: OutlineInputBorder(),
              isDense: true,
            ),
          ),
        ],
      ),
    );
  }
}
