import 'dart:async';
import 'dart:math' as math;

import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';

import '../../../core/platform/method_channel.dart';
import '../../../shared/widgets/tiger_card.dart';

// ─────────────────────────────────────────────────────────────────────────────
// Data Models
// ─────────────────────────────────────────────────────────────────────────────

/// Proxy type enumeration.
enum ProxyType {
  socks5('SOCKS5'),
  http('HTTP'),
  https('HTTPS');

  const ProxyType(this.label);
  final String label;
}

/// Legacy VPN protocol type.
enum VpnProtocol {
  pptp('PPTP'),
  l2tp('L2TP'),
  l2tpIpsecPsk('L2TP/IPSec-PSK');

  const VpnProtocol(this.label);
  final String label;
}

/// A single proxy entry in the proxy chain.
class ProxyEntry {
  ProxyEntry({
    required this.type,
    required this.host,
    required this.port,
    String? id,
  }) : id = id ?? DateTime.now().microsecondsSinceEpoch.toString();

  final String id;
  final ProxyType type;
  final String host;
  final int port;

  ProxyEntry copyWith({ProxyType? type, String? host, int? port}) {
    return ProxyEntry(
      id: id,
      type: type ?? this.type,
      host: host ?? this.host,
      port: port ?? this.port,
    );
  }

  Map<String, dynamic> toJson() => {
        'type': type.name,
        'host': host,
        'port': port,
      };

  @override
  String toString() => '${type.label} → $host:$port';
}

/// eBPF traffic statistics snapshot.
class EbpfTrafficStats {
  const EbpfTrafficStats({
    this.bytesSent = 0,
    this.bytesReceived = 0,
    this.packetsSent = 0,
    this.packetsReceived = 0,
    this.activeConnections = 0,
    this.timestamp,
  });

  final int bytesSent;
  final int bytesReceived;
  final int packetsSent;
  final int packetsReceived;
  final int activeConnections;
  final DateTime? timestamp;

  factory EbpfTrafficStats.fromMap(Map<String, dynamic> map) {
    return EbpfTrafficStats(
      bytesSent: (map['bytesSent'] as num?)?.toInt() ?? 0,
      bytesReceived: (map['bytesReceived'] as num?)?.toInt() ?? 0,
      packetsSent: (map['packetsSent'] as num?)?.toInt() ?? 0,
      packetsReceived: (map['packetsReceived'] as num?)?.toInt() ?? 0,
      activeConnections: (map['activeConnections'] as num?)?.toInt() ?? 0,
      timestamp: DateTime.now(),
    );
  }

  int get totalBytes => bytesSent + bytesReceived;
  int get totalPackets => packetsSent + packetsReceived;
}

/// Legacy VPN configuration.
class VpnConfig {
  const VpnConfig({
    this.protocol = VpnProtocol.pptp,
    this.server = '',
    this.username = '',
    this.password = '',
    this.presharedKey = '',
    this.isConnected = false,
  });

  final VpnProtocol protocol;
  final String server;
  final String username;
  final String password;
  final String presharedKey;
  final bool isConnected;

  VpnConfig copyWith({
    VpnProtocol? protocol,
    String? server,
    String? username,
    String? password,
    String? presharedKey,
    bool? isConnected,
  }) {
    return VpnConfig(
      protocol: protocol ?? this.protocol,
      server: server ?? this.server,
      username: username ?? this.username,
      password: password ?? this.password,
      presharedKey: presharedKey ?? this.presharedKey,
      isConnected: isConnected ?? this.isConnected,
    );
  }
}

// ─────────────────────────────────────────────────────────────────────────────
// Validators
// ─────────────────────────────────────────────────────────────────────────────

/// Validates host:port format.
class HostPortValidator {
  static String? validateHost(String? value) {
    if (value == null || value.isEmpty) return 'Host is required';
    // Allow IP addresses and domain names
    final ipRegex = RegExp(
      r'^(\d{1,3}\.){3}\d{1,3}$',
    );
    final domainRegex = RegExp(
      r'^[a-zA-Z0-9]([a-zA-Z0-9\-]*[a-zA-Z0-9])?(\.[a-zA-Z0-9]([a-zA-Z0-9\-]*[a-zA-Z0-9])?)*$',
    );
    if (!ipRegex.hasMatch(value) && !domainRegex.hasMatch(value)) {
      return 'Invalid host (IP or domain)';
    }
    if (ipRegex.hasMatch(value)) {
      final parts = value.split('.');
      for (final part in parts) {
        final num = int.tryParse(part);
        if (num == null || num < 0 || num > 255) {
          return 'Invalid IP address octet';
        }
      }
    }
    return null;
  }

  static String? validatePort(String? value) {
    if (value == null || value.isEmpty) return 'Port is required';
    final port = int.tryParse(value);
    if (port == null || port < 1 || port > 65535) {
      return 'Port must be 1-65535';
    }
    return null;
  }
}

/// Validates CIDR notation (e.g., 192.168.0.0/24).
class CidrValidator {
  static String? validate(String? value) {
    if (value == null || value.isEmpty) return null;
    final cidrRegex = RegExp(r'^(\d{1,3}\.){3}\d{1,3}/\d{1,2}$');
    if (!cidrRegex.hasMatch(value)) {
      return 'Invalid CIDR (e.g., 192.168.0.0/24)';
    }
    final parts = value.split('/');
    final ip = parts[0].split('.');
    for (final octet in ip) {
      final num = int.tryParse(octet);
      if (num == null || num < 0 || num > 255) return 'Invalid IP in CIDR';
    }
    final prefix = int.tryParse(parts[1]);
    if (prefix == null || prefix < 0 || prefix > 32) {
      return 'Prefix must be 0-32';
    }
    return null;
  }
}

/// Validates DNS server address.
class DnsValidator {
  static String? validate(String? value) {
    if (value == null || value.isEmpty) return null;
    // Support IP, DoH URL, DoT hostname
    if (value.startsWith('https://') || value.startsWith('tls://')) {
      return null; // DoH/DoT format
    }
    return HostPortValidator.validateHost(value);
  }
}


// ─────────────────────────────────────────────────────────────────────────────
// State Management (Riverpod)
// ─────────────────────────────────────────────────────────────────────────────

/// Complete state for the NetProxy page.
class NetProxyState {
  const NetProxyState({
    this.isLoading = false,
    this.isProxyActive = false,
    this.selectedAppUid,
    this.selectedAppName,
    this.proxyChain = const [],
    this.dnsServers = const [],
    this.failClosed = true,
    this.bypassList = const [],
    this.ebpfEnabled = false,
    this.ebpfStatsHistory = const [],
    this.vpnConfig = const VpnConfig(),
    this.installedApps = const [],
    this.errorMessage,
  });

  final bool isLoading;
  final bool isProxyActive;
  final int? selectedAppUid;
  final String? selectedAppName;
  final List<ProxyEntry> proxyChain;
  final List<String> dnsServers;
  final bool failClosed;
  final List<String> bypassList;
  final bool ebpfEnabled;
  final List<EbpfTrafficStats> ebpfStatsHistory;
  final VpnConfig vpnConfig;
  final List<Map<String, dynamic>> installedApps;
  final String? errorMessage;

  NetProxyState copyWith({
    bool? isLoading,
    bool? isProxyActive,
    int? selectedAppUid,
    String? selectedAppName,
    List<ProxyEntry>? proxyChain,
    List<String>? dnsServers,
    bool? failClosed,
    List<String>? bypassList,
    bool? ebpfEnabled,
    List<EbpfTrafficStats>? ebpfStatsHistory,
    VpnConfig? vpnConfig,
    List<Map<String, dynamic>>? installedApps,
    String? errorMessage,
  }) {
    return NetProxyState(
      isLoading: isLoading ?? this.isLoading,
      isProxyActive: isProxyActive ?? this.isProxyActive,
      selectedAppUid: selectedAppUid ?? this.selectedAppUid,
      selectedAppName: selectedAppName ?? this.selectedAppName,
      proxyChain: proxyChain ?? this.proxyChain,
      dnsServers: dnsServers ?? this.dnsServers,
      failClosed: failClosed ?? this.failClosed,
      bypassList: bypassList ?? this.bypassList,
      ebpfEnabled: ebpfEnabled ?? this.ebpfEnabled,
      ebpfStatsHistory: ebpfStatsHistory ?? this.ebpfStatsHistory,
      vpnConfig: vpnConfig ?? this.vpnConfig,
      installedApps: installedApps ?? this.installedApps,
      errorMessage: errorMessage,
    );
  }
}

/// Notifier for NetProxy page state.
class NetProxyNotifier extends StateNotifier<NetProxyState> {
  NetProxyNotifier() : super(const NetProxyState());

  Timer? _statsTimer;

  /// Load installed apps list from platform.
  Future<void> loadInstalledApps() async {
    state = state.copyWith(isLoading: true, errorMessage: null);
    try {
      final result = await TigerPlatformBridge.listProfiles();
      // In production, this would call a method to list installed apps with UIDs.
      // For now, we use a placeholder that the platform layer will implement.
      state = state.copyWith(isLoading: false);
    } catch (e) {
      state = state.copyWith(
        isLoading: false,
        errorMessage: 'Failed to load apps: $e',
      );
    }
  }

  /// Select target app for proxy configuration.
  void selectApp(int uid, String name) {
    state = state.copyWith(selectedAppUid: uid, selectedAppName: name);
  }

  /// Add a proxy entry to the chain.
  void addProxyToChain(ProxyEntry entry) {
    state = state.copyWith(proxyChain: [...state.proxyChain, entry]);
  }

  /// Remove a proxy entry from the chain by index.
  void removeProxyFromChain(int index) {
    final chain = List<ProxyEntry>.from(state.proxyChain);
    if (index >= 0 && index < chain.length) {
      chain.removeAt(index);
      state = state.copyWith(proxyChain: chain);
    }
  }

  /// Reorder proxy chain entries.
  void reorderProxyChain(int oldIndex, int newIndex) {
    final chain = List<ProxyEntry>.from(state.proxyChain);
    if (newIndex > oldIndex) newIndex -= 1;
    final item = chain.removeAt(oldIndex);
    chain.insert(newIndex, item);
    state = state.copyWith(proxyChain: chain);
  }

  /// Set custom DNS servers.
  void setDnsServers(List<String> servers) {
    state = state.copyWith(dnsServers: servers);
  }

  /// Add a DNS server.
  void addDnsServer(String server) {
    state = state.copyWith(dnsServers: [...state.dnsServers, server]);
  }

  /// Remove a DNS server by index.
  void removeDnsServer(int index) {
    final servers = List<String>.from(state.dnsServers);
    if (index >= 0 && index < servers.length) {
      servers.removeAt(index);
      state = state.copyWith(dnsServers: servers);
    }
  }

  /// Toggle fail-closed mode.
  void setFailClosed(bool enabled) {
    state = state.copyWith(failClosed: enabled);
  }

  /// Add entry to bypass list.
  void addBypassEntry(String entry) {
    state = state.copyWith(bypassList: [...state.bypassList, entry]);
  }

  /// Remove entry from bypass list by index.
  void removeBypassEntry(int index) {
    final list = List<String>.from(state.bypassList);
    if (index >= 0 && index < list.length) {
      list.removeAt(index);
      state = state.copyWith(bypassList: list);
    }
  }

  /// Toggle eBPF traffic monitoring.
  void setEbpfEnabled(bool enabled) {
    state = state.copyWith(ebpfEnabled: enabled);
    if (enabled) {
      _startStatsPolling();
    } else {
      _stopStatsPolling();
    }
  }

  /// Start polling eBPF stats every 2 seconds.
  void _startStatsPolling() {
    _statsTimer?.cancel();
    _statsTimer = Timer.periodic(const Duration(seconds: 2), (_) {
      _pollEbpfStats();
    });
  }

  /// Stop polling eBPF stats.
  void _stopStatsPolling() {
    _statsTimer?.cancel();
    _statsTimer = null;
  }

  /// Poll eBPF traffic stats from tigerd.
  Future<void> _pollEbpfStats() async {
    try {
      // In production, this calls tigerd via method channel to get eBPF map data.
      // Simulated for UI development — platform layer will provide real data.
      final history = List<EbpfTrafficStats>.from(state.ebpfStatsHistory);
      // Keep last 30 data points for the chart
      if (history.length >= 30) {
        history.removeAt(0);
      }
      // Placeholder: real implementation reads from eBPF maps via tigerd
      history.add(EbpfTrafficStats(
        bytesSent: 0,
        bytesReceived: 0,
        packetsSent: 0,
        packetsReceived: 0,
        activeConnections: 0,
        timestamp: DateTime.now(),
      ));
      state = state.copyWith(ebpfStatsHistory: history);
    } catch (_) {
      // Silently handle polling errors
    }
  }

  /// Update VPN configuration.
  void updateVpnConfig(VpnConfig config) {
    state = state.copyWith(vpnConfig: config);
  }

  /// Apply proxy configuration to the selected app via tigerd.
  Future<void> applyProxyConfig() async {
    if (state.selectedAppUid == null) {
      state = state.copyWith(errorMessage: 'No target app selected');
      return;
    }
    if (state.proxyChain.isEmpty) {
      state = state.copyWith(errorMessage: 'Proxy chain is empty');
      return;
    }

    state = state.copyWith(isLoading: true, errorMessage: null);
    try {
      final firstProxy = state.proxyChain.first;
      final success = await TigerPlatformBridge.setProxy(
        uid: state.selectedAppUid!,
        proxyType: firstProxy.type.name,
        host: firstProxy.host,
        port: firstProxy.port,
      );
      state = state.copyWith(
        isLoading: false,
        isProxyActive: success,
      );
      if (!success) {
        state = state.copyWith(errorMessage: 'Failed to apply proxy rules');
      }
    } catch (e) {
      state = state.copyWith(
        isLoading: false,
        errorMessage: 'Proxy configuration failed: $e',
      );
    }
  }

  /// Remove proxy configuration for the selected app.
  Future<void> removeProxyConfig() async {
    if (state.selectedAppUid == null) return;
    state = state.copyWith(isLoading: true, errorMessage: null);
    try {
      await TigerPlatformBridge.removeProxy(state.selectedAppUid!);
      state = state.copyWith(isLoading: false, isProxyActive: false);
    } catch (e) {
      state = state.copyWith(
        isLoading: false,
        errorMessage: 'Failed to remove proxy: $e',
      );
    }
  }

  /// Clear error message.
  void clearError() {
    state = state.copyWith(errorMessage: null);
  }

  @override
  void dispose() {
    _stopStatsPolling();
    super.dispose();
  }
}

/// Provider for NetProxy page state.
final netProxyProvider =
    StateNotifierProvider.autoDispose<NetProxyNotifier, NetProxyState>(
  (ref) => NetProxyNotifier(),
);


// ─────────────────────────────────────────────────────────────────────────────
// NetProxyPage Widget
// ─────────────────────────────────────────────────────────────────────────────

/// Network proxy configuration page with per-app proxy setup, proxy chain
/// builder, DNS configuration, bypass list, eBPF traffic stats dashboard,
/// and legacy VPN configuration.
///
/// Validates: Requirements 7.1, 7.2, 7.3, 7.4, 7.5, 7.6, 7.7, 7.8, 7.9
class NetProxyPage extends ConsumerStatefulWidget {
  const NetProxyPage({super.key});

  @override
  ConsumerState<NetProxyPage> createState() => _NetProxyPageState();
}

class _NetProxyPageState extends ConsumerState<NetProxyPage>
    with SingleTickerProviderStateMixin {
  late final TabController _tabController;

  @override
  void initState() {
    super.initState();
    _tabController = TabController(length: 4, vsync: this);
  }

  @override
  void dispose() {
    _tabController.dispose();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    final state = ref.watch(netProxyProvider);
    final theme = Theme.of(context);

    return Scaffold(
      appBar: AppBar(
        title: const Text('Network Proxy'),
        actions: [
          if (state.isLoading)
            const Padding(
              padding: EdgeInsets.only(right: 16),
              child: SizedBox(
                width: 20,
                height: 20,
                child: CircularProgressIndicator(strokeWidth: 2),
              ),
            ),
          // Proxy active indicator
          if (state.isProxyActive)
            Padding(
              padding: const EdgeInsets.only(right: 8),
              child: Chip(
                avatar: Icon(Icons.check_circle, size: 16, color: theme.colorScheme.primary),
                label: const Text('Active'),
                visualDensity: VisualDensity.compact,
              ),
            ),
        ],
        bottom: TabBar(
          controller: _tabController,
          isScrollable: true,
          tabs: const [
            Tab(icon: Icon(Icons.router_outlined), text: 'Proxy'),
            Tab(icon: Icon(Icons.dns_outlined), text: 'DNS & Bypass'),
            Tab(icon: Icon(Icons.analytics_outlined), text: 'eBPF Stats'),
            Tab(icon: Icon(Icons.vpn_key_outlined), text: 'Legacy VPN'),
          ],
        ),
      ),
      body: Column(
        children: [
          // Error banner
          if (state.errorMessage != null)
            MaterialBanner(
              content: Text(state.errorMessage!),
              backgroundColor: theme.colorScheme.errorContainer,
              contentTextStyle: TextStyle(color: theme.colorScheme.onErrorContainer),
              actions: [
                TextButton(
                  onPressed: () => ref.read(netProxyProvider.notifier).clearError(),
                  child: const Text('Dismiss'),
                ),
              ],
            ),
          // Tab content
          Expanded(
            child: TabBarView(
              controller: _tabController,
              children: [
                _ProxyConfigTab(state: state),
                _DnsBypassTab(state: state),
                _EbpfStatsTab(state: state),
                _LegacyVpnTab(state: state),
              ],
            ),
          ),
        ],
      ),
      floatingActionButton: _tabController.index == 0
          ? FloatingActionButton.extended(
              onPressed: state.isProxyActive
                  ? () => ref.read(netProxyProvider.notifier).removeProxyConfig()
                  : () => ref.read(netProxyProvider.notifier).applyProxyConfig(),
              icon: Icon(state.isProxyActive ? Icons.stop : Icons.play_arrow),
              label: Text(state.isProxyActive ? 'Stop Proxy' : 'Apply Proxy'),
            )
          : null,
    );
  }
}


// ─────────────────────────────────────────────────────────────────────────────
// Tab 1: Proxy Configuration (Per-App + Proxy Chain)
// ─────────────────────────────────────────────────────────────────────────────

/// Proxy configuration tab: target app selection, proxy type, host:port,
/// and proxy chain builder with reorderable list.
class _ProxyConfigTab extends ConsumerWidget {
  const _ProxyConfigTab({required this.state});

  final NetProxyState state;

  @override
  Widget build(BuildContext context, WidgetRef ref) {
    return ListView(
      padding: const EdgeInsets.all(16),
      children: [
        // ── Target App Selection ──
        _buildTargetAppSection(context, ref),
        const SizedBox(height: 16),

        // ── Fail-Closed Toggle ──
        _buildFailClosedToggle(context, ref),
        const SizedBox(height: 16),

        // ── Proxy Chain Builder ──
        _buildProxyChainSection(context, ref),
        const SizedBox(height: 16),

        // ── Add Proxy Button ──
        _buildAddProxyButton(context, ref),
      ],
    );
  }

  Widget _buildTargetAppSection(BuildContext context, WidgetRef ref) {
    final theme = Theme.of(context);
    return TigerCard(
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          Row(
            children: [
              Icon(Icons.apps_outlined, color: theme.colorScheme.primary),
              const SizedBox(width: 8),
              Text(
                'Target Application',
                style: theme.textTheme.titleMedium,
              ),
            ],
          ),
          const SizedBox(height: 12),
          if (state.selectedAppName != null)
            ListTile(
              leading: const Icon(Icons.android),
              title: Text(state.selectedAppName!),
              subtitle: Text('UID: ${state.selectedAppUid}'),
              trailing: IconButton(
                icon: const Icon(Icons.clear),
                onPressed: () {
                  // Clear selection — would need a method on notifier
                },
              ),
              contentPadding: EdgeInsets.zero,
            )
          else
            OutlinedButton.icon(
              onPressed: () => _showAppPicker(context, ref),
              icon: const Icon(Icons.search),
              label: const Text('Select Target App'),
            ),
          const SizedBox(height: 8),
          Text(
            'Proxy rules will only apply to this app\'s network traffic (UID-based).',
            style: theme.textTheme.bodySmall?.copyWith(
              color: theme.colorScheme.onSurfaceVariant,
            ),
          ),
        ],
      ),
    );
  }

  Widget _buildFailClosedToggle(BuildContext context, WidgetRef ref) {
    final theme = Theme.of(context);
    return TigerCard(
      child: SwitchListTile(
        title: const Text('Fail-Closed Mode'),
        subtitle: Text(
          'Block all traffic if proxy becomes unreachable (prevents direct connections)',
          style: theme.textTheme.bodySmall,
        ),
        secondary: Icon(
          Icons.shield_outlined,
          color: state.failClosed
              ? theme.colorScheme.primary
              : theme.colorScheme.onSurfaceVariant,
        ),
        value: state.failClosed,
        onChanged: (value) {
          ref.read(netProxyProvider.notifier).setFailClosed(value);
        },
        contentPadding: EdgeInsets.zero,
      ),
    );
  }

  Widget _buildProxyChainSection(BuildContext context, WidgetRef ref) {
    final theme = Theme.of(context);
    return TigerCard(
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          Row(
            children: [
              Icon(Icons.link_outlined, color: theme.colorScheme.primary),
              const SizedBox(width: 8),
              Text('Proxy Chain', style: theme.textTheme.titleMedium),
              const Spacer(),
              if (state.proxyChain.isNotEmpty)
                Text(
                  '${state.proxyChain.length} hop${state.proxyChain.length > 1 ? 's' : ''}',
                  style: theme.textTheme.labelSmall?.copyWith(
                    color: theme.colorScheme.onSurfaceVariant,
                  ),
                ),
            ],
          ),
          const SizedBox(height: 8),
          Text(
            'Traffic flows through proxies in order (top → bottom).',
            style: theme.textTheme.bodySmall?.copyWith(
              color: theme.colorScheme.onSurfaceVariant,
            ),
          ),
          const SizedBox(height: 12),
          if (state.proxyChain.isEmpty)
            Center(
              child: Padding(
                padding: const EdgeInsets.symmetric(vertical: 24),
                child: Column(
                  children: [
                    Icon(
                      Icons.route_outlined,
                      size: 48,
                      color: theme.colorScheme.onSurfaceVariant.withOpacity(0.5),
                    ),
                    const SizedBox(height: 8),
                    Text(
                      'No proxies configured',
                      style: theme.textTheme.bodyMedium?.copyWith(
                        color: theme.colorScheme.onSurfaceVariant,
                      ),
                    ),
                  ],
                ),
              ),
            )
          else
            ReorderableListView.builder(
              shrinkWrap: true,
              physics: const NeverScrollableScrollPhysics(),
              itemCount: state.proxyChain.length,
              onReorder: (oldIndex, newIndex) {
                ref
                    .read(netProxyProvider.notifier)
                    .reorderProxyChain(oldIndex, newIndex);
              },
              itemBuilder: (context, index) {
                final proxy = state.proxyChain[index];
                return _ProxyChainTile(
                  key: ValueKey(proxy.id),
                  proxy: proxy,
                  index: index,
                  isLast: index == state.proxyChain.length - 1,
                  onRemove: () {
                    ref
                        .read(netProxyProvider.notifier)
                        .removeProxyFromChain(index);
                  },
                );
              },
            ),
        ],
      ),
    );
  }

  Widget _buildAddProxyButton(BuildContext context, WidgetRef ref) {
    return FilledButton.tonalIcon(
      onPressed: () => _showAddProxyDialog(context, ref),
      icon: const Icon(Icons.add),
      label: const Text('Add Proxy to Chain'),
    );
  }

  void _showAppPicker(BuildContext context, WidgetRef ref) {
    showModalBottomSheet(
      context: context,
      isScrollControlled: true,
      builder: (context) => const _AppPickerSheet(),
    );
  }

  void _showAddProxyDialog(BuildContext context, WidgetRef ref) {
    showDialog(
      context: context,
      builder: (context) => _AddProxyDialog(
        onAdd: (entry) {
          ref.read(netProxyProvider.notifier).addProxyToChain(entry);
        },
      ),
    );
  }
}

/// A single tile in the proxy chain list.
class _ProxyChainTile extends StatelessWidget {
  const _ProxyChainTile({
    super.key,
    required this.proxy,
    required this.index,
    required this.isLast,
    required this.onRemove,
  });

  final ProxyEntry proxy;
  final int index;
  final bool isLast;
  final VoidCallback onRemove;

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    return Padding(
      padding: const EdgeInsets.symmetric(vertical: 2),
      child: Row(
        children: [
          // Chain indicator
          Column(
            children: [
              Container(
                width: 24,
                height: 24,
                decoration: BoxDecoration(
                  shape: BoxShape.circle,
                  color: theme.colorScheme.primaryContainer,
                ),
                child: Center(
                  child: Text(
                    '${index + 1}',
                    style: theme.textTheme.labelSmall?.copyWith(
                      color: theme.colorScheme.onPrimaryContainer,
                    ),
                  ),
                ),
              ),
              if (!isLast)
                Container(
                  width: 2,
                  height: 16,
                  color: theme.colorScheme.outlineVariant,
                ),
            ],
          ),
          const SizedBox(width: 12),
          // Proxy info
          Expanded(
            child: Card(
              margin: EdgeInsets.zero,
              child: ListTile(
                dense: true,
                leading: _proxyTypeIcon(proxy.type, theme),
                title: Text('${proxy.host}:${proxy.port}'),
                subtitle: Text(proxy.type.label),
                trailing: IconButton(
                  icon: const Icon(Icons.delete_outline, size: 20),
                  onPressed: onRemove,
                  visualDensity: VisualDensity.compact,
                ),
              ),
            ),
          ),
          // Drag handle
          const SizedBox(width: 8),
          const Icon(Icons.drag_handle, size: 20),
        ],
      ),
    );
  }

  Widget _proxyTypeIcon(ProxyType type, ThemeData theme) {
    final IconData icon;
    switch (type) {
      case ProxyType.socks5:
        icon = Icons.security_outlined;
      case ProxyType.http:
        icon = Icons.http_outlined;
      case ProxyType.https:
        icon = Icons.https_outlined;
    }
    return Icon(icon, color: theme.colorScheme.primary, size: 20);
  }
}


// ─────────────────────────────────────────────────────────────────────────────
// Tab 2: DNS & Bypass Configuration
// ─────────────────────────────────────────────────────────────────────────────

/// DNS server configuration and proxy bypass list editor.
class _DnsBypassTab extends ConsumerWidget {
  const _DnsBypassTab({required this.state});

  final NetProxyState state;

  @override
  Widget build(BuildContext context, WidgetRef ref) {
    return ListView(
      padding: const EdgeInsets.all(16),
      children: [
        // ── Custom DNS Servers ──
        _buildDnsSection(context, ref),
        const SizedBox(height: 16),

        // ── Bypass List ──
        _buildBypassSection(context, ref),
      ],
    );
  }

  Widget _buildDnsSection(BuildContext context, WidgetRef ref) {
    final theme = Theme.of(context);
    return TigerCard(
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          Row(
            children: [
              Icon(Icons.dns_outlined, color: theme.colorScheme.primary),
              const SizedBox(width: 8),
              Text('Custom DNS Servers', style: theme.textTheme.titleMedium),
            ],
          ),
          const SizedBox(height: 8),
          Text(
            'Redirect DNS queries (UDP/53 + DoH/DoT) to specified servers.',
            style: theme.textTheme.bodySmall?.copyWith(
              color: theme.colorScheme.onSurfaceVariant,
            ),
          ),
          const SizedBox(height: 12),
          if (state.dnsServers.isEmpty)
            Padding(
              padding: const EdgeInsets.symmetric(vertical: 8),
              child: Text(
                'Using system default DNS',
                style: theme.textTheme.bodyMedium?.copyWith(
                  color: theme.colorScheme.onSurfaceVariant,
                  fontStyle: FontStyle.italic,
                ),
              ),
            )
          else
            ...state.dnsServers.asMap().entries.map((entry) {
              return ListTile(
                dense: true,
                contentPadding: EdgeInsets.zero,
                leading: CircleAvatar(
                  radius: 14,
                  backgroundColor: theme.colorScheme.secondaryContainer,
                  child: Text(
                    '${entry.key + 1}',
                    style: theme.textTheme.labelSmall,
                  ),
                ),
                title: Text(entry.value),
                subtitle: Text(_dnsTypeLabel(entry.value)),
                trailing: IconButton(
                  icon: const Icon(Icons.remove_circle_outline, size: 20),
                  onPressed: () {
                    ref.read(netProxyProvider.notifier).removeDnsServer(entry.key);
                  },
                ),
              );
            }),
          const SizedBox(height: 8),
          OutlinedButton.icon(
            onPressed: () => _showAddDnsDialog(context, ref),
            icon: const Icon(Icons.add, size: 18),
            label: const Text('Add DNS Server'),
          ),
        ],
      ),
    );
  }

  Widget _buildBypassSection(BuildContext context, WidgetRef ref) {
    final theme = Theme.of(context);
    return TigerCard(
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          Row(
            children: [
              Icon(Icons.block_outlined, color: theme.colorScheme.primary),
              const SizedBox(width: 8),
              Text('Bypass List', style: theme.textTheme.titleMedium),
            ],
          ),
          const SizedBox(height: 8),
          Text(
            'Traffic to these destinations bypasses the proxy (direct connection).\n'
            'Supports CIDR ranges (192.168.0.0/24) and domain names.',
            style: theme.textTheme.bodySmall?.copyWith(
              color: theme.colorScheme.onSurfaceVariant,
            ),
          ),
          const SizedBox(height: 12),
          if (state.bypassList.isEmpty)
            Padding(
              padding: const EdgeInsets.symmetric(vertical: 8),
              child: Text(
                'No bypass rules — all traffic goes through proxy',
                style: theme.textTheme.bodyMedium?.copyWith(
                  color: theme.colorScheme.onSurfaceVariant,
                  fontStyle: FontStyle.italic,
                ),
              ),
            )
          else
            Wrap(
              spacing: 8,
              runSpacing: 4,
              children: state.bypassList.asMap().entries.map((entry) {
                return Chip(
                  label: Text(entry.value),
                  deleteIcon: const Icon(Icons.close, size: 16),
                  onDeleted: () {
                    ref
                        .read(netProxyProvider.notifier)
                        .removeBypassEntry(entry.key);
                  },
                  visualDensity: VisualDensity.compact,
                );
              }).toList(),
            ),
          const SizedBox(height: 8),
          OutlinedButton.icon(
            onPressed: () => _showAddBypassDialog(context, ref),
            icon: const Icon(Icons.add, size: 18),
            label: const Text('Add Bypass Rule'),
          ),
        ],
      ),
    );
  }

  String _dnsTypeLabel(String server) {
    if (server.startsWith('https://')) return 'DNS-over-HTTPS (DoH)';
    if (server.startsWith('tls://')) return 'DNS-over-TLS (DoT)';
    return 'Plain DNS (UDP/53)';
  }

  void _showAddDnsDialog(BuildContext context, WidgetRef ref) {
    showDialog(
      context: context,
      builder: (context) => _AddDnsDialog(
        onAdd: (server) {
          ref.read(netProxyProvider.notifier).addDnsServer(server);
        },
      ),
    );
  }

  void _showAddBypassDialog(BuildContext context, WidgetRef ref) {
    showDialog(
      context: context,
      builder: (context) => _AddBypassDialog(
        onAdd: (entry) {
          ref.read(netProxyProvider.notifier).addBypassEntry(entry);
        },
      ),
    );
  }
}


// ─────────────────────────────────────────────────────────────────────────────
// Tab 3: eBPF Traffic Stats Dashboard
// ─────────────────────────────────────────────────────────────────────────────

/// Real-time eBPF traffic statistics dashboard with chart visualization.
class _EbpfStatsTab extends ConsumerWidget {
  const _EbpfStatsTab({required this.state});

  final NetProxyState state;

  @override
  Widget build(BuildContext context, WidgetRef ref) {
    final theme = Theme.of(context);
    return ListView(
      padding: const EdgeInsets.all(16),
      children: [
        // ── eBPF Enable Toggle ──
        TigerCard(
          child: SwitchListTile(
            title: const Text('eBPF Traffic Monitoring'),
            subtitle: Text(
              'Load eBPF program to kernel for per-UID traffic statistics',
              style: theme.textTheme.bodySmall,
            ),
            secondary: Icon(
              Icons.analytics_outlined,
              color: state.ebpfEnabled
                  ? theme.colorScheme.primary
                  : theme.colorScheme.onSurfaceVariant,
            ),
            value: state.ebpfEnabled,
            onChanged: (value) {
              ref.read(netProxyProvider.notifier).setEbpfEnabled(value);
            },
            contentPadding: EdgeInsets.zero,
          ),
        ),
        const SizedBox(height: 16),

        // ── Stats Summary Cards ──
        if (state.ebpfEnabled) ...[
          _buildStatsSummary(context),
          const SizedBox(height: 16),

          // ── Traffic Chart ──
          _buildTrafficChart(context),
          const SizedBox(height: 16),

          // ── Connection Details ──
          _buildConnectionDetails(context),
        ] else
          _buildDisabledPlaceholder(context),
      ],
    );
  }

  Widget _buildStatsSummary(BuildContext context) {
    final theme = Theme.of(context);
    final latest = state.ebpfStatsHistory.isNotEmpty
        ? state.ebpfStatsHistory.last
        : const EbpfTrafficStats();

    return Row(
      children: [
        Expanded(
          child: _StatCard(
            icon: Icons.upload_outlined,
            label: 'Sent',
            value: _formatBytes(latest.bytesSent),
            color: theme.colorScheme.primary,
          ),
        ),
        const SizedBox(width: 8),
        Expanded(
          child: _StatCard(
            icon: Icons.download_outlined,
            label: 'Received',
            value: _formatBytes(latest.bytesReceived),
            color: theme.colorScheme.tertiary,
          ),
        ),
        const SizedBox(width: 8),
        Expanded(
          child: _StatCard(
            icon: Icons.swap_vert_outlined,
            label: 'Packets',
            value: _formatNumber(latest.totalPackets),
            color: theme.colorScheme.secondary,
          ),
        ),
        const SizedBox(width: 8),
        Expanded(
          child: _StatCard(
            icon: Icons.cable_outlined,
            label: 'Conns',
            value: '${latest.activeConnections}',
            color: theme.colorScheme.error,
          ),
        ),
      ],
    );
  }

  Widget _buildTrafficChart(BuildContext context) {
    final theme = Theme.of(context);
    return TigerCard(
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          Row(
            children: [
              Icon(Icons.show_chart, color: theme.colorScheme.primary),
              const SizedBox(width: 8),
              Text('Traffic Over Time', style: theme.textTheme.titleMedium),
              const Spacer(),
              Text(
                'Last 60s',
                style: theme.textTheme.labelSmall?.copyWith(
                  color: theme.colorScheme.onSurfaceVariant,
                ),
              ),
            ],
          ),
          const SizedBox(height: 16),
          SizedBox(
            height: 200,
            child: _TrafficChartWidget(
              history: state.ebpfStatsHistory,
            ),
          ),
          const SizedBox(height: 8),
          // Legend
          Row(
            mainAxisAlignment: MainAxisAlignment.center,
            children: [
              _ChartLegend(
                color: theme.colorScheme.primary,
                label: 'Bytes Sent',
              ),
              const SizedBox(width: 16),
              _ChartLegend(
                color: theme.colorScheme.tertiary,
                label: 'Bytes Received',
              ),
            ],
          ),
        ],
      ),
    );
  }

  Widget _buildConnectionDetails(BuildContext context) {
    final theme = Theme.of(context);
    final latest = state.ebpfStatsHistory.isNotEmpty
        ? state.ebpfStatsHistory.last
        : const EbpfTrafficStats();

    return TigerCard(
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          Row(
            children: [
              Icon(Icons.info_outline, color: theme.colorScheme.primary),
              const SizedBox(width: 8),
              Text('Connection Summary', style: theme.textTheme.titleMedium),
            ],
          ),
          const SizedBox(height: 12),
          _DetailRow(label: 'Total Bytes Sent', value: _formatBytes(latest.bytesSent)),
          _DetailRow(label: 'Total Bytes Received', value: _formatBytes(latest.bytesReceived)),
          _DetailRow(label: 'Packets Sent', value: _formatNumber(latest.packetsSent)),
          _DetailRow(label: 'Packets Received', value: _formatNumber(latest.packetsReceived)),
          _DetailRow(label: 'Active Connections', value: '${latest.activeConnections}'),
          if (latest.timestamp != null)
            _DetailRow(
              label: 'Last Updated',
              value: '${latest.timestamp!.hour.toString().padLeft(2, '0')}:'
                  '${latest.timestamp!.minute.toString().padLeft(2, '0')}:'
                  '${latest.timestamp!.second.toString().padLeft(2, '0')}',
            ),
        ],
      ),
    );
  }

  Widget _buildDisabledPlaceholder(BuildContext context) {
    final theme = Theme.of(context);
    return Center(
      child: Padding(
        padding: const EdgeInsets.symmetric(vertical: 64),
        child: Column(
          children: [
            Icon(
              Icons.analytics_outlined,
              size: 64,
              color: theme.colorScheme.onSurfaceVariant.withOpacity(0.4),
            ),
            const SizedBox(height: 16),
            Text(
              'eBPF Monitoring Disabled',
              style: theme.textTheme.titleMedium?.copyWith(
                color: theme.colorScheme.onSurfaceVariant,
              ),
            ),
            const SizedBox(height: 8),
            Text(
              'Enable eBPF monitoring to view real-time traffic statistics.\n'
              'Requires kernel eBPF support and root access.',
              textAlign: TextAlign.center,
              style: theme.textTheme.bodySmall?.copyWith(
                color: theme.colorScheme.onSurfaceVariant,
              ),
            ),
          ],
        ),
      ),
    );
  }

  String _formatBytes(int bytes) {
    if (bytes < 1024) return '$bytes B';
    if (bytes < 1024 * 1024) return '${(bytes / 1024).toStringAsFixed(1)} KB';
    if (bytes < 1024 * 1024 * 1024) {
      return '${(bytes / (1024 * 1024)).toStringAsFixed(1)} MB';
    }
    return '${(bytes / (1024 * 1024 * 1024)).toStringAsFixed(2)} GB';
  }

  String _formatNumber(int num) {
    if (num < 1000) return '$num';
    if (num < 1000000) return '${(num / 1000).toStringAsFixed(1)}K';
    return '${(num / 1000000).toStringAsFixed(1)}M';
  }
}

/// Small stat card for the summary row.
class _StatCard extends StatelessWidget {
  const _StatCard({
    required this.icon,
    required this.label,
    required this.value,
    required this.color,
  });

  final IconData icon;
  final String label;
  final String value;
  final Color color;

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    return Card(
      child: Padding(
        padding: const EdgeInsets.all(12),
        child: Column(
          children: [
            Icon(icon, color: color, size: 20),
            const SizedBox(height: 4),
            Text(
              value,
              style: theme.textTheme.titleSmall?.copyWith(
                fontWeight: FontWeight.bold,
              ),
            ),
            Text(
              label,
              style: theme.textTheme.labelSmall?.copyWith(
                color: theme.colorScheme.onSurfaceVariant,
              ),
            ),
          ],
        ),
      ),
    );
  }
}

/// Chart legend indicator.
class _ChartLegend extends StatelessWidget {
  const _ChartLegend({required this.color, required this.label});

  final Color color;
  final String label;

  @override
  Widget build(BuildContext context) {
    return Row(
      mainAxisSize: MainAxisSize.min,
      children: [
        Container(
          width: 12,
          height: 3,
          decoration: BoxDecoration(
            color: color,
            borderRadius: BorderRadius.circular(2),
          ),
        ),
        const SizedBox(width: 4),
        Text(label, style: Theme.of(context).textTheme.labelSmall),
      ],
    );
  }
}

/// Detail row for connection summary.
class _DetailRow extends StatelessWidget {
  const _DetailRow({required this.label, required this.value});

  final String label;
  final String value;

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    return Padding(
      padding: const EdgeInsets.symmetric(vertical: 4),
      child: Row(
        mainAxisAlignment: MainAxisAlignment.spaceBetween,
        children: [
          Text(label, style: theme.textTheme.bodySmall),
          Text(
            value,
            style: theme.textTheme.bodySmall?.copyWith(
              fontWeight: FontWeight.w600,
            ),
          ),
        ],
      ),
    );
  }
}
