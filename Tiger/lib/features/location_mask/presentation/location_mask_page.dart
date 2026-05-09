import 'dart:async';
import 'dart:math' as math;

import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:flutter_map/flutter_map.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:latlong2/latlong.dart';

import '../../../core/platform/method_channel.dart';
import '../../../shared/widgets/tiger_card.dart';

// ─────────────────────────────────────────────────────────────────────────────
// State Models
// ─────────────────────────────────────────────────────────────────────────────

/// A recorded waypoint in a movement path.
class PathWaypoint {
  const PathWaypoint({
    required this.position,
    required this.timestamp,
    this.speed = 0.0,
    this.bearing = 0.0,
  });

  final LatLng position;
  final DateTime timestamp;
  final double speed;
  final double bearing;

  Map<String, dynamic> toJson() => {
        'lat': position.latitude,
        'lng': position.longitude,
        'timestamp': timestamp.millisecondsSinceEpoch,
        'speed': speed,
        'bearing': bearing,
      };

  factory PathWaypoint.fromJson(Map<String, dynamic> json) => PathWaypoint(
        position: LatLng(
          (json['lat'] as num).toDouble(),
          (json['lng'] as num).toDouble(),
        ),
        timestamp:
            DateTime.fromMillisecondsSinceEpoch(json['timestamp'] as int),
        speed: (json['speed'] as num?)?.toDouble() ?? 0.0,
        bearing: (json['bearing'] as num?)?.toDouble() ?? 0.0,
      );
}

/// Geofence configuration for the spoofed location.
class GeofenceConfig {
  const GeofenceConfig({
    this.enabled = false,
    this.center,
    this.radiusMeters = 100.0,
    this.randomizeWithin = false,
  });

  /// Whether geofence is active.
  final bool enabled;

  /// Center of the geofence (null = use current spoofed location).
  final LatLng? center;

  /// Radius in meters.
  final double radiusMeters;

  /// Whether to randomize position within the geofence radius.
  final bool randomizeWithin;

  GeofenceConfig copyWith({
    bool? enabled,
    LatLng? center,
    double? radiusMeters,
    bool? randomizeWithin,
  }) {
    return GeofenceConfig(
      enabled: enabled ?? this.enabled,
      center: center ?? this.center,
      radiusMeters: radiusMeters ?? this.radiusMeters,
      randomizeWithin: randomizeWithin ?? this.randomizeWithin,
    );
  }
}

/// Represents the current spoofed location state.
class LocationState {
  const LocationState({
    this.latitude = 39.9042,
    this.longitude = 116.4074,
    this.altitude = 50.0,
    this.speed = 0.0,
    this.bearing = 0.0,
    this.accuracy = 3.0,
    this.isActive = false,
    this.gpxRoute,
    this.gpxRoutePoints = const [],
    this.routeSpeed = 1.0,
    this.isPlayingRoute = false,
    this.joystickEnabled = false,
    this.floatingWindowEnabled = false,
    this.consistencyStatus = ConsistencyStatus.unknown,
    this.nmeaSimulationEnabled = false,
    this.nmeaSentenceTypes = const ['GGA', 'RMC', 'GSV'],
    this.isRecordingPath = false,
    this.recordedPath = const [],
    this.savedPaths = const [],
    this.isPlayingRecordedPath = false,
    this.currentPlaybackPathName,
    this.geofence = const GeofenceConfig(),
  });

  final double latitude;
  final double longitude;
  final double altitude;
  final double speed;
  final double bearing;
  final double accuracy;
  final bool isActive;
  final String? gpxRoute;
  final List<LatLng> gpxRoutePoints;
  final double routeSpeed;
  final bool isPlayingRoute;
  final bool joystickEnabled;
  final bool floatingWindowEnabled;
  final ConsistencyStatus consistencyStatus;

  // NMEA simulation
  final bool nmeaSimulationEnabled;
  final List<String> nmeaSentenceTypes;

  // Path recording/playback
  final bool isRecordingPath;
  final List<PathWaypoint> recordedPath;
  final List<String> savedPaths;
  final bool isPlayingRecordedPath;
  final String? currentPlaybackPathName;

  // Geofence
  final GeofenceConfig geofence;

  LocationState copyWith({
    double? latitude,
    double? longitude,
    double? altitude,
    double? speed,
    double? bearing,
    double? accuracy,
    bool? isActive,
    String? gpxRoute,
    List<LatLng>? gpxRoutePoints,
    double? routeSpeed,
    bool? isPlayingRoute,
    bool? joystickEnabled,
    bool? floatingWindowEnabled,
    ConsistencyStatus? consistencyStatus,
    bool? nmeaSimulationEnabled,
    List<String>? nmeaSentenceTypes,
    bool? isRecordingPath,
    List<PathWaypoint>? recordedPath,
    List<String>? savedPaths,
    bool? isPlayingRecordedPath,
    String? currentPlaybackPathName,
    GeofenceConfig? geofence,
  }) {
    return LocationState(
      latitude: latitude ?? this.latitude,
      longitude: longitude ?? this.longitude,
      altitude: altitude ?? this.altitude,
      speed: speed ?? this.speed,
      bearing: bearing ?? this.bearing,
      accuracy: accuracy ?? this.accuracy,
      isActive: isActive ?? this.isActive,
      gpxRoute: gpxRoute ?? this.gpxRoute,
      gpxRoutePoints: gpxRoutePoints ?? this.gpxRoutePoints,
      routeSpeed: routeSpeed ?? this.routeSpeed,
      isPlayingRoute: isPlayingRoute ?? this.isPlayingRoute,
      joystickEnabled: joystickEnabled ?? this.joystickEnabled,
      floatingWindowEnabled:
          floatingWindowEnabled ?? this.floatingWindowEnabled,
      consistencyStatus: consistencyStatus ?? this.consistencyStatus,
      nmeaSimulationEnabled:
          nmeaSimulationEnabled ?? this.nmeaSimulationEnabled,
      nmeaSentenceTypes: nmeaSentenceTypes ?? this.nmeaSentenceTypes,
      isRecordingPath: isRecordingPath ?? this.isRecordingPath,
      recordedPath: recordedPath ?? this.recordedPath,
      savedPaths: savedPaths ?? this.savedPaths,
      isPlayingRecordedPath:
          isPlayingRecordedPath ?? this.isPlayingRecordedPath,
      currentPlaybackPathName:
          currentPlaybackPathName ?? this.currentPlaybackPathName,
      geofence: geofence ?? this.geofence,
    );
  }
}

/// GPS/Cell/WiFi/NMEA consistency status.
enum ConsistencyStatus {
  /// All sources within 50m — consistent.
  consistent,

  /// One or more sources diverge beyond 50m.
  inconsistent,

  /// Status not yet determined.
  unknown,
}

// ─────────────────────────────────────────────────────────────────────────────
// Providers
// ─────────────────────────────────────────────────────────────────────────────

/// Riverpod provider for location mask state.
final locationStateProvider =
    StateNotifierProvider<LocationStateNotifier, LocationState>((ref) {
  return LocationStateNotifier();
});

class LocationStateNotifier extends StateNotifier<LocationState> {
  LocationStateNotifier() : super(const LocationState());

  void setCoordinates(double lat, double lng) {
    state = state.copyWith(latitude: lat, longitude: lng);
  }

  void setAltitude(double altitude) {
    state = state.copyWith(altitude: altitude);
  }

  void setSpeed(double speed) {
    state = state.copyWith(speed: speed);
  }

  void setBearing(double bearing) {
    state = state.copyWith(bearing: bearing);
  }

  void setAccuracy(double accuracy) {
    state = state.copyWith(accuracy: accuracy);
  }

  void setActive(bool active) {
    state = state.copyWith(isActive: active);
  }

  void setGpxRoute(String? routeName, List<LatLng> points) {
    state = state.copyWith(gpxRoute: routeName, gpxRoutePoints: points);
  }

  void setRouteSpeed(double speed) {
    state = state.copyWith(routeSpeed: speed);
  }

  void setPlayingRoute(bool playing) {
    state = state.copyWith(isPlayingRoute: playing);
  }

  void setJoystickEnabled(bool enabled) {
    state = state.copyWith(joystickEnabled: enabled);
  }

  void setFloatingWindowEnabled(bool enabled) {
    state = state.copyWith(floatingWindowEnabled: enabled);
  }

  void setConsistencyStatus(ConsistencyStatus status) {
    state = state.copyWith(consistencyStatus: status);
  }

  // NMEA simulation
  void setNmeaSimulationEnabled(bool enabled) {
    state = state.copyWith(nmeaSimulationEnabled: enabled);
  }

  void setNmeaSentenceTypes(List<String> types) {
    state = state.copyWith(nmeaSentenceTypes: types);
  }

  // Path recording
  void startRecordingPath() {
    state = state.copyWith(
      isRecordingPath: true,
      recordedPath: [],
    );
  }

  void addPathWaypoint(PathWaypoint waypoint) {
    state = state.copyWith(
      recordedPath: [...state.recordedPath, waypoint],
    );
  }

  void stopRecordingPath() {
    state = state.copyWith(isRecordingPath: false);
  }

  void clearRecordedPath() {
    state = state.copyWith(recordedPath: []);
  }

  void setSavedPaths(List<String> paths) {
    state = state.copyWith(savedPaths: paths);
  }

  void setPlayingRecordedPath(bool playing, {String? pathName}) {
    state = state.copyWith(
      isPlayingRecordedPath: playing,
      currentPlaybackPathName: pathName,
    );
  }

  // Geofence
  void setGeofence(GeofenceConfig geofence) {
    state = state.copyWith(geofence: geofence);
  }

  void setGeofenceEnabled(bool enabled) {
    state = state.copyWith(
      geofence: state.geofence.copyWith(enabled: enabled),
    );
  }

  void setGeofenceRadius(double radius) {
    state = state.copyWith(
      geofence: state.geofence.copyWith(radiusMeters: radius),
    );
  }

  void setGeofenceCenter(LatLng center) {
    state = state.copyWith(
      geofence: state.geofence.copyWith(center: center),
    );
  }

  void setGeofenceRandomize(bool randomize) {
    state = state.copyWith(
      geofence: state.geofence.copyWith(randomizeWithin: randomize),
    );
  }

  /// Apply joystick movement delta to current position.
  void applyJoystickDelta(double dx, double dy, double speedMultiplier) {
    const baseStep = 0.0001;
    final step = baseStep * speedMultiplier;

    final newLat = (state.latitude + dy * step).clamp(-90.0, 90.0);
    final newLng = (state.longitude + dx * step).clamp(-180.0, 180.0);

    double bearing = 0.0;
    if (dx != 0 || dy != 0) {
      bearing = (math.atan2(dx, dy) * 180 / math.pi) % 360;
    }

    final magnitude = math.sqrt(dx * dx + dy * dy).clamp(0.0, 1.0);
    final speed = magnitude * speedMultiplier * 5.0;

    state = state.copyWith(
      latitude: newLat,
      longitude: newLng,
      bearing: bearing,
      speed: speed,
    );
  }
}

// ─────────────────────────────────────────────────────────────────────────────
// LocationMaskPage — Main Page Widget
// ─────────────────────────────────────────────────────────────────────────────

/// Location spoofing page with map picker, NMEA simulation, path recording,
/// GPX import, joystick, and geofence configuration.
///
/// Validates: Requirements 14.4, 14.9, 14.10
class LocationMaskPage extends ConsumerStatefulWidget {
  const LocationMaskPage({super.key});

  @override
  ConsumerState<LocationMaskPage> createState() => _LocationMaskPageState();
}

class _LocationMaskPageState extends ConsumerState<LocationMaskPage>
    with SingleTickerProviderStateMixin {
  late final MapController _mapController;
  late final TabController _tabController;

  // Coordinate input controllers
  final _latController = TextEditingController();
  final _lngController = TextEditingController();
  final _altController = TextEditingController();
  final _speedController = TextEditingController();
  final _bearingController = TextEditingController();
  final _accuracyController = TextEditingController();

  // Geofence radius controller
  final _geofenceRadiusController = TextEditingController();

  // Joystick state
  Timer? _joystickTimer;
  double _joystickDx = 0.0;
  double _joystickDy = 0.0;
  double _joystickSpeedMultiplier = 1.0;

  // Path recording timer
  Timer? _pathRecordingTimer;

  @override
  void initState() {
    super.initState();
    _mapController = MapController();
    _tabController = TabController(length: 4, vsync: this);
    _syncControllersFromState();
    _loadSavedPaths();
  }

  @override
  void dispose() {
    _tabController.dispose();
    _mapController.dispose();
    _latController.dispose();
    _lngController.dispose();
    _altController.dispose();
    _speedController.dispose();
    _bearingController.dispose();
    _accuracyController.dispose();
    _geofenceRadiusController.dispose();
    _joystickTimer?.cancel();
    _pathRecordingTimer?.cancel();
    super.dispose();
  }

  void _syncControllersFromState() {
    final state = ref.read(locationStateProvider);
    _latController.text = state.latitude.toStringAsFixed(6);
    _lngController.text = state.longitude.toStringAsFixed(6);
    _altController.text = state.altitude.toStringAsFixed(1);
    _speedController.text = state.speed.toStringAsFixed(1);
    _bearingController.text = state.bearing.toStringAsFixed(1);
    _accuracyController.text = state.accuracy.toStringAsFixed(1);
    _geofenceRadiusController.text =
        state.geofence.radiusMeters.toStringAsFixed(0);
  }

  Future<void> _loadSavedPaths() async {
    try {
      const channel = MethodChannel('com.tiger.mask/platform');
      final result =
          await channel.invokeMethod<List>('listRecordedPaths') ?? [];
      final paths = result.cast<String>();
      ref.read(locationStateProvider.notifier).setSavedPaths(paths);
    } on PlatformException {
      // Ignore — platform may not support this yet
    }
  }

  @override
  Widget build(BuildContext context) {
    final locationState = ref.watch(locationStateProvider);
    final theme = Theme.of(context);
    final colorScheme = theme.colorScheme;

    return Scaffold(
      appBar: AppBar(
        title: const Text('位置伪装'),
        actions: [
          // Floating window toggle
          IconButton(
            icon: Icon(
              locationState.floatingWindowEnabled
                  ? Icons.picture_in_picture_alt
                  : Icons.picture_in_picture_alt_outlined,
              color: locationState.floatingWindowEnabled
                  ? colorScheme.primary
                  : null,
            ),
            tooltip: '浮动窗口',
            onPressed: _toggleFloatingWindow,
          ),
          // Consistency indicator
          _ConsistencyIndicator(status: locationState.consistencyStatus),
          const SizedBox(width: 8),
        ],
        bottom: TabBar(
          controller: _tabController,
          tabs: const [
            Tab(icon: Icon(Icons.map), text: '地图'),
            Tab(icon: Icon(Icons.route), text: '路径'),
            Tab(icon: Icon(Icons.gamepad), text: '摇杆'),
            Tab(icon: Icon(Icons.settings), text: '高级'),
          ],
        ),
      ),
      body: TabBarView(
        controller: _tabController,
        children: [
          _buildMapTab(locationState, colorScheme),
          _buildPathTab(locationState, colorScheme),
          _buildJoystickTab(locationState, colorScheme),
          _buildAdvancedTab(locationState, colorScheme),
        ],
      ),
      floatingActionButton: FloatingActionButton.extended(
        onPressed: () => _applyLocation(locationState),
        icon: Icon(locationState.isActive ? Icons.stop : Icons.play_arrow),
        label: Text(locationState.isActive ? '停止伪装' : '开始伪装'),
        backgroundColor: locationState.isActive
            ? colorScheme.error
            : colorScheme.primaryContainer,
        foregroundColor: locationState.isActive
            ? colorScheme.onError
            : colorScheme.onPrimaryContainer,
      ),
    );
  }

  // ───────────────────────────────────────────────────────────────────────────
  // Map Tab — Location picker + coordinate entry
  // ───────────────────────────────────────────────────────────────────────────

  Widget _buildMapTab(LocationState locationState, ColorScheme colorScheme) {
    final currentLatLng =
        LatLng(locationState.latitude, locationState.longitude);

    return Column(
      children: [
        // Map widget — tap to set location
        Expanded(
          flex: 3,
          child: Stack(
            children: [
              FlutterMap(
                mapController: _mapController,
                options: MapOptions(
                  initialCenter: currentLatLng,
                  initialZoom: 14.0,
                  onTap: (tapPosition, latLng) {
                    _onMapTap(latLng);
                  },
                ),
                children: [
                  TileLayer(
                    urlTemplate:
                        'https://tile.openstreetmap.org/{z}/{x}/{y}.png',
                    userAgentPackageName: 'com.tiger.mask',
                  ),
                  // Geofence circle overlay
                  if (locationState.geofence.enabled)
                    CircleLayer(
                      circles: [
                        CircleMarker(
                          point: locationState.geofence.center ?? currentLatLng,
                          radius: locationState.geofence.radiusMeters,
                          useRadiusInMeter: true,
                          color: colorScheme.tertiary.withOpacity(0.15),
                          borderColor: colorScheme.tertiary.withOpacity(0.6),
                          borderStrokeWidth: 2.0,
                        ),
                      ],
                    ),
                  // Current location marker
                  MarkerLayer(
                    markers: [
                      Marker(
                        point: currentLatLng,
                        width: 40,
                        height: 40,
                        child: _LocationMarker(
                          bearing: locationState.bearing,
                          isActive: locationState.isActive,
                        ),
                      ),
                    ],
                  ),
                  // GPX route polyline overlay (if loaded)
                  if (locationState.gpxRoutePoints.isNotEmpty)
                    PolylineLayer(
                      polylines: [
                        Polyline(
                          points: locationState.gpxRoutePoints,
                          color: colorScheme.tertiary.withOpacity(0.7),
                          strokeWidth: 4.0,
                        ),
                      ],
                    ),
                  // Recorded path polyline overlay
                  if (locationState.recordedPath.isNotEmpty)
                    PolylineLayer(
                      polylines: [
                        Polyline(
                          points: locationState.recordedPath
                              .map((wp) => wp.position)
                              .toList(),
                          color: colorScheme.error.withOpacity(0.7),
                          strokeWidth: 3.0,
                          isDotted: true,
                        ),
                      ],
                    ),
                ],
              ),
              // Recenter button
              Positioned(
                right: 16,
                bottom: 16,
                child: FloatingActionButton.small(
                  heroTag: 'recenter',
                  onPressed: () {
                    _mapController.move(
                        currentLatLng, _mapController.camera.zoom);
                  },
                  child: const Icon(Icons.my_location),
                ),
              ),
              // Recording indicator
              if (locationState.isRecordingPath)
                Positioned(
                  left: 16,
                  top: 16,
                  child: Container(
                    padding:
                        const EdgeInsets.symmetric(horizontal: 12, vertical: 6),
                    decoration: BoxDecoration(
                      color: colorScheme.error,
                      borderRadius: BorderRadius.circular(16),
                    ),
                    child: Row(
                      mainAxisSize: MainAxisSize.min,
                      children: [
                        Container(
                          width: 8,
                          height: 8,
                          decoration: const BoxDecoration(
                            shape: BoxShape.circle,
                            color: Colors.white,
                          ),
                        ),
                        const SizedBox(width: 6),
                        Text(
                          '录制中 (${locationState.recordedPath.length} 点)',
                          style: TextStyle(
                            color: colorScheme.onError,
                            fontSize: 12,
                            fontWeight: FontWeight.bold,
                          ),
                        ),
                      ],
                    ),
                  ),
                ),
            ],
          ),
        ),
        // Coordinate input fields
        Expanded(
          flex: 2,
          child: SingleChildScrollView(
            padding: const EdgeInsets.all(12),
            child: _buildCoordinateInputs(colorScheme),
          ),
        ),
      ],
    );
  }

  Widget _buildCoordinateInputs(ColorScheme colorScheme) {
    return Column(
      crossAxisAlignment: CrossAxisAlignment.start,
      children: [
        // Lat / Lng row
        Row(
          children: [
            Expanded(
              child: _CoordinateField(
                controller: _latController,
                label: '纬度 (Lat)',
                icon: Icons.north,
                min: -90.0,
                max: 90.0,
                onChanged: (val) {
                  final v = double.tryParse(val);
                  if (v != null && v >= -90 && v <= 90) {
                    ref.read(locationStateProvider.notifier).setCoordinates(
                          v,
                          ref.read(locationStateProvider).longitude,
                        );
                  }
                },
                validator: (val) {
                  if (val == null || val.isEmpty) return null;
                  final v = double.tryParse(val);
                  if (v == null) return '无效数字';
                  if (v < -90 || v > 90) return '范围: -90 ~ 90';
                  return null;
                },
              ),
            ),
            const SizedBox(width: 8),
            Expanded(
              child: _CoordinateField(
                controller: _lngController,
                label: '经度 (Lng)',
                icon: Icons.east,
                min: -180.0,
                max: 180.0,
                onChanged: (val) {
                  final v = double.tryParse(val);
                  if (v != null && v >= -180 && v <= 180) {
                    ref.read(locationStateProvider.notifier).setCoordinates(
                          ref.read(locationStateProvider).latitude,
                          v,
                        );
                  }
                },
                validator: (val) {
                  if (val == null || val.isEmpty) return null;
                  final v = double.tryParse(val);
                  if (v == null) return '无效数字';
                  if (v < -180 || v > 180) return '范围: -180 ~ 180';
                  return null;
                },
              ),
            ),
          ],
        ),
        const SizedBox(height: 8),
        // Altitude / Speed row
        Row(
          children: [
            Expanded(
              child: _CoordinateField(
                controller: _altController,
                label: '海拔 (m)',
                icon: Icons.terrain,
                onChanged: (val) {
                  final v = double.tryParse(val);
                  if (v != null) {
                    ref.read(locationStateProvider.notifier).setAltitude(v);
                  }
                },
              ),
            ),
            const SizedBox(width: 8),
            Expanded(
              child: _CoordinateField(
                controller: _speedController,
                label: '速度 (m/s)',
                icon: Icons.speed,
                onChanged: (val) {
                  final v = double.tryParse(val);
                  if (v != null && v >= 0) {
                    ref.read(locationStateProvider.notifier).setSpeed(v);
                  }
                },
              ),
            ),
          ],
        ),
        const SizedBox(height: 8),
        // Bearing / Accuracy row
        Row(
          children: [
            Expanded(
              child: _CoordinateField(
                controller: _bearingController,
                label: '方位角 (°)',
                icon: Icons.explore,
                onChanged: (val) {
                  final v = double.tryParse(val);
                  if (v != null && v >= 0 && v <= 360) {
                    ref.read(locationStateProvider.notifier).setBearing(v);
                  }
                },
              ),
            ),
            const SizedBox(width: 8),
            Expanded(
              child: _CoordinateField(
                controller: _accuracyController,
                label: '精度 (m)',
                icon: Icons.adjust,
                onChanged: (val) {
                  final v = double.tryParse(val);
                  if (v != null && v > 0) {
                    ref.read(locationStateProvider.notifier).setAccuracy(v);
                  }
                },
              ),
            ),
          ],
        ),
      ],
    );
  }


  // ───────────────────────────────────────────────────────────────────────────
  // Path Tab — GPX import + path recording/playback
  // ───────────────────────────────────────────────────────────────────────────

  Widget _buildPathTab(LocationState locationState, ColorScheme colorScheme) {
    return SingleChildScrollView(
      padding: const EdgeInsets.all(12),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.stretch,
        children: [
          // ── Path Recording Section ──
          TigerCard(
            child: Column(
              crossAxisAlignment: CrossAxisAlignment.start,
              children: [
                Row(
                  children: [
                    Icon(Icons.fiber_manual_record,
                        color: locationState.isRecordingPath
                            ? colorScheme.error
                            : colorScheme.outline,
                        size: 20),
                    const SizedBox(width: 8),
                    Text(
                      '路径录制',
                      style: Theme.of(context).textTheme.titleMedium,
                    ),
                    const Spacer(),
                    if (locationState.isRecordingPath)
                      Text(
                        '${locationState.recordedPath.length} 点',
                        style: Theme.of(context).textTheme.bodySmall?.copyWith(
                              color: colorScheme.error,
                              fontWeight: FontWeight.bold,
                            ),
                      ),
                  ],
                ),
                const SizedBox(height: 8),
                Text(
                  '录制移动路径，之后可回放模拟真实运动轨迹。',
                  style: Theme.of(context).textTheme.bodySmall?.copyWith(
                        color: colorScheme.onSurfaceVariant,
                      ),
                ),
                const SizedBox(height: 12),
                Row(
                  children: [
                    Expanded(
                      child: locationState.isRecordingPath
                          ? FilledButton.tonalIcon(
                              onPressed: _stopRecordingPath,
                              icon: const Icon(Icons.stop),
                              label: const Text('停止录制'),
                            )
                          : FilledButton.icon(
                              onPressed: _startRecordingPath,
                              icon: const Icon(Icons.fiber_manual_record),
                              label: const Text('开始录制'),
                            ),
                    ),
                    const SizedBox(width: 8),
                    if (locationState.recordedPath.isNotEmpty &&
                        !locationState.isRecordingPath) ...[
                      IconButton.filled(
                        onPressed: _saveRecordedPath,
                        icon: const Icon(Icons.save),
                        tooltip: '保存路径',
                      ),
                      const SizedBox(width: 4),
                      IconButton.outlined(
                        onPressed: () {
                          ref
                              .read(locationStateProvider.notifier)
                              .clearRecordedPath();
                        },
                        icon: const Icon(Icons.delete_outline),
                        tooltip: '清除录制',
                      ),
                    ],
                  ],
                ),
              ],
            ),
          ),
          const SizedBox(height: 12),

          // ── Saved Paths Section ──
          TigerCard(
            child: Column(
              crossAxisAlignment: CrossAxisAlignment.start,
              children: [
                Row(
                  children: [
                    Icon(Icons.folder_open, color: colorScheme.primary),
                    const SizedBox(width: 8),
                    Text(
                      '已保存路径',
                      style: Theme.of(context).textTheme.titleMedium,
                    ),
                  ],
                ),
                const SizedBox(height: 8),
                if (locationState.savedPaths.isEmpty)
                  Padding(
                    padding: const EdgeInsets.symmetric(vertical: 16),
                    child: Center(
                      child: Text(
                        '暂无保存的路径',
                        style: Theme.of(context).textTheme.bodySmall?.copyWith(
                              color: colorScheme.onSurfaceVariant,
                            ),
                      ),
                    ),
                  )
                else
                  ...locationState.savedPaths.map((pathName) {
                    final isPlaying =
                        locationState.isPlayingRecordedPath &&
                            locationState.currentPlaybackPathName == pathName;
                    return ListTile(
                      dense: true,
                      contentPadding: EdgeInsets.zero,
                      leading: Icon(
                        isPlaying ? Icons.play_circle : Icons.route,
                        color: isPlaying
                            ? colorScheme.primary
                            : colorScheme.outline,
                      ),
                      title: Text(pathName),
                      trailing: Row(
                        mainAxisSize: MainAxisSize.min,
                        children: [
                          IconButton(
                            icon: Icon(
                              isPlaying ? Icons.stop : Icons.play_arrow,
                              color: isPlaying ? colorScheme.error : null,
                            ),
                            onPressed: () =>
                                _togglePathPlayback(pathName, isPlaying),
                            tooltip: isPlaying ? '停止回放' : '开始回放',
                          ),
                          IconButton(
                            icon: const Icon(Icons.delete_outline, size: 20),
                            onPressed: () => _deleteSavedPath(pathName),
                            tooltip: '删除',
                          ),
                        ],
                      ),
                    );
                  }),
              ],
            ),
          ),
          const SizedBox(height: 12),

          // ── GPX Import Section ──
          TigerCard(
            child: Column(
              crossAxisAlignment: CrossAxisAlignment.start,
              children: [
                Row(
                  children: [
                    Icon(Icons.file_upload, color: colorScheme.primary),
                    const SizedBox(width: 8),
                    Text(
                      'GPX 路径导入',
                      style: Theme.of(context).textTheme.titleMedium,
                    ),
                  ],
                ),
                const SizedBox(height: 8),
                if (locationState.gpxRoute != null) ...[
                  Row(
                    children: [
                      Icon(Icons.check_circle,
                          color: colorScheme.primary, size: 16),
                      const SizedBox(width: 6),
                      Expanded(
                        child: Text(
                          locationState.gpxRoute!,
                          style: Theme.of(context).textTheme.bodySmall,
                          overflow: TextOverflow.ellipsis,
                        ),
                      ),
                      Text(
                        '${locationState.gpxRoutePoints.length} 点',
                        style: Theme.of(context).textTheme.labelSmall,
                      ),
                    ],
                  ),
                  const SizedBox(height: 8),
                ],
                FilledButton.tonalIcon(
                  onPressed: _importGpxFile,
                  icon: const Icon(Icons.file_upload),
                  label: const Text('导入 GPX 文件'),
                ),
                const SizedBox(height: 12),
                // Speed multiplier slider
                Row(
                  mainAxisAlignment: MainAxisAlignment.spaceBetween,
                  children: [
                    Text(
                      '播放速度',
                      style: Theme.of(context).textTheme.titleSmall,
                    ),
                    Text(
                      '${locationState.routeSpeed.toStringAsFixed(1)}x',
                      style: Theme.of(context).textTheme.bodyMedium?.copyWith(
                            color: colorScheme.primary,
                            fontWeight: FontWeight.bold,
                          ),
                    ),
                  ],
                ),
                Slider(
                  value: locationState.routeSpeed,
                  min: 0.1,
                  max: 10.0,
                  divisions: 99,
                  label: '${locationState.routeSpeed.toStringAsFixed(1)}x',
                  onChanged: (value) {
                    ref
                        .read(locationStateProvider.notifier)
                        .setRouteSpeed(value);
                  },
                ),
                // Speed presets
                Wrap(
                  spacing: 8,
                  children: [
                    _SpeedPresetChip(
                      label: '步行',
                      speed: 1.0,
                      currentSpeed: locationState.routeSpeed,
                      onTap: () => ref
                          .read(locationStateProvider.notifier)
                          .setRouteSpeed(1.0),
                    ),
                    _SpeedPresetChip(
                      label: '骑行',
                      speed: 3.0,
                      currentSpeed: locationState.routeSpeed,
                      onTap: () => ref
                          .read(locationStateProvider.notifier)
                          .setRouteSpeed(3.0),
                    ),
                    _SpeedPresetChip(
                      label: '驾车',
                      speed: 5.0,
                      currentSpeed: locationState.routeSpeed,
                      onTap: () => ref
                          .read(locationStateProvider.notifier)
                          .setRouteSpeed(5.0),
                    ),
                    _SpeedPresetChip(
                      label: '高速',
                      speed: 10.0,
                      currentSpeed: locationState.routeSpeed,
                      onTap: () => ref
                          .read(locationStateProvider.notifier)
                          .setRouteSpeed(10.0),
                    ),
                  ],
                ),
                const SizedBox(height: 12),
                // Playback controls
                if (locationState.gpxRoutePoints.isNotEmpty)
                  Row(
                    children: [
                      Expanded(
                        child: FilledButton.icon(
                          onPressed: () =>
                              _toggleRoutePlayback(locationState),
                          icon: Icon(locationState.isPlayingRoute
                              ? Icons.stop
                              : Icons.play_arrow),
                          label: Text(locationState.isPlayingRoute
                              ? '停止回放'
                              : '开始回放'),
                        ),
                      ),
                    ],
                  ),
              ],
            ),
          ),
        ],
      ),
    );
  }


  // ───────────────────────────────────────────────────────────────────────────
  // Joystick Tab
  // ───────────────────────────────────────────────────────────────────────────

  Widget _buildJoystickTab(
      LocationState locationState, ColorScheme colorScheme) {
    return Column(
      children: [
        // Mini map showing current position
        Expanded(
          flex: 1,
          child: FlutterMap(
            options: MapOptions(
              initialCenter:
                  LatLng(locationState.latitude, locationState.longitude),
              initialZoom: 16.0,
            ),
            children: [
              TileLayer(
                urlTemplate:
                    'https://tile.openstreetmap.org/{z}/{x}/{y}.png',
                userAgentPackageName: 'com.tiger.mask',
              ),
              MarkerLayer(
                markers: [
                  Marker(
                    point: LatLng(
                        locationState.latitude, locationState.longitude),
                    width: 40,
                    height: 40,
                    child: _LocationMarker(
                      bearing: locationState.bearing,
                      isActive: locationState.isActive,
                    ),
                  ),
                ],
              ),
            ],
          ),
        ),
        // Joystick control area
        Expanded(
          flex: 2,
          child: Padding(
            padding: const EdgeInsets.all(16),
            child: Column(
              children: [
                // Speed multiplier control
                Row(
                  mainAxisAlignment: MainAxisAlignment.center,
                  children: [
                    Text(
                      '速度: ${_joystickSpeedMultiplier.toStringAsFixed(1)}x',
                      style: Theme.of(context).textTheme.titleSmall,
                    ),
                    const SizedBox(width: 16),
                    SizedBox(
                      width: 200,
                      child: Slider(
                        value: _joystickSpeedMultiplier,
                        min: 0.1,
                        max: 10.0,
                        divisions: 99,
                        onChanged: (value) {
                          setState(() {
                            _joystickSpeedMultiplier = value;
                          });
                        },
                      ),
                    ),
                  ],
                ),
                const SizedBox(height: 8),
                // Current coordinates display
                Text(
                  '${locationState.latitude.toStringAsFixed(6)}, '
                  '${locationState.longitude.toStringAsFixed(6)}',
                  style: Theme.of(context).textTheme.bodyMedium?.copyWith(
                        fontFamily: 'monospace',
                        color: colorScheme.primary,
                      ),
                ),
                const SizedBox(height: 16),
                // 8-direction joystick widget
                Expanded(
                  child: Center(
                    child: _JoystickWidget(
                      onDirectionChanged: _onJoystickChanged,
                      onDirectionEnd: _onJoystickEnd,
                      isActive: locationState.joystickEnabled,
                    ),
                  ),
                ),
                const SizedBox(height: 12),
                // Joystick enable toggle
                SwitchListTile(
                  title: const Text('启用摇杆模式'),
                  subtitle: const Text('8方向 + 连续变速控制'),
                  value: locationState.joystickEnabled,
                  onChanged: (value) {
                    ref
                        .read(locationStateProvider.notifier)
                        .setJoystickEnabled(value);
                    if (!value) {
                      _onJoystickEnd();
                    }
                  },
                ),
              ],
            ),
          ),
        ),
      ],
    );
  }

  // ───────────────────────────────────────────────────────────────────────────
  // Advanced Tab — NMEA simulation + Geofence configuration
  // ───────────────────────────────────────────────────────────────────────────

  Widget _buildAdvancedTab(
      LocationState locationState, ColorScheme colorScheme) {
    return SingleChildScrollView(
      padding: const EdgeInsets.all(12),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.stretch,
        children: [
          // ── NMEA Simulation Section ──
          TigerCard(
            child: Column(
              crossAxisAlignment: CrossAxisAlignment.start,
              children: [
                Row(
                  children: [
                    Icon(Icons.satellite_alt, color: colorScheme.primary),
                    const SizedBox(width: 8),
                    Text(
                      'NMEA 模拟',
                      style: Theme.of(context).textTheme.titleMedium,
                    ),
                  ],
                ),
                const SizedBox(height: 4),
                Text(
                  '生成 NMEA 0183 语句模拟真实 GPS 接收器输出，'
                  '使位置伪装对底层检测更加逼真。',
                  style: Theme.of(context).textTheme.bodySmall?.copyWith(
                        color: colorScheme.onSurfaceVariant,
                      ),
                ),
                const SizedBox(height: 12),
                SwitchListTile(
                  contentPadding: EdgeInsets.zero,
                  title: const Text('启用 NMEA 模拟'),
                  subtitle: const Text('生成 GGA/RMC/GSV 等 NMEA 语句'),
                  value: locationState.nmeaSimulationEnabled,
                  onChanged: (value) {
                    ref
                        .read(locationStateProvider.notifier)
                        .setNmeaSimulationEnabled(value);
                    _applyNmeaSettings(value, locationState.nmeaSentenceTypes);
                  },
                ),
                if (locationState.nmeaSimulationEnabled) ...[
                  const Divider(),
                  const SizedBox(height: 8),
                  Text(
                    'NMEA 语句类型',
                    style: Theme.of(context).textTheme.titleSmall,
                  ),
                  const SizedBox(height: 8),
                  Wrap(
                    spacing: 8,
                    runSpacing: 4,
                    children: [
                      _NmeaTypeChip(
                        type: 'GGA',
                        description: '定位数据',
                        isSelected: locationState.nmeaSentenceTypes
                            .contains('GGA'),
                        onToggle: () => _toggleNmeaType('GGA'),
                      ),
                      _NmeaTypeChip(
                        type: 'RMC',
                        description: '推荐最小数据',
                        isSelected: locationState.nmeaSentenceTypes
                            .contains('RMC'),
                        onToggle: () => _toggleNmeaType('RMC'),
                      ),
                      _NmeaTypeChip(
                        type: 'GSV',
                        description: '可见卫星',
                        isSelected: locationState.nmeaSentenceTypes
                            .contains('GSV'),
                        onToggle: () => _toggleNmeaType('GSV'),
                      ),
                      _NmeaTypeChip(
                        type: 'GSA',
                        description: 'DOP和活动卫星',
                        isSelected: locationState.nmeaSentenceTypes
                            .contains('GSA'),
                        onToggle: () => _toggleNmeaType('GSA'),
                      ),
                      _NmeaTypeChip(
                        type: 'VTG',
                        description: '地面速度',
                        isSelected: locationState.nmeaSentenceTypes
                            .contains('VTG'),
                        onToggle: () => _toggleNmeaType('VTG'),
                      ),
                      _NmeaTypeChip(
                        type: 'GLL',
                        description: '地理位置',
                        isSelected: locationState.nmeaSentenceTypes
                            .contains('GLL'),
                        onToggle: () => _toggleNmeaType('GLL'),
                      ),
                    ],
                  ),
                  const SizedBox(height: 12),
                  // NMEA preview
                  Container(
                    padding: const EdgeInsets.all(10),
                    decoration: BoxDecoration(
                      color: colorScheme.surfaceContainerHighest,
                      borderRadius: BorderRadius.circular(8),
                      border: Border.all(
                          color: colorScheme.outline.withOpacity(0.3)),
                    ),
                    child: Column(
                      crossAxisAlignment: CrossAxisAlignment.start,
                      children: [
                        Text(
                          'NMEA 预览',
                          style:
                              Theme.of(context).textTheme.labelSmall?.copyWith(
                                    color: colorScheme.onSurfaceVariant,
                                  ),
                        ),
                        const SizedBox(height: 4),
                        Text(
                          _generateNmeaPreview(locationState),
                          style:
                              Theme.of(context).textTheme.bodySmall?.copyWith(
                                    fontFamily: 'monospace',
                                    fontSize: 10,
                                    color: colorScheme.primary,
                                  ),
                          maxLines: 6,
                          overflow: TextOverflow.ellipsis,
                        ),
                      ],
                    ),
                  ),
                ],
              ],
            ),
          ),
          const SizedBox(height: 12),

          // ── Geofence Configuration Section ──
          TigerCard(
            child: Column(
              crossAxisAlignment: CrossAxisAlignment.start,
              children: [
                Row(
                  children: [
                    Icon(Icons.fence, color: colorScheme.primary),
                    const SizedBox(width: 8),
                    Text(
                      '地理围栏',
                      style: Theme.of(context).textTheme.titleMedium,
                    ),
                  ],
                ),
                const SizedBox(height: 4),
                Text(
                  '设置围栏区域，位置将被限制在围栏半径内。'
                  '启用随机化后，位置会在围栏内随机偏移以模拟真实移动。',
                  style: Theme.of(context).textTheme.bodySmall?.copyWith(
                        color: colorScheme.onSurfaceVariant,
                      ),
                ),
                const SizedBox(height: 12),
                SwitchListTile(
                  contentPadding: EdgeInsets.zero,
                  title: const Text('启用地理围栏'),
                  subtitle: Text(
                    locationState.geofence.enabled
                        ? '半径: ${locationState.geofence.radiusMeters.toStringAsFixed(0)}m'
                        : '限制位置在指定区域内',
                  ),
                  value: locationState.geofence.enabled,
                  onChanged: (value) {
                    ref
                        .read(locationStateProvider.notifier)
                        .setGeofenceEnabled(value);
                    _applyGeofenceSettings();
                  },
                ),
                if (locationState.geofence.enabled) ...[
                  const Divider(),
                  const SizedBox(height: 8),
                  // Radius input
                  Row(
                    children: [
                      Text(
                        '围栏半径',
                        style: Theme.of(context).textTheme.titleSmall,
                      ),
                      const Spacer(),
                      SizedBox(
                        width: 100,
                        child: TextField(
                          controller: _geofenceRadiusController,
                          decoration: const InputDecoration(
                            suffixText: 'm',
                            isDense: true,
                            contentPadding: EdgeInsets.symmetric(
                                horizontal: 12, vertical: 8),
                          ),
                          keyboardType: const TextInputType.numberWithOptions(
                              decimal: true),
                          inputFormatters: [
                            FilteringTextInputFormatter.allow(
                                RegExp(r'[0-9.]')),
                          ],
                          onChanged: (val) {
                            final v = double.tryParse(val);
                            if (v != null && v > 0 && v <= 50000) {
                              ref
                                  .read(locationStateProvider.notifier)
                                  .setGeofenceRadius(v);
                              _applyGeofenceSettings();
                            }
                          },
                        ),
                      ),
                    ],
                  ),
                  const SizedBox(height: 8),
                  // Radius slider
                  Slider(
                    value: locationState.geofence.radiusMeters
                        .clamp(10.0, 5000.0),
                    min: 10.0,
                    max: 5000.0,
                    divisions: 499,
                    label:
                        '${locationState.geofence.radiusMeters.toStringAsFixed(0)}m',
                    onChanged: (value) {
                      ref
                          .read(locationStateProvider.notifier)
                          .setGeofenceRadius(value);
                      _geofenceRadiusController.text =
                          value.toStringAsFixed(0);
                      _applyGeofenceSettings();
                    },
                  ),
                  // Radius presets
                  Wrap(
                    spacing: 8,
                    children: [
                      _RadiusPresetChip(
                        label: '50m',
                        radius: 50,
                        currentRadius: locationState.geofence.radiusMeters,
                        onTap: () => _setGeofenceRadiusPreset(50),
                      ),
                      _RadiusPresetChip(
                        label: '100m',
                        radius: 100,
                        currentRadius: locationState.geofence.radiusMeters,
                        onTap: () => _setGeofenceRadiusPreset(100),
                      ),
                      _RadiusPresetChip(
                        label: '500m',
                        radius: 500,
                        currentRadius: locationState.geofence.radiusMeters,
                        onTap: () => _setGeofenceRadiusPreset(500),
                      ),
                      _RadiusPresetChip(
                        label: '1km',
                        radius: 1000,
                        currentRadius: locationState.geofence.radiusMeters,
                        onTap: () => _setGeofenceRadiusPreset(1000),
                      ),
                      _RadiusPresetChip(
                        label: '5km',
                        radius: 5000,
                        currentRadius: locationState.geofence.radiusMeters,
                        onTap: () => _setGeofenceRadiusPreset(5000),
                      ),
                    ],
                  ),
                  const SizedBox(height: 12),
                  // Geofence center
                  Row(
                    children: [
                      Expanded(
                        child: Text(
                          '围栏中心',
                          style: Theme.of(context).textTheme.titleSmall,
                        ),
                      ),
                      TextButton.icon(
                        onPressed: () {
                          final state = ref.read(locationStateProvider);
                          ref
                              .read(locationStateProvider.notifier)
                              .setGeofenceCenter(
                                LatLng(state.latitude, state.longitude),
                              );
                          _applyGeofenceSettings();
                        },
                        icon: const Icon(Icons.my_location, size: 16),
                        label: const Text('使用当前位置'),
                      ),
                    ],
                  ),
                  if (locationState.geofence.center != null)
                    Padding(
                      padding: const EdgeInsets.only(top: 4),
                      child: Text(
                        '${locationState.geofence.center!.latitude.toStringAsFixed(6)}, '
                        '${locationState.geofence.center!.longitude.toStringAsFixed(6)}',
                        style:
                            Theme.of(context).textTheme.bodySmall?.copyWith(
                                  fontFamily: 'monospace',
                                  color: colorScheme.primary,
                                ),
                      ),
                    ),
                  const SizedBox(height: 12),
                  // Randomize within geofence
                  SwitchListTile(
                    contentPadding: EdgeInsets.zero,
                    title: const Text('围栏内随机偏移'),
                    subtitle: const Text('模拟真实微小移动，避免静止检测'),
                    value: locationState.geofence.randomizeWithin,
                    onChanged: (value) {
                      ref
                          .read(locationStateProvider.notifier)
                          .setGeofenceRandomize(value);
                      _applyGeofenceSettings();
                    },
                  ),
                ],
              ],
            ),
          ),
        ],
      ),
    );
  }


  // ───────────────────────────────────────────────────────────────────────────
  // Actions
  // ───────────────────────────────────────────────────────────────────────────

  void _onMapTap(LatLng latLng) {
    final notifier = ref.read(locationStateProvider.notifier);
    notifier.setCoordinates(latLng.latitude, latLng.longitude);
    _latController.text = latLng.latitude.toStringAsFixed(6);
    _lngController.text = latLng.longitude.toStringAsFixed(6);

    // If recording, add waypoint
    final state = ref.read(locationStateProvider);
    if (state.isRecordingPath) {
      notifier.addPathWaypoint(PathWaypoint(
        position: latLng,
        timestamp: DateTime.now(),
        speed: state.speed,
        bearing: state.bearing,
      ));
    }
  }

  Future<void> _applyLocation(LocationState state) async {
    final notifier = ref.read(locationStateProvider.notifier);

    if (state.isActive) {
      // Stop spoofing
      notifier.setActive(false);
      notifier.setConsistencyStatus(ConsistencyStatus.unknown);
      if (mounted) {
        ScaffoldMessenger.of(context).showSnackBar(
          const SnackBar(content: Text('位置伪装已停止')),
        );
      }
      return;
    }

    try {
      final success = await TigerPlatformBridge.setMockLocation(
        state.latitude,
        state.longitude,
        state.altitude,
        state.speed,
        state.bearing,
        state.accuracy,
      );

      if (success) {
        notifier.setActive(true);
        notifier.setConsistencyStatus(ConsistencyStatus.consistent);

        // Apply NMEA settings if enabled
        if (state.nmeaSimulationEnabled) {
          _applyNmeaSettings(true, state.nmeaSentenceTypes);
        }

        // Apply geofence if enabled
        if (state.geofence.enabled) {
          _applyGeofenceSettings();
        }

        if (mounted) {
          ScaffoldMessenger.of(context).showSnackBar(
            const SnackBar(content: Text('位置伪装已启动')),
          );
        }
      } else {
        if (mounted) {
          ScaffoldMessenger.of(context).showSnackBar(
            const SnackBar(content: Text('位置伪装启动失败')),
          );
        }
      }
    } on PlatformException catch (e) {
      if (mounted) {
        ScaffoldMessenger.of(context).showSnackBar(
          SnackBar(content: Text('错误: ${e.message}')),
        );
      }
    }
  }

  // ── NMEA Actions ──

  void _toggleNmeaType(String type) {
    final state = ref.read(locationStateProvider);
    final types = List<String>.from(state.nmeaSentenceTypes);
    if (types.contains(type)) {
      types.remove(type);
    } else {
      types.add(type);
    }
    ref.read(locationStateProvider.notifier).setNmeaSentenceTypes(types);
    if (state.nmeaSimulationEnabled) {
      _applyNmeaSettings(true, types);
    }
  }

  Future<void> _applyNmeaSettings(bool enabled, List<String> types) async {
    try {
      const channel = MethodChannel('com.tiger.mask/platform');
      await channel.invokeMethod<void>('setNmeaSimulation', {
        'enabled': enabled,
        'sentenceTypes': types,
      });
    } on PlatformException {
      // Platform may not support this yet
    }
  }

  String _generateNmeaPreview(LocationState state) {
    final lat = state.latitude;
    final lng = state.longitude;
    final alt = state.altitude;
    final speed = state.speed;

    // Convert to NMEA format (DDMM.MMMM)
    final latDeg = lat.abs().floor();
    final latMin = (lat.abs() - latDeg) * 60;
    final latDir = lat >= 0 ? 'N' : 'S';

    final lngDeg = lng.abs().floor();
    final lngMin = (lng.abs() - lngDeg) * 60;
    final lngDir = lng >= 0 ? 'E' : 'W';

    final now = DateTime.now().toUtc();
    final timeStr =
        '${now.hour.toString().padLeft(2, '0')}${now.minute.toString().padLeft(2, '0')}${now.second.toString().padLeft(2, '0')}.00';

    final lines = <String>[];

    if (state.nmeaSentenceTypes.contains('GGA')) {
      lines.add(
          '\$GPGGA,$timeStr,${latDeg.toString().padLeft(2, '0')}${latMin.toStringAsFixed(4)},$latDir,${lngDeg.toString().padLeft(3, '0')}${lngMin.toStringAsFixed(4)},$lngDir,1,08,0.9,${alt.toStringAsFixed(1)},M,,M,,*xx');
    }
    if (state.nmeaSentenceTypes.contains('RMC')) {
      final speedKnots = speed * 1.94384; // m/s to knots
      lines.add(
          '\$GPRMC,$timeStr,A,${latDeg.toString().padLeft(2, '0')}${latMin.toStringAsFixed(4)},$latDir,${lngDeg.toString().padLeft(3, '0')}${lngMin.toStringAsFixed(4)},$lngDir,${speedKnots.toStringAsFixed(1)},${state.bearing.toStringAsFixed(1)},010124,,,A*xx');
    }
    if (state.nmeaSentenceTypes.contains('GSV')) {
      lines.add('\$GPGSV,3,1,12,01,45,045,38,02,30,120,35,03,60,210,42,04,15,300,28*xx');
    }

    return lines.join('\n');
  }

  // ── Path Recording Actions ──

  void _startRecordingPath() {
    ref.read(locationStateProvider.notifier).startRecordingPath();

    // Start periodic recording (every 2 seconds)
    _pathRecordingTimer = Timer.periodic(
      const Duration(seconds: 2),
      (_) {
        final state = ref.read(locationStateProvider);
        if (!state.isRecordingPath) {
          _pathRecordingTimer?.cancel();
          _pathRecordingTimer = null;
          return;
        }
        ref.read(locationStateProvider.notifier).addPathWaypoint(
              PathWaypoint(
                position: LatLng(state.latitude, state.longitude),
                timestamp: DateTime.now(),
                speed: state.speed,
                bearing: state.bearing,
              ),
            );
      },
    );
  }

  void _stopRecordingPath() {
    _pathRecordingTimer?.cancel();
    _pathRecordingTimer = null;
    ref.read(locationStateProvider.notifier).stopRecordingPath();
  }

  Future<void> _saveRecordedPath() async {
    final state = ref.read(locationStateProvider);
    if (state.recordedPath.isEmpty) return;

    // Show name dialog
    final name = await showDialog<String>(
      context: context,
      builder: (context) {
        final controller = TextEditingController(
          text:
              '路径_${DateTime.now().toString().substring(0, 16).replaceAll(':', '-')}',
        );
        return AlertDialog(
          title: const Text('保存路径'),
          content: TextField(
            controller: controller,
            decoration: const InputDecoration(
              labelText: '路径名称',
              hintText: '输入路径名称',
            ),
            autofocus: true,
          ),
          actions: [
            TextButton(
              onPressed: () => Navigator.pop(context),
              child: const Text('取消'),
            ),
            FilledButton(
              onPressed: () => Navigator.pop(context, controller.text),
              child: const Text('保存'),
            ),
          ],
        );
      },
    );

    if (name == null || name.isEmpty) return;

    try {
      const channel = MethodChannel('com.tiger.mask/platform');
      final waypoints =
          state.recordedPath.map((wp) => wp.toJson()).toList();
      await channel.invokeMethod<bool>('saveRecordedPath', {
        'name': name,
        'waypoints': waypoints,
      });

      // Refresh saved paths list
      await _loadSavedPaths();

      if (mounted) {
        ScaffoldMessenger.of(context).showSnackBar(
          SnackBar(content: Text('路径已保存: $name')),
        );
      }
    } on PlatformException catch (e) {
      if (mounted) {
        ScaffoldMessenger.of(context).showSnackBar(
          SnackBar(content: Text('保存失败: ${e.message}')),
        );
      }
    }
  }

  Future<void> _togglePathPlayback(String pathName, bool isPlaying) async {
    final notifier = ref.read(locationStateProvider.notifier);

    if (isPlaying) {
      notifier.setPlayingRecordedPath(false);
      try {
        const channel = MethodChannel('com.tiger.mask/platform');
        await channel.invokeMethod<void>('stopPathPlayback');
      } on PlatformException {
        // Ignore
      }
      return;
    }

    try {
      const channel = MethodChannel('com.tiger.mask/platform');
      final state = ref.read(locationStateProvider);
      final success = await channel.invokeMethod<bool>('startPathPlayback', {
        'name': pathName,
        'speed': state.routeSpeed,
      });

      if (success == true) {
        notifier.setPlayingRecordedPath(true, pathName: pathName);
        notifier.setActive(true);
        notifier.setConsistencyStatus(ConsistencyStatus.consistent);
      }
    } on PlatformException catch (e) {
      if (mounted) {
        ScaffoldMessenger.of(context).showSnackBar(
          SnackBar(content: Text('回放失败: ${e.message}')),
        );
      }
    }
  }

  Future<void> _deleteSavedPath(String pathName) async {
    final confirmed = await showDialog<bool>(
      context: context,
      builder: (context) => AlertDialog(
        title: const Text('删除路径'),
        content: Text('确定要删除路径 "$pathName" 吗？'),
        actions: [
          TextButton(
            onPressed: () => Navigator.pop(context, false),
            child: const Text('取消'),
          ),
          FilledButton(
            onPressed: () => Navigator.pop(context, true),
            style: FilledButton.styleFrom(
              backgroundColor: Theme.of(context).colorScheme.error,
            ),
            child: const Text('删除'),
          ),
        ],
      ),
    );

    if (confirmed != true) return;

    try {
      const channel = MethodChannel('com.tiger.mask/platform');
      await channel.invokeMethod<bool>('deleteRecordedPath', {
        'name': pathName,
      });
      await _loadSavedPaths();
    } on PlatformException catch (e) {
      if (mounted) {
        ScaffoldMessenger.of(context).showSnackBar(
          SnackBar(content: Text('删除失败: ${e.message}')),
        );
      }
    }
  }

  // ── GPX Actions ──

  Future<void> _importGpxFile() async {
    try {
      const channel = MethodChannel('com.tiger.mask/platform');
      final filePath = await channel.invokeMethod<String>('pickFile', {
        'type': 'gpx',
        'extensions': ['gpx'],
      });

      if (filePath == null) return;

      final success = await TigerPlatformBridge.importGpx(filePath);
      if (success) {
        final fileName = filePath.split('/').last;
        final routePoints = await _fetchGpxRoutePoints(filePath);

        ref.read(locationStateProvider.notifier).setGpxRoute(
              fileName,
              routePoints,
            );

        if (mounted) {
          ScaffoldMessenger.of(context).showSnackBar(
            SnackBar(content: Text('已导入: $fileName')),
          );
        }
      }
    } on PlatformException catch (e) {
      if (mounted) {
        ScaffoldMessenger.of(context).showSnackBar(
          SnackBar(content: Text('导入失败: ${e.message}')),
        );
      }
    }
  }

  Future<List<LatLng>> _fetchGpxRoutePoints(String filePath) async {
    try {
      const channel = MethodChannel('com.tiger.mask/platform');
      final result = await channel.invokeMethod<List>('getGpxRoutePoints', {
        'path': filePath,
      });

      if (result == null) return [];

      return result.map((point) {
        final map = point as Map;
        return LatLng(
          (map['lat'] as num).toDouble(),
          (map['lng'] as num).toDouble(),
        );
      }).toList();
    } on PlatformException {
      return [];
    }
  }

  Future<void> _toggleRoutePlayback(LocationState state) async {
    final notifier = ref.read(locationStateProvider.notifier);

    if (state.isPlayingRoute) {
      notifier.setPlayingRoute(false);
      return;
    }

    if (state.gpxRoutePoints.isEmpty) return;

    try {
      const channel = MethodChannel('com.tiger.mask/platform');
      final success = await channel.invokeMethod<bool>('startRoutePlayback', {
        'speed': state.routeSpeed,
      });

      if (success == true) {
        notifier.setPlayingRoute(true);
        notifier.setActive(true);
        notifier.setConsistencyStatus(ConsistencyStatus.consistent);
      }
    } on PlatformException catch (e) {
      if (mounted) {
        ScaffoldMessenger.of(context).showSnackBar(
          SnackBar(content: Text('回放失败: ${e.message}')),
        );
      }
    }
  }

  // ── Geofence Actions ──

  void _setGeofenceRadiusPreset(double radius) {
    ref.read(locationStateProvider.notifier).setGeofenceRadius(radius);
    _geofenceRadiusController.text = radius.toStringAsFixed(0);
    _applyGeofenceSettings();
  }

  Future<void> _applyGeofenceSettings() async {
    final state = ref.read(locationStateProvider);
    try {
      const channel = MethodChannel('com.tiger.mask/platform');
      await channel.invokeMethod<void>('setGeofence', {
        'enabled': state.geofence.enabled,
        'centerLat': state.geofence.center?.latitude ?? state.latitude,
        'centerLng': state.geofence.center?.longitude ?? state.longitude,
        'radiusMeters': state.geofence.radiusMeters,
        'randomizeWithin': state.geofence.randomizeWithin,
      });
    } on PlatformException {
      // Platform may not support this yet
    }
  }

  // ── Misc Actions ──

  void _toggleFloatingWindow() {
    final notifier = ref.read(locationStateProvider.notifier);
    final current = ref.read(locationStateProvider).floatingWindowEnabled;
    notifier.setFloatingWindowEnabled(!current);

    const channel = MethodChannel('com.tiger.mask/platform');
    channel.invokeMethod<void>('toggleLocationFloatingWindow', {
      'enabled': !current,
    });
  }

  void _onJoystickChanged(double dx, double dy) {
    _joystickDx = dx;
    _joystickDy = dy;

    _joystickTimer ??= Timer.periodic(
      const Duration(milliseconds: 50),
      (_) {
        if (_joystickDx == 0 && _joystickDy == 0) return;

        final notifier = ref.read(locationStateProvider.notifier);
        notifier.applyJoystickDelta(
          _joystickDx,
          _joystickDy,
          _joystickSpeedMultiplier,
        );

        TigerPlatformBridge.updateJoystickPosition(_joystickDx, _joystickDy);
      },
    );
  }

  void _onJoystickEnd() {
    _joystickDx = 0;
    _joystickDy = 0;
    _joystickTimer?.cancel();
    _joystickTimer = null;
  }
}


// ─────────────────────────────────────────────────────────────────────────────
// Supporting Widgets
// ─────────────────────────────────────────────────────────────────────────────

/// Custom location marker with bearing indicator.
class _LocationMarker extends StatelessWidget {
  const _LocationMarker({
    required this.bearing,
    required this.isActive,
  });

  final double bearing;
  final bool isActive;

  @override
  Widget build(BuildContext context) {
    final colorScheme = Theme.of(context).colorScheme;
    return Transform.rotate(
      angle: bearing * math.pi / 180,
      child: Container(
        decoration: BoxDecoration(
          shape: BoxShape.circle,
          color: isActive ? colorScheme.primary : colorScheme.outline,
          border: Border.all(color: Colors.white, width: 3),
          boxShadow: [
            BoxShadow(
              color: (isActive ? colorScheme.primary : colorScheme.outline)
                  .withOpacity(0.4),
              blurRadius: 8,
              spreadRadius: 2,
            ),
          ],
        ),
        child: const Icon(
          Icons.navigation,
          color: Colors.white,
          size: 20,
        ),
      ),
    );
  }
}

/// Coordinate input field with icon, validation, and range constraints.
class _CoordinateField extends StatelessWidget {
  const _CoordinateField({
    required this.controller,
    required this.label,
    required this.icon,
    required this.onChanged,
    this.validator,
    this.min,
    this.max,
  });

  final TextEditingController controller;
  final String label;
  final IconData icon;
  final ValueChanged<String> onChanged;
  final String? Function(String?)? validator;
  final double? min;
  final double? max;

  @override
  Widget build(BuildContext context) {
    return TextFormField(
      controller: controller,
      decoration: InputDecoration(
        labelText: label,
        prefixIcon: Icon(icon, size: 18),
        isDense: true,
        contentPadding:
            const EdgeInsets.symmetric(horizontal: 12, vertical: 10),
        errorStyle: const TextStyle(fontSize: 10),
      ),
      keyboardType: const TextInputType.numberWithOptions(
        decimal: true,
        signed: true,
      ),
      inputFormatters: [
        FilteringTextInputFormatter.allow(RegExp(r'[0-9.\-]')),
      ],
      style: Theme.of(context).textTheme.bodySmall?.copyWith(
            fontFamily: 'monospace',
          ),
      autovalidateMode: AutovalidateMode.onUserInteraction,
      validator: validator,
      onChanged: onChanged,
    );
  }
}

/// Consistency indicator badge in the app bar.
class _ConsistencyIndicator extends StatelessWidget {
  const _ConsistencyIndicator({required this.status});

  final ConsistencyStatus status;

  @override
  Widget build(BuildContext context) {
    final (color, icon, tooltip) = switch (status) {
      ConsistencyStatus.consistent => (
          Colors.green,
          Icons.check_circle,
          'GPS/Cell/WiFi/NMEA 一致 (<50m)',
        ),
      ConsistencyStatus.inconsistent => (
          Colors.orange,
          Icons.warning,
          'GPS/Cell/WiFi/NMEA 不一致 (>50m)',
        ),
      ConsistencyStatus.unknown => (
          Colors.grey,
          Icons.help_outline,
          '一致性未知',
        ),
    };

    return Tooltip(
      message: tooltip,
      child: Container(
        padding: const EdgeInsets.symmetric(horizontal: 8, vertical: 4),
        decoration: BoxDecoration(
          color: color.withOpacity(0.15),
          borderRadius: BorderRadius.circular(12),
          border: Border.all(color: color.withOpacity(0.5)),
        ),
        child: Row(
          mainAxisSize: MainAxisSize.min,
          children: [
            Icon(icon, size: 16, color: color),
            const SizedBox(width: 4),
            Text(
              switch (status) {
                ConsistencyStatus.consistent => '一致',
                ConsistencyStatus.inconsistent => '偏差',
                ConsistencyStatus.unknown => '--',
              },
              style: Theme.of(context).textTheme.labelSmall?.copyWith(
                    color: color,
                    fontWeight: FontWeight.bold,
                  ),
            ),
          ],
        ),
      ),
    );
  }
}

/// Speed preset chip for GPX/path playback.
class _SpeedPresetChip extends StatelessWidget {
  const _SpeedPresetChip({
    required this.label,
    required this.speed,
    required this.currentSpeed,
    required this.onTap,
  });

  final String label;
  final double speed;
  final double currentSpeed;
  final VoidCallback onTap;

  @override
  Widget build(BuildContext context) {
    final isSelected = (currentSpeed - speed).abs() < 0.05;
    return ActionChip(
      label: Text(label),
      onPressed: onTap,
      backgroundColor:
          isSelected ? Theme.of(context).colorScheme.primaryContainer : null,
      side: isSelected
          ? BorderSide(color: Theme.of(context).colorScheme.primary)
          : null,
    );
  }
}

/// Radius preset chip for geofence configuration.
class _RadiusPresetChip extends StatelessWidget {
  const _RadiusPresetChip({
    required this.label,
    required this.radius,
    required this.currentRadius,
    required this.onTap,
  });

  final String label;
  final double radius;
  final double currentRadius;
  final VoidCallback onTap;

  @override
  Widget build(BuildContext context) {
    final isSelected = (currentRadius - radius).abs() < 1.0;
    return ActionChip(
      label: Text(label),
      onPressed: onTap,
      backgroundColor:
          isSelected ? Theme.of(context).colorScheme.primaryContainer : null,
      side: isSelected
          ? BorderSide(color: Theme.of(context).colorScheme.primary)
          : null,
    );
  }
}

/// NMEA sentence type selection chip.
class _NmeaTypeChip extends StatelessWidget {
  const _NmeaTypeChip({
    required this.type,
    required this.description,
    required this.isSelected,
    required this.onToggle,
  });

  final String type;
  final String description;
  final bool isSelected;
  final VoidCallback onToggle;

  @override
  Widget build(BuildContext context) {
    return FilterChip(
      label: Text(type),
      tooltip: description,
      selected: isSelected,
      onSelected: (_) => onToggle(),
      showCheckmark: true,
    );
  }
}


// ─────────────────────────────────────────────────────────────────────────────
// Joystick Widget — 8-direction + continuous variable speed control
// ─────────────────────────────────────────────────────────────────────────────

/// A virtual joystick widget that supports 8-direction movement with
/// continuous variable speed based on distance from center.
class _JoystickWidget extends StatefulWidget {
  const _JoystickWidget({
    required this.onDirectionChanged,
    required this.onDirectionEnd,
    required this.isActive,
  });

  /// Called continuously while the joystick is being dragged.
  /// [dx] and [dy] are normalized to [-1, 1].
  final void Function(double dx, double dy) onDirectionChanged;

  /// Called when the user releases the joystick.
  final VoidCallback onDirectionEnd;

  /// Whether the joystick is active (enabled).
  final bool isActive;

  @override
  State<_JoystickWidget> createState() => _JoystickWidgetState();
}

class _JoystickWidgetState extends State<_JoystickWidget> {
  Offset _knobOffset = Offset.zero;
  bool _isDragging = false;

  static const double _baseRadius = 80.0;
  static const double _knobRadius = 28.0;

  @override
  Widget build(BuildContext context) {
    final colorScheme = Theme.of(context).colorScheme;
    final isEnabled = widget.isActive;

    return SizedBox(
      width: _baseRadius * 2 + 32,
      height: _baseRadius * 2 + 32,
      child: Stack(
        alignment: Alignment.center,
        children: [
          // Outer ring — base
          Container(
            width: _baseRadius * 2,
            height: _baseRadius * 2,
            decoration: BoxDecoration(
              shape: BoxShape.circle,
              color: colorScheme.surfaceContainerHighest.withOpacity(0.5),
              border: Border.all(
                color: isEnabled
                    ? colorScheme.primary.withOpacity(0.6)
                    : colorScheme.outline.withOpacity(0.3),
                width: 2,
              ),
              boxShadow: [
                BoxShadow(
                  color: colorScheme.shadow.withOpacity(0.1),
                  blurRadius: 8,
                  spreadRadius: 1,
                ),
              ],
            ),
          ),
          // 8-direction indicators
          ..._buildDirectionIndicators(colorScheme, isEnabled),
          // Center crosshair
          Container(
            width: 8,
            height: 8,
            decoration: BoxDecoration(
              shape: BoxShape.circle,
              color: colorScheme.outline.withOpacity(0.4),
            ),
          ),
          // Draggable knob
          Positioned(
            left: (_baseRadius * 2 + 32) / 2 - _knobRadius + _knobOffset.dx,
            top: (_baseRadius * 2 + 32) / 2 - _knobRadius + _knobOffset.dy,
            child: GestureDetector(
              onPanStart: isEnabled ? _onPanStart : null,
              onPanUpdate: isEnabled ? _onPanUpdate : null,
              onPanEnd: isEnabled ? _onPanEnd : null,
              child: AnimatedContainer(
                duration: _isDragging
                    ? Duration.zero
                    : const Duration(milliseconds: 150),
                curve: Curves.easeOut,
                width: _knobRadius * 2,
                height: _knobRadius * 2,
                decoration: BoxDecoration(
                  shape: BoxShape.circle,
                  color: isEnabled
                      ? (_isDragging
                          ? colorScheme.primary
                          : colorScheme.primaryContainer)
                      : colorScheme.surfaceContainerHigh,
                  border: Border.all(
                    color: isEnabled
                        ? colorScheme.primary
                        : colorScheme.outline.withOpacity(0.5),
                    width: 2.5,
                  ),
                  boxShadow: [
                    BoxShadow(
                      color: (isEnabled
                              ? colorScheme.primary
                              : colorScheme.outline)
                          .withOpacity(_isDragging ? 0.4 : 0.2),
                      blurRadius: _isDragging ? 12 : 6,
                      spreadRadius: _isDragging ? 2 : 0,
                    ),
                  ],
                ),
                child: Icon(
                  Icons.control_camera,
                  size: 24,
                  color: isEnabled
                      ? (_isDragging
                          ? colorScheme.onPrimary
                          : colorScheme.onPrimaryContainer)
                      : colorScheme.outline,
                ),
              ),
            ),
          ),
        ],
      ),
    );
  }

  List<Widget> _buildDirectionIndicators(
      ColorScheme colorScheme, bool isEnabled) {
    const directions = [
      (0.0, -1.0, '↑'), // N
      (0.707, -0.707, '↗'), // NE
      (1.0, 0.0, '→'), // E
      (0.707, 0.707, '↘'), // SE
      (0.0, 1.0, '↓'), // S
      (-0.707, 0.707, '↙'), // SW
      (-1.0, 0.0, '←'), // W
      (-0.707, -0.707, '↖'), // NW
    ];

    final indicatorColor = isEnabled
        ? colorScheme.primary.withOpacity(0.3)
        : colorScheme.outline.withOpacity(0.15);

    return directions.map((dir) {
      final (dx, dy, label) = dir;
      final offset = Offset(
        dx * (_baseRadius - 16),
        dy * (_baseRadius - 16),
      );
      return Positioned(
        left: (_baseRadius * 2 + 32) / 2 - 10 + offset.dx,
        top: (_baseRadius * 2 + 32) / 2 - 10 + offset.dy,
        child: Container(
          width: 20,
          height: 20,
          alignment: Alignment.center,
          decoration: BoxDecoration(
            shape: BoxShape.circle,
            color: indicatorColor,
          ),
          child: Text(
            label,
            style: TextStyle(
              fontSize: 10,
              color: isEnabled ? colorScheme.primary : colorScheme.outline,
              fontWeight: FontWeight.bold,
            ),
          ),
        ),
      );
    }).toList();
  }

  void _onPanStart(DragStartDetails details) {
    setState(() {
      _isDragging = true;
    });
  }

  void _onPanUpdate(DragUpdateDetails details) {
    final newOffset = _knobOffset + details.delta;
    final distance = newOffset.distance;
    final maxDistance = _baseRadius - _knobRadius;

    final clampedOffset = distance > maxDistance
        ? Offset.fromDirection(newOffset.direction, maxDistance)
        : newOffset;

    setState(() {
      _knobOffset = clampedOffset;
    });

    final normalizedDx = clampedOffset.dx / maxDistance;
    final normalizedDy =
        -clampedOffset.dy / maxDistance; // Invert Y for north-up

    widget.onDirectionChanged(normalizedDx, normalizedDy);
  }

  void _onPanEnd(DragEndDetails details) {
    setState(() {
      _knobOffset = Offset.zero;
      _isDragging = false;
    });
    widget.onDirectionEnd();
  }
}
