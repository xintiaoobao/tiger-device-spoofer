import 'dart:async';

import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';

import '../../../core/platform/method_channel.dart';
import '../../../shared/widgets/tiger_card.dart';

// ─────────────────────────────────────────────────────────────────────────────
// Data Models
// ─────────────────────────────────────────────────────────────────────────────

/// Proxy type enumeration matching ProxyEngine backend types.
enum ProxyType {
  socks5('SOCKS5', Icons.security_outlined),
  http('HTTP', Icons.http_outlined),
  direct('直连 (Direct)', Icons.public_outlined);

  const ProxyType(this.label, this.icon);
  final String label;
  final IconData icon;
}

/// Connection status for the proxy engine.
enum ProxyConnectionStatus {
  disconnected('未连接', Colors.grey),
  connecting('连接中...', Colors.orange),
  connected('已连接', Colors.green),
  error('连接错误', Colors.red);

  const ProxyConnectionStatus(this.label, this.color);
  final String label;
  final Color color;
}

/// Server configuration for a proxy.
class ProxyServerConfig {
  const ProxyServerConfig({
    this.host = '',
    this.port = 1080,
    this.username = '',
    this.password = '',
  });

  final String host;
  final int port;
  final String username;
  final String password;

  bool get hasAuth => username.isNotEmpty && password.isNotEmpty;

  ProxyServerConfig copyWith({
    String? host,
    int? port,
    String? username,
    String? password,
  }) {
    return ProxyServerConfig(
      host: host ?? this.host,
      port: port ?? this.port,
      username: username ?? this.username,
      password: password ?? this.password,
    );
  }

  Map<String, dynamic> toJson() => {
        'host': host,
        'port': port,
        if (username.isNotEmpty) 'username': username,
        if (password.isNotEmpty) 'password': password,
      };
}

/// Per-app proxy routing rule.
class AppRoutingRule {
  const AppRoutingRule({
    required this.packageName,
    required this.appName,
    required this.uid,
    this.proxyType = ProxyType.socks5,
    this.enabled = true,
    this.iconBytes,
  });

  final String packageName;
  final String appName;
  final int uid;
  final ProxyType proxyType;
  final bool enabled;
  final Uint8List? iconBytes;

  AppRoutingRule copyWith({
    ProxyType? proxyType,
    bool? enabled,
  }) {
    return AppRoutingRule(
      packageName: packageName,
      appName: appName,
      uid: uid,
      proxyType: proxyType ?? this.proxyType,
      enabled: enabled ?? this.enabled,
      iconBytes: iconBytes,
    );
  }
}

// ─────────────────────────────────────────────────────────────────────────────
// State Management (Riverpod)
// ─────────────────────────────────────────────────────────────────────────────

/// Complete state for the Network Proxy page.
class NetworkProxyState {
  const NetworkProxyState({
    this.isLoading = false,
    this.proxyType = ProxyType.socks5,
    this.serverConfig = const ProxyServerConfig(),
    this.connectionStatus = ProxyConnectionStatus.disconnected,
    this.latencyMs = -1,
    this.routingRules = const [],
    this.availableApps = const [],
    this.errorMessage,
    this.searchQuery = '',
  });

  final bool isLoading;
  final ProxyType proxyType;
  final ProxyServerConfig serverConfig;
  final ProxyConnectionStatus connectionStatus;

  /// Latency in milliseconds. -1 means not measured.
  final int latencyMs;
  final List<AppRoutingRule> routingRules;
  final List<AppRoutingRule> availableApps;
  final String? errorMessage;
  final String searchQuery;

  /// Filtered available apps based on search query.
  List<AppRoutingRule> get filteredAvailableApps {
    if (searchQuery.isEmpty) return availableApps;
    final query = searchQuery.toLowerCase();
    return availableApps
        .where((app) =>
            app.appName.toLowerCase().contains(query) ||
            app.packageName.toLowerCase().contains(query))
        .toList();
  }

  NetworkProxyState copyWith({
    bool? isLoading,
    ProxyType? proxyType,
    ProxyServerConfig? serverConfig,
    ProxyConnectionStatus? connectionStatus,
    int? latencyMs,
    List<AppRoutingRule>? routingRules,
    List<AppRoutingRule>? availableApps,
    String? errorMessage,
    String? searchQuery,
  }) {
    return NetworkProxyState(
      isLoading: isLoading ?? this.isLoading,
      proxyType: proxyType ?? this.proxyType,
      serverConfig: serverConfig ?? this.serverConfig,
      connectionStatus: connectionStatus ?? this.connectionStatus,
      latencyMs: latencyMs ?? this.latencyMs,
      routingRules: routingRules ?? this.routingRules,
      availableApps: availableApps ?? this.availableApps,
      errorMessage: errorMessage,
      searchQuery: searchQuery ?? this.searchQuery,
    );
  }
}

/// Notifier for Network Proxy page state.
class NetworkProxyNotifier extends StateNotifier<NetworkProxyState> {
  NetworkProxyNotifier() : super(const NetworkProxyState());

  Timer? _latencyTimer;

  static const _proxyChannel = MethodChannel('com.tiger.mask/proxy');

  /// Initialize: load saved config and installed apps.
  Future<void> initialize() async {
    state = state.copyWith(isLoading: true, errorMessage: null);
    try {
      // Load installed apps from platform
      final appsResult = await _proxyChannel.invokeMethod<List>('getInstalledApps');
      final apps = (appsResult ?? []).map((app) {
        final map = Map<String, dynamic>.from(app as Map);
        return AppRoutingRule(
          packageName: map['packageName'] as String? ?? '',
          appName: map['appName'] as String? ?? '',
          uid: (map['uid'] as num?)?.toInt() ?? 0,
          iconBytes: map['icon'] as Uint8List?,
        );
      }).toList();

      // Load saved routing rules
      final rulesResult =
          await _proxyChannel.invokeMethod<List>('getRoutingRules');
      final rules = (rulesResult ?? []).map((rule) {
        final map = Map<String, dynamic>.from(rule as Map);
        return AppRoutingRule(
          packageName: map['packageName'] as String? ?? '',
          appName: map['appName'] as String? ?? '',
          uid: (map['uid'] as num?)?.toInt() ?? 0,
          proxyType: ProxyType.values.firstWhere(
            (t) => t.name == (map['proxyType'] as String? ?? 'socks5'),
            orElse: () => ProxyType.socks5,
          ),
          enabled: map['enabled'] as bool? ?? true,
        );
      }).toList();

      // Load saved server config
      final configResult =
          await _proxyChannel.invokeMethod<Map>('getProxyConfig');
      ProxyServerConfig savedConfig = const ProxyServerConfig();
      ProxyType savedType = ProxyType.socks5;
      if (configResult != null) {
        final configMap = Map<String, dynamic>.from(configResult);
        savedConfig = ProxyServerConfig(
          host: configMap['host'] as String? ?? '',
          port: (configMap['port'] as num?)?.toInt() ?? 1080,
          username: configMap['username'] as String? ?? '',
          password: configMap['password'] as String? ?? '',
        );
        savedType = ProxyType.values.firstWhere(
          (t) => t.name == (configMap['type'] as String? ?? 'socks5'),
          orElse: () => ProxyType.socks5,
        );
      }

      state = state.copyWith(
        isLoading: false,
        availableApps: apps,
        routingRules: rules,
        serverConfig: savedConfig,
        proxyType: savedType,
      );

      // Check current connection status
      await _checkConnectionStatus();
    } catch (e) {
      state = state.copyWith(
        isLoading: false,
        errorMessage: '加载失败: $e',
      );
    }
  }

  /// Set proxy type.
  void setProxyType(ProxyType type) {
    state = state.copyWith(proxyType: type);
    // If Direct, clear server config requirement
    if (type == ProxyType.direct) {
      state = state.copyWith(
        serverConfig: const ProxyServerConfig(),
      );
    }
  }

  /// Update server configuration.
  void updateServerConfig(ProxyServerConfig config) {
    state = state.copyWith(serverConfig: config);
  }

  /// Update search query for app filtering.
  void setSearchQuery(String query) {
    state = state.copyWith(searchQuery: query);
  }

  /// Add an app to routing rules.
  void addRoutingRule(AppRoutingRule app) {
    final existing = state.routingRules
        .any((r) => r.packageName == app.packageName);
    if (existing) return;

    final rule = AppRoutingRule(
      packageName: app.packageName,
      appName: app.appName,
      uid: app.uid,
      proxyType: state.proxyType,
      enabled: true,
      iconBytes: app.iconBytes,
    );
    state = state.copyWith(
      routingRules: [...state.routingRules, rule],
    );
  }

  /// Remove an app from routing rules.
  void removeRoutingRule(String packageName) {
    state = state.copyWith(
      routingRules: state.routingRules
          .where((r) => r.packageName != packageName)
          .toList(),
    );
  }

  /// Toggle a routing rule enabled/disabled.
  void toggleRoutingRule(String packageName, bool enabled) {
    state = state.copyWith(
      routingRules: state.routingRules.map((r) {
        if (r.packageName == packageName) {
          return r.copyWith(enabled: enabled);
        }
        return r;
      }).toList(),
    );
  }

  /// Change proxy type for a specific app routing rule.
  void setRuleProxyType(String packageName, ProxyType type) {
    state = state.copyWith(
      routingRules: state.routingRules.map((r) {
        if (r.packageName == packageName) {
          return r.copyWith(proxyType: type);
        }
        return r;
      }).toList(),
    );
  }

  /// Connect to proxy — apply all routing rules via ProxyEngine.
  Future<void> connect() async {
    if (state.proxyType != ProxyType.direct &&
        state.serverConfig.host.isEmpty) {
      state = state.copyWith(errorMessage: '请填写代理服务器地址');
      return;
    }
    if (state.routingRules.isEmpty) {
      state = state.copyWith(errorMessage: '请至少添加一个应用路由规则');
      return;
    }

    state = state.copyWith(
      connectionStatus: ProxyConnectionStatus.connecting,
      errorMessage: null,
    );

    try {
      // Apply proxy config for each enabled routing rule
      for (final rule in state.routingRules.where((r) => r.enabled)) {
        final effectiveType =
            rule.proxyType == ProxyType.direct ? 'direct' : state.proxyType.name;
        await TigerPlatformBridge.setProxy(
          uid: rule.uid,
          proxyType: effectiveType,
          host: state.serverConfig.host,
          port: state.serverConfig.port,
        );
      }

      // Save config to platform
      await _proxyChannel.invokeMethod('saveProxyConfig', {
        'type': state.proxyType.name,
        'host': state.serverConfig.host,
        'port': state.serverConfig.port,
        'username': state.serverConfig.username,
        'password': state.serverConfig.password,
        'rules': state.routingRules
            .map((r) => {
                  'packageName': r.packageName,
                  'appName': r.appName,
                  'uid': r.uid,
                  'proxyType': r.proxyType.name,
                  'enabled': r.enabled,
                })
            .toList(),
      });

      state = state.copyWith(
        connectionStatus: ProxyConnectionStatus.connected,
      );

      // Start latency monitoring
      _startLatencyMonitoring();
    } catch (e) {
      state = state.copyWith(
        connectionStatus: ProxyConnectionStatus.error,
        errorMessage: '连接失败: $e',
      );
    }
  }

  /// Disconnect proxy — remove all iptables rules.
  Future<void> disconnect() async {
    state = state.copyWith(
      connectionStatus: ProxyConnectionStatus.connecting,
      errorMessage: null,
    );

    try {
      for (final rule in state.routingRules) {
        await TigerPlatformBridge.removeProxy(rule.uid);
      }

      _stopLatencyMonitoring();
      state = state.copyWith(
        connectionStatus: ProxyConnectionStatus.disconnected,
        latencyMs: -1,
      );
    } catch (e) {
      state = state.copyWith(
        connectionStatus: ProxyConnectionStatus.error,
        errorMessage: '断开失败: $e',
      );
    }
  }

  /// Measure latency to proxy server.
  Future<void> measureLatency() async {
    if (state.proxyType == ProxyType.direct ||
        state.serverConfig.host.isEmpty) {
      state = state.copyWith(latencyMs: 0);
      return;
    }

    try {
      final result = await _proxyChannel.invokeMethod<int>('measureLatency', {
        'host': state.serverConfig.host,
        'port': state.serverConfig.port,
      });
      state = state.copyWith(latencyMs: result ?? -1);
    } catch (_) {
      state = state.copyWith(latencyMs: -1);
    }
  }

  /// Check current connection status from platform.
  Future<void> _checkConnectionStatus() async {
    try {
      final result =
          await _proxyChannel.invokeMethod<Map>('getProxyStatus');
      if (result != null) {
        final statusMap = Map<String, dynamic>.from(result);
        final isActive = statusMap['active'] as bool? ?? false;
        final latency = (statusMap['latencyMs'] as num?)?.toInt() ?? -1;
        state = state.copyWith(
          connectionStatus: isActive
              ? ProxyConnectionStatus.connected
              : ProxyConnectionStatus.disconnected,
          latencyMs: latency,
        );
        if (isActive) {
          _startLatencyMonitoring();
        }
      }
    } catch (_) {
      // Silently handle — status will show as disconnected
    }
  }

  /// Start periodic latency measurement.
  void _startLatencyMonitoring() {
    _stopLatencyMonitoring();
    _latencyTimer = Timer.periodic(const Duration(seconds: 10), (_) {
      measureLatency();
    });
    // Measure immediately
    measureLatency();
  }

  /// Stop periodic latency measurement.
  void _stopLatencyMonitoring() {
    _latencyTimer?.cancel();
    _latencyTimer = null;
  }

  /// Clear error message.
  void clearError() {
    state = state.copyWith(errorMessage: null);
  }

  @override
  void dispose() {
    _stopLatencyMonitoring();
    super.dispose();
  }
}

/// Provider for Network Proxy page state.
final networkProxyProvider =
    StateNotifierProvider.autoDispose<NetworkProxyNotifier, NetworkProxyState>(
  (ref) {
    final notifier = NetworkProxyNotifier();
    notifier.initialize();
    return notifier;
  },
);


// ─────────────────────────────────────────────────────────────────────────────
// NetworkProxyPage Widget
// ─────────────────────────────────────────────────────────────────────────────

/// Network Proxy configuration page with proxy type selection, server config,
/// per-app routing rules, connection status indicator, and latency display.
///
/// Validates: Requirements 14.5, 14.9, 14.10
class NetworkProxyPage extends ConsumerStatefulWidget {
  const NetworkProxyPage({super.key});

  @override
  ConsumerState<NetworkProxyPage> createState() => _NetworkProxyPageState();
}

class _NetworkProxyPageState extends ConsumerState<NetworkProxyPage> {
  final _hostController = TextEditingController();
  final _portController = TextEditingController();
  final _usernameController = TextEditingController();
  final _passwordController = TextEditingController();
  final _formKey = GlobalKey<FormState>();
  bool _obscurePassword = true;

  @override
  void initState() {
    super.initState();
    // Sync controllers with initial state after first build
    WidgetsBinding.instance.addPostFrameCallback((_) {
      final state = ref.read(networkProxyProvider);
      _hostController.text = state.serverConfig.host;
      _portController.text =
          state.serverConfig.port > 0 ? state.serverConfig.port.toString() : '';
      _usernameController.text = state.serverConfig.username;
      _passwordController.text = state.serverConfig.password;
    });
  }

  @override
  void dispose() {
    _hostController.dispose();
    _portController.dispose();
    _usernameController.dispose();
    _passwordController.dispose();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    final state = ref.watch(networkProxyProvider);
    final theme = Theme.of(context);
    final colorScheme = theme.colorScheme;

    return Scaffold(
      appBar: AppBar(
        title: const Text('网络代理'),
        actions: [
          // Connection status chip in app bar
          _ConnectionStatusChip(status: state.connectionStatus),
          const SizedBox(width: 8),
        ],
      ),
      body: state.isLoading
          ? const Center(child: CircularProgressIndicator())
          : Column(
              children: [
                // Error banner
                if (state.errorMessage != null)
                  MaterialBanner(
                    content: Text(state.errorMessage!),
                    backgroundColor: colorScheme.errorContainer,
                    contentTextStyle:
                        TextStyle(color: colorScheme.onErrorContainer),
                    actions: [
                      TextButton(
                        onPressed: () =>
                            ref.read(networkProxyProvider.notifier).clearError(),
                        child: const Text('关闭'),
                      ),
                    ],
                  ),
                // Main content
                Expanded(
                  child: ListView(
                    padding: const EdgeInsets.all(16),
                    children: [
                      // ── Connection Status & Latency ──
                      _buildStatusCard(context, state),
                      const SizedBox(height: 16),

                      // ── Proxy Type Selection ──
                      _buildProxyTypeSelector(context, state),
                      const SizedBox(height: 16),

                      // ── Server Configuration Form ──
                      if (state.proxyType != ProxyType.direct) ...[
                        _buildServerConfigForm(context, state),
                        const SizedBox(height: 16),
                      ],

                      // ── Per-App Routing Rules ──
                      _buildRoutingRulesSection(context, state),
                    ],
                  ),
                ),
              ],
            ),
      // Connect/Disconnect FAB
      floatingActionButton: state.proxyType != ProxyType.direct
          ? FloatingActionButton.extended(
              onPressed: state.connectionStatus ==
                      ProxyConnectionStatus.connected
                  ? () => ref.read(networkProxyProvider.notifier).disconnect()
                  : () {
                      _syncConfigToState();
                      ref.read(networkProxyProvider.notifier).connect();
                    },
              icon: Icon(
                state.connectionStatus == ProxyConnectionStatus.connected
                    ? Icons.stop_rounded
                    : Icons.play_arrow_rounded,
              ),
              label: Text(
                state.connectionStatus == ProxyConnectionStatus.connected
                    ? '断开代理'
                    : '连接代理',
              ),
              backgroundColor:
                  state.connectionStatus == ProxyConnectionStatus.connected
                      ? colorScheme.error
                      : colorScheme.primary,
              foregroundColor:
                  state.connectionStatus == ProxyConnectionStatus.connected
                      ? colorScheme.onError
                      : colorScheme.onPrimary,
            )
          : null,
    );
  }

  /// Sync text field values to state before connecting.
  void _syncConfigToState() {
    final config = ProxyServerConfig(
      host: _hostController.text.trim(),
      port: int.tryParse(_portController.text.trim()) ?? 1080,
      username: _usernameController.text.trim(),
      password: _passwordController.text.trim(),
    );
    ref.read(networkProxyProvider.notifier).updateServerConfig(config);
  }

  // ─────────────────────────────────────────────────────────────────────────
  // Connection Status & Latency Card
  // ─────────────────────────────────────────────────────────────────────────

  Widget _buildStatusCard(BuildContext context, NetworkProxyState state) {
    final theme = Theme.of(context);
    final colorScheme = theme.colorScheme;

    return TigerCard(
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          Row(
            children: [
              Icon(Icons.wifi_tethering, color: colorScheme.primary),
              const SizedBox(width: 8),
              Text('连接状态', style: theme.textTheme.titleMedium),
            ],
          ),
          const SizedBox(height: 16),
          Row(
            children: [
              // Status indicator
              _AnimatedStatusDot(status: state.connectionStatus),
              const SizedBox(width: 12),
              Expanded(
                child: Column(
                  crossAxisAlignment: CrossAxisAlignment.start,
                  children: [
                    Text(
                      state.connectionStatus.label,
                      style: theme.textTheme.bodyLarge?.copyWith(
                        fontWeight: FontWeight.w600,
                        color: state.connectionStatus.color,
                      ),
                    ),
                    if (state.connectionStatus ==
                        ProxyConnectionStatus.connected)
                      Text(
                        '${state.proxyType.label} → '
                        '${state.serverConfig.host}:${state.serverConfig.port}',
                        style: theme.textTheme.bodySmall?.copyWith(
                          color: colorScheme.onSurfaceVariant,
                        ),
                      ),
                  ],
                ),
              ),
              // Latency display
              if (state.connectionStatus == ProxyConnectionStatus.connected)
                _LatencyBadge(latencyMs: state.latencyMs),
            ],
          ),
          // Active routing rules count
          if (state.routingRules.isNotEmpty) ...[
            const SizedBox(height: 12),
            const Divider(height: 1),
            const SizedBox(height: 12),
            Row(
              children: [
                Icon(Icons.apps_outlined,
                    size: 16, color: colorScheme.onSurfaceVariant),
                const SizedBox(width: 6),
                Text(
                  '${state.routingRules.where((r) => r.enabled).length} 个应用已配置路由规则',
                  style: theme.textTheme.bodySmall?.copyWith(
                    color: colorScheme.onSurfaceVariant,
                  ),
                ),
              ],
            ),
          ],
        ],
      ),
    );
  }

  // ─────────────────────────────────────────────────────────────────────────
  // Proxy Type Selector
  // ─────────────────────────────────────────────────────────────────────────

  Widget _buildProxyTypeSelector(BuildContext context, NetworkProxyState state) {
    final theme = Theme.of(context);
    final colorScheme = theme.colorScheme;

    return TigerCard(
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          Row(
            children: [
              Icon(Icons.router_outlined, color: colorScheme.primary),
              const SizedBox(width: 8),
              Text('代理类型', style: theme.textTheme.titleMedium),
            ],
          ),
          const SizedBox(height: 12),
          SegmentedButton<ProxyType>(
            segments: ProxyType.values.map((type) {
              return ButtonSegment<ProxyType>(
                value: type,
                label: Text(type.label),
                icon: Icon(type.icon),
              );
            }).toList(),
            selected: {state.proxyType},
            onSelectionChanged: (selected) {
              ref
                  .read(networkProxyProvider.notifier)
                  .setProxyType(selected.first);
            },
            showSelectedIcon: true,
          ),
          const SizedBox(height: 8),
          Text(
            _proxyTypeDescription(state.proxyType),
            style: theme.textTheme.bodySmall?.copyWith(
              color: colorScheme.onSurfaceVariant,
            ),
          ),
        ],
      ),
    );
  }

  String _proxyTypeDescription(ProxyType type) {
    switch (type) {
      case ProxyType.socks5:
        return 'SOCKS5 代理支持 TCP/UDP 转发，适用于全协议流量透明代理。支持用户名/密码认证 (RFC 1929)。';
      case ProxyType.http:
        return 'HTTP 代理适用于 HTTP/HTTPS 流量转发。支持 Basic/Digest 认证。';
      case ProxyType.direct:
        return '直连模式不经过任何代理，所有流量直接访问目标服务器。用于临时禁用代理。';
    }
  }

  // ─────────────────────────────────────────────────────────────────────────
  // Server Configuration Form
  // ─────────────────────────────────────────────────────────────────────────

  Widget _buildServerConfigForm(BuildContext context, NetworkProxyState state) {
    final theme = Theme.of(context);
    final colorScheme = theme.colorScheme;

    return TigerCard(
      child: Form(
        key: _formKey,
        child: Column(
          crossAxisAlignment: CrossAxisAlignment.start,
          children: [
            Row(
              children: [
                Icon(Icons.dns_outlined, color: colorScheme.primary),
                const SizedBox(width: 8),
                Text('服务器配置', style: theme.textTheme.titleMedium),
              ],
            ),
            const SizedBox(height: 16),
            // Host field
            TextFormField(
              controller: _hostController,
              decoration: const InputDecoration(
                labelText: '服务器地址',
                hintText: '例: 192.168.1.1 或 proxy.example.com',
                prefixIcon: Icon(Icons.computer_outlined),
                border: OutlineInputBorder(),
              ),
              keyboardType: TextInputType.url,
              validator: _validateHost,
              onChanged: (_) => _syncConfigToState(),
            ),
            const SizedBox(height: 12),
            // Port field
            TextFormField(
              controller: _portController,
              decoration: InputDecoration(
                labelText: '端口',
                hintText: state.proxyType == ProxyType.socks5 ? '1080' : '8080',
                prefixIcon: const Icon(Icons.numbers_outlined),
                border: const OutlineInputBorder(),
              ),
              keyboardType: TextInputType.number,
              inputFormatters: [
                FilteringTextInputFormatter.digitsOnly,
                LengthLimitingTextInputFormatter(5),
              ],
              validator: _validatePort,
              onChanged: (_) => _syncConfigToState(),
            ),
            const SizedBox(height: 16),
            // Auth section header
            Row(
              children: [
                Icon(Icons.lock_outline,
                    size: 18, color: colorScheme.onSurfaceVariant),
                const SizedBox(width: 6),
                Text(
                  '认证信息 (可选)',
                  style: theme.textTheme.labelLarge?.copyWith(
                    color: colorScheme.onSurfaceVariant,
                  ),
                ),
              ],
            ),
            const SizedBox(height: 8),
            // Username field
            TextFormField(
              controller: _usernameController,
              decoration: const InputDecoration(
                labelText: '用户名',
                prefixIcon: Icon(Icons.person_outline),
                border: OutlineInputBorder(),
              ),
              onChanged: (_) => _syncConfigToState(),
            ),
            const SizedBox(height: 12),
            // Password field
            TextFormField(
              controller: _passwordController,
              decoration: InputDecoration(
                labelText: '密码',
                prefixIcon: const Icon(Icons.key_outlined),
                border: const OutlineInputBorder(),
                suffixIcon: IconButton(
                  icon: Icon(
                    _obscurePassword
                        ? Icons.visibility_outlined
                        : Icons.visibility_off_outlined,
                  ),
                  onPressed: () {
                    setState(() => _obscurePassword = !_obscurePassword);
                  },
                ),
              ),
              obscureText: _obscurePassword,
              onChanged: (_) => _syncConfigToState(),
            ),
            const SizedBox(height: 12),
            // Test connection button
            Align(
              alignment: Alignment.centerRight,
              child: OutlinedButton.icon(
                onPressed: () {
                  _syncConfigToState();
                  ref.read(networkProxyProvider.notifier).measureLatency();
                },
                icon: const Icon(Icons.speed_outlined, size: 18),
                label: const Text('测试延迟'),
              ),
            ),
          ],
        ),
      ),
    );
  }

  String? _validateHost(String? value) {
    if (value == null || value.trim().isEmpty) return '请输入服务器地址';
    final trimmed = value.trim();
    final ipRegex = RegExp(r'^(\d{1,3}\.){3}\d{1,3}$');
    final domainRegex = RegExp(
      r'^[a-zA-Z0-9]([a-zA-Z0-9\-]*[a-zA-Z0-9])?(\.[a-zA-Z0-9]([a-zA-Z0-9\-]*[a-zA-Z0-9])?)*$',
    );
    if (!ipRegex.hasMatch(trimmed) && !domainRegex.hasMatch(trimmed)) {
      return '无效地址 (IP 或域名)';
    }
    if (ipRegex.hasMatch(trimmed)) {
      final parts = trimmed.split('.');
      for (final part in parts) {
        final num = int.tryParse(part);
        if (num == null || num < 0 || num > 255) {
          return 'IP 地址无效';
        }
      }
    }
    return null;
  }

  String? _validatePort(String? value) {
    if (value == null || value.trim().isEmpty) return '请输入端口号';
    final port = int.tryParse(value.trim());
    if (port == null || port < 1 || port > 65535) {
      return '端口范围: 1-65535';
    }
    return null;
  }

  // ─────────────────────────────────────────────────────────────────────────
  // Per-App Routing Rules
  // ─────────────────────────────────────────────────────────────────────────

  Widget _buildRoutingRulesSection(
      BuildContext context, NetworkProxyState state) {
    final theme = Theme.of(context);
    final colorScheme = theme.colorScheme;

    return TigerCard(
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          Row(
            children: [
              Icon(Icons.alt_route_outlined, color: colorScheme.primary),
              const SizedBox(width: 8),
              Text('应用路由规则', style: theme.textTheme.titleMedium),
              const Spacer(),
              if (state.routingRules.isNotEmpty)
                Text(
                  '${state.routingRules.length} 个应用',
                  style: theme.textTheme.labelSmall?.copyWith(
                    color: colorScheme.onSurfaceVariant,
                  ),
                ),
            ],
          ),
          const SizedBox(height: 8),
          Text(
            '为每个应用单独配置代理路由。仅选中的应用流量会经过代理 (基于 UID 的 iptables 规则)。',
            style: theme.textTheme.bodySmall?.copyWith(
              color: colorScheme.onSurfaceVariant,
            ),
          ),
          const SizedBox(height: 12),

          // Routing rules list
          if (state.routingRules.isEmpty)
            _buildEmptyRulesPlaceholder(context)
          else
            ...state.routingRules.map((rule) {
              return _RoutingRuleTile(
                rule: rule,
                onToggle: (enabled) {
                  ref
                      .read(networkProxyProvider.notifier)
                      .toggleRoutingRule(rule.packageName, enabled);
                },
                onChangeType: (type) {
                  ref
                      .read(networkProxyProvider.notifier)
                      .setRuleProxyType(rule.packageName, type);
                },
                onRemove: () {
                  ref
                      .read(networkProxyProvider.notifier)
                      .removeRoutingRule(rule.packageName);
                },
              );
            }),

          const SizedBox(height: 12),
          // Add app button
          SizedBox(
            width: double.infinity,
            child: FilledButton.tonalIcon(
              onPressed: () => _showAddAppSheet(context),
              icon: const Icon(Icons.add),
              label: const Text('添加应用'),
            ),
          ),
        ],
      ),
    );
  }

  Widget _buildEmptyRulesPlaceholder(BuildContext context) {
    final theme = Theme.of(context);
    return Center(
      child: Padding(
        padding: const EdgeInsets.symmetric(vertical: 24),
        child: Column(
          children: [
            Icon(
              Icons.app_blocking_outlined,
              size: 48,
              color: theme.colorScheme.onSurfaceVariant.withValues(alpha: 0.4),
            ),
            const SizedBox(height: 8),
            Text(
              '未配置应用路由规则',
              style: theme.textTheme.bodyMedium?.copyWith(
                color: theme.colorScheme.onSurfaceVariant,
              ),
            ),
            const SizedBox(height: 4),
            Text(
              '点击下方按钮添加需要代理的应用',
              style: theme.textTheme.bodySmall?.copyWith(
                color: theme.colorScheme.onSurfaceVariant,
              ),
            ),
          ],
        ),
      ),
    );
  }

  /// Show bottom sheet to pick apps for routing rules.
  void _showAddAppSheet(BuildContext context) {
    showModalBottomSheet(
      context: context,
      isScrollControlled: true,
      useSafeArea: true,
      builder: (context) => DraggableScrollableSheet(
        initialChildSize: 0.7,
        minChildSize: 0.4,
        maxChildSize: 0.95,
        expand: false,
        builder: (context, scrollController) => _AppPickerBottomSheet(
          scrollController: scrollController,
        ),
      ),
    );
  }
}


// ─────────────────────────────────────────────────────────────────────────────
// Supporting Widgets
// ─────────────────────────────────────────────────────────────────────────────

/// Animated connection status dot indicator.
class _AnimatedStatusDot extends StatefulWidget {
  const _AnimatedStatusDot({required this.status});

  final ProxyConnectionStatus status;

  @override
  State<_AnimatedStatusDot> createState() => _AnimatedStatusDotState();
}

class _AnimatedStatusDotState extends State<_AnimatedStatusDot>
    with SingleTickerProviderStateMixin {
  late AnimationController _controller;
  late Animation<double> _animation;

  @override
  void initState() {
    super.initState();
    _controller = AnimationController(
      vsync: this,
      duration: const Duration(milliseconds: 1200),
    );
    _animation = Tween<double>(begin: 0.4, end: 1.0).animate(
      CurvedAnimation(parent: _controller, curve: Curves.easeInOut),
    );
    _updateAnimation();
  }

  @override
  void didUpdateWidget(_AnimatedStatusDot oldWidget) {
    super.didUpdateWidget(oldWidget);
    if (oldWidget.status != widget.status) {
      _updateAnimation();
    }
  }

  void _updateAnimation() {
    if (widget.status == ProxyConnectionStatus.connecting) {
      _controller.repeat(reverse: true);
    } else {
      _controller.stop();
      _controller.value = 1.0;
    }
  }

  @override
  void dispose() {
    _controller.dispose();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    return AnimatedBuilder(
      animation: _animation,
      builder: (context, child) {
        return Container(
          width: 14,
          height: 14,
          decoration: BoxDecoration(
            shape: BoxShape.circle,
            color: widget.status.color.withValues(alpha: _animation.value),
            boxShadow: widget.status == ProxyConnectionStatus.connected
                ? [
                    BoxShadow(
                      color: widget.status.color.withValues(alpha: 0.3),
                      blurRadius: 6,
                      spreadRadius: 1,
                    ),
                  ]
                : null,
          ),
        );
      },
    );
  }
}

/// Connection status chip for the app bar.
class _ConnectionStatusChip extends StatelessWidget {
  const _ConnectionStatusChip({required this.status});

  final ProxyConnectionStatus status;

  @override
  Widget build(BuildContext context) {
    if (status == ProxyConnectionStatus.disconnected) {
      return const SizedBox.shrink();
    }

    return Padding(
      padding: const EdgeInsets.only(right: 8),
      child: Chip(
        avatar: Icon(
          _iconForStatus(status),
          size: 16,
          color: status.color,
        ),
        label: Text(
          status.label,
          style: Theme.of(context).textTheme.labelSmall,
        ),
        visualDensity: VisualDensity.compact,
        materialTapTargetSize: MaterialTapTargetSize.shrinkWrap,
      ),
    );
  }

  IconData _iconForStatus(ProxyConnectionStatus status) {
    switch (status) {
      case ProxyConnectionStatus.connected:
        return Icons.check_circle;
      case ProxyConnectionStatus.connecting:
        return Icons.sync;
      case ProxyConnectionStatus.error:
        return Icons.error;
      case ProxyConnectionStatus.disconnected:
        return Icons.circle_outlined;
    }
  }
}

/// Latency badge showing measured latency in ms.
class _LatencyBadge extends StatelessWidget {
  const _LatencyBadge({required this.latencyMs});

  final int latencyMs;

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    final Color badgeColor;
    final String label;

    if (latencyMs < 0) {
      badgeColor = Colors.grey;
      label = '-- ms';
    } else if (latencyMs < 100) {
      badgeColor = Colors.green;
      label = '$latencyMs ms';
    } else if (latencyMs < 300) {
      badgeColor = Colors.orange;
      label = '$latencyMs ms';
    } else {
      badgeColor = Colors.red;
      label = '$latencyMs ms';
    }

    return Container(
      padding: const EdgeInsets.symmetric(horizontal: 10, vertical: 4),
      decoration: BoxDecoration(
        color: badgeColor.withValues(alpha: 0.12),
        borderRadius: BorderRadius.circular(12),
        border: Border.all(color: badgeColor.withValues(alpha: 0.3)),
      ),
      child: Row(
        mainAxisSize: MainAxisSize.min,
        children: [
          Icon(Icons.speed_outlined, size: 14, color: badgeColor),
          const SizedBox(width: 4),
          Text(
            label,
            style: theme.textTheme.labelMedium?.copyWith(
              color: badgeColor,
              fontWeight: FontWeight.w600,
            ),
          ),
        ],
      ),
    );
  }
}

/// A single routing rule tile showing app info with proxy type and toggle.
class _RoutingRuleTile extends StatelessWidget {
  const _RoutingRuleTile({
    required this.rule,
    required this.onToggle,
    required this.onChangeType,
    required this.onRemove,
  });

  final AppRoutingRule rule;
  final ValueChanged<bool> onToggle;
  final ValueChanged<ProxyType> onChangeType;
  final VoidCallback onRemove;

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    final colorScheme = theme.colorScheme;

    return Padding(
      padding: const EdgeInsets.symmetric(vertical: 4),
      child: Card(
        margin: EdgeInsets.zero,
        color: rule.enabled
            ? null
            : colorScheme.surfaceContainerHighest.withValues(alpha: 0.5),
        child: Padding(
          padding: const EdgeInsets.symmetric(horizontal: 12, vertical: 8),
          child: Row(
            children: [
              // App icon
              CircleAvatar(
                radius: 18,
                backgroundColor: colorScheme.secondaryContainer,
                child: rule.iconBytes != null
                    ? ClipOval(
                        child: Image.memory(
                          rule.iconBytes!,
                          width: 28,
                          height: 28,
                          fit: BoxFit.cover,
                        ),
                      )
                    : Icon(
                        Icons.android,
                        size: 20,
                        color: colorScheme.onSecondaryContainer,
                      ),
              ),
              const SizedBox(width: 12),
              // App name and package
              Expanded(
                child: Column(
                  crossAxisAlignment: CrossAxisAlignment.start,
                  children: [
                    Text(
                      rule.appName,
                      style: theme.textTheme.bodyMedium?.copyWith(
                        fontWeight: FontWeight.w500,
                        color: rule.enabled
                            ? null
                            : colorScheme.onSurfaceVariant,
                      ),
                      maxLines: 1,
                      overflow: TextOverflow.ellipsis,
                    ),
                    const SizedBox(height: 2),
                    Row(
                      children: [
                        // Proxy type dropdown
                        _ProxyTypeDropdown(
                          value: rule.proxyType,
                          onChanged: rule.enabled ? onChangeType : null,
                        ),
                        const SizedBox(width: 8),
                        Text(
                          'UID: ${rule.uid}',
                          style: theme.textTheme.labelSmall?.copyWith(
                            color: colorScheme.onSurfaceVariant,
                          ),
                        ),
                      ],
                    ),
                  ],
                ),
              ),
              // Enable/disable switch
              Switch(
                value: rule.enabled,
                onChanged: onToggle,
                materialTapTargetSize: MaterialTapTargetSize.shrinkWrap,
              ),
              // Remove button
              IconButton(
                icon: const Icon(Icons.close, size: 18),
                onPressed: onRemove,
                visualDensity: VisualDensity.compact,
                tooltip: '移除',
              ),
            ],
          ),
        ),
      ),
    );
  }
}

/// Compact proxy type dropdown for per-app rule.
class _ProxyTypeDropdown extends StatelessWidget {
  const _ProxyTypeDropdown({
    required this.value,
    required this.onChanged,
  });

  final ProxyType value;
  final ValueChanged<ProxyType>? onChanged;

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    final colorScheme = theme.colorScheme;

    return Container(
      padding: const EdgeInsets.symmetric(horizontal: 6, vertical: 2),
      decoration: BoxDecoration(
        borderRadius: BorderRadius.circular(4),
        color: colorScheme.primaryContainer.withValues(alpha: 0.5),
      ),
      child: DropdownButtonHideUnderline(
        child: DropdownButton<ProxyType>(
          value: value,
          isDense: true,
          style: theme.textTheme.labelSmall?.copyWith(
            color: colorScheme.primary,
            fontWeight: FontWeight.w600,
          ),
          icon: Icon(Icons.arrow_drop_down,
              size: 16, color: colorScheme.primary),
          items: ProxyType.values.map((type) {
            return DropdownMenuItem<ProxyType>(
              value: type,
              child: Text(type.label),
            );
          }).toList(),
          onChanged: onChanged != null
              ? (type) {
                  if (type != null) onChanged!(type);
                }
              : null,
        ),
      ),
    );
  }
}


// ─────────────────────────────────────────────────────────────────────────────
// App Picker Bottom Sheet
// ─────────────────────────────────────────────────────────────────────────────

/// Bottom sheet for selecting apps to add to routing rules.
class _AppPickerBottomSheet extends ConsumerStatefulWidget {
  const _AppPickerBottomSheet({required this.scrollController});

  final ScrollController scrollController;

  @override
  ConsumerState<_AppPickerBottomSheet> createState() =>
      _AppPickerBottomSheetState();
}

class _AppPickerBottomSheetState extends ConsumerState<_AppPickerBottomSheet> {
  final _searchController = TextEditingController();

  @override
  void dispose() {
    _searchController.dispose();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    final state = ref.watch(networkProxyProvider);
    final theme = Theme.of(context);
    final colorScheme = theme.colorScheme;

    // Filter out apps already in routing rules
    final existingPackages =
        state.routingRules.map((r) => r.packageName).toSet();
    final availableApps = state.filteredAvailableApps
        .where((app) => !existingPackages.contains(app.packageName))
        .toList();

    return Column(
      children: [
        // Handle bar
        Padding(
          padding: const EdgeInsets.only(top: 8, bottom: 4),
          child: Container(
            width: 40,
            height: 4,
            decoration: BoxDecoration(
              color: colorScheme.onSurfaceVariant.withValues(alpha: 0.3),
              borderRadius: BorderRadius.circular(2),
            ),
          ),
        ),
        // Title
        Padding(
          padding: const EdgeInsets.symmetric(horizontal: 16, vertical: 8),
          child: Row(
            children: [
              Icon(Icons.app_registration, color: colorScheme.primary),
              const SizedBox(width: 8),
              Text('选择应用', style: theme.textTheme.titleMedium),
              const Spacer(),
              Text(
                '${availableApps.length} 个可用',
                style: theme.textTheme.labelSmall?.copyWith(
                  color: colorScheme.onSurfaceVariant,
                ),
              ),
            ],
          ),
        ),
        // Search bar
        Padding(
          padding: const EdgeInsets.symmetric(horizontal: 16, vertical: 4),
          child: TextField(
            controller: _searchController,
            decoration: InputDecoration(
              hintText: '搜索应用名称或包名...',
              prefixIcon: const Icon(Icons.search, size: 20),
              border: const OutlineInputBorder(),
              isDense: true,
              contentPadding:
                  const EdgeInsets.symmetric(horizontal: 12, vertical: 10),
              suffixIcon: _searchController.text.isNotEmpty
                  ? IconButton(
                      icon: const Icon(Icons.clear, size: 18),
                      onPressed: () {
                        _searchController.clear();
                        ref
                            .read(networkProxyProvider.notifier)
                            .setSearchQuery('');
                      },
                    )
                  : null,
            ),
            onChanged: (value) {
              ref.read(networkProxyProvider.notifier).setSearchQuery(value);
            },
          ),
        ),
        const Divider(),
        // App list
        Expanded(
          child: availableApps.isEmpty
              ? Center(
                  child: Column(
                    mainAxisSize: MainAxisSize.min,
                    children: [
                      Icon(
                        Icons.search_off,
                        size: 48,
                        color: colorScheme.onSurfaceVariant.withValues(alpha: 0.4),
                      ),
                      const SizedBox(height: 8),
                      Text(
                        '未找到匹配的应用',
                        style: theme.textTheme.bodyMedium?.copyWith(
                          color: colorScheme.onSurfaceVariant,
                        ),
                      ),
                    ],
                  ),
                )
              : ListView.builder(
                  controller: widget.scrollController,
                  itemCount: availableApps.length,
                  itemBuilder: (context, index) {
                    final app = availableApps[index];
                    return ListTile(
                      leading: CircleAvatar(
                        radius: 18,
                        backgroundColor: colorScheme.secondaryContainer,
                        child: app.iconBytes != null
                            ? ClipOval(
                                child: Image.memory(
                                  app.iconBytes!,
                                  width: 28,
                                  height: 28,
                                  fit: BoxFit.cover,
                                ),
                              )
                            : Icon(
                                Icons.android,
                                size: 20,
                                color: colorScheme.onSecondaryContainer,
                              ),
                      ),
                      title: Text(
                        app.appName,
                        maxLines: 1,
                        overflow: TextOverflow.ellipsis,
                      ),
                      subtitle: Text(
                        '${app.packageName} (UID: ${app.uid})',
                        maxLines: 1,
                        overflow: TextOverflow.ellipsis,
                        style: theme.textTheme.bodySmall,
                      ),
                      trailing: IconButton(
                        icon: Icon(
                          Icons.add_circle_outline,
                          color: colorScheme.primary,
                        ),
                        onPressed: () {
                          ref
                              .read(networkProxyProvider.notifier)
                              .addRoutingRule(app);
                          // Show feedback
                          ScaffoldMessenger.of(context).showSnackBar(
                            SnackBar(
                              content: Text('已添加: ${app.appName}'),
                              duration: const Duration(seconds: 1),
                              behavior: SnackBarBehavior.floating,
                            ),
                          );
                        },
                      ),
                      dense: true,
                    );
                  },
                ),
        ),
      ],
    );
  }
}


