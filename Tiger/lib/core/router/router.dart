import 'package:flutter/material.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:go_router/go_router.dart';

import '../../features/app_hide/presentation/app_hide_page.dart';
import '../../features/cloud_sync/presentation/cloud_sync_page.dart';
import '../../features/home/presentation/home_page.dart';
import '../../features/hook_tracer/presentation/hook_tracer_page.dart';
import '../../features/integrity/presentation/diagnostics_page.dart';
import '../../features/onboarding/presentation/onboarding_page.dart';
import '../../features/profiles/presentation/profile_manager_page.dart';
import '../../features/schedule/presentation/schedule_page.dart';
import '../../features/settings/presentation/settings_page.dart';
import '../../features/sim_mask/presentation/sim_mask_page.dart';
import '../../features/traffic_replay/presentation/traffic_replay_page.dart';

/// Global router provider for GoRouter navigation.
final routerProvider = Provider<GoRouter>((ref) {
  return GoRouter(
    initialLocation: '/',
    debugLogDiagnostics: true,
    routes: [
      GoRoute(
        path: '/',
        name: 'home',
        builder: (context, state) => const HomePage(),
      ),
      GoRoute(
        path: '/app-hide',
        name: 'appHide',
        builder: (context, state) => const AppHidePage(),
      ),
      GoRoute(
        path: '/profiles',
        name: 'profiles',
        builder: (context, state) => const ProfileManagerPage(),
      ),
      GoRoute(
        path: '/settings',
        name: 'settings',
        builder: (context, state) => const SettingsPage(),
      ),
      GoRoute(
        path: '/diagnostics',
        name: 'diagnostics',
        builder: (context, state) => const DiagnosticsPage(),
      ),
      GoRoute(
        path: '/cloud-sync',
        name: 'cloudSync',
        builder: (context, state) => const CloudSyncPage(),
      ),
      GoRoute(
        path: '/schedule',
        name: 'schedule',
        builder: (context, state) => const SchedulePage(),
      ),
      GoRoute(
        path: '/onboarding',
        name: 'onboarding',
        builder: (context, state) => const OnboardingPage(),
      ),
      GoRoute(
        path: '/sim-mask',
        name: 'simMask',
        builder: (context, state) => const SimMaskPage(),
      ),
      // Feature routes will be added here as features are implemented
      // GoRoute(path: '/device-mask', ...),
      // GoRoute(path: '/location', ...),
      // GoRoute(path: '/net-proxy', ...),
      // GoRoute(path: '/plugins', ...),
      GoRoute(
        path: '/hook-tracer',
        name: 'hookTracer',
        builder: (context, state) => const HookTracerPage(),
      ),
      GoRoute(
        path: '/traffic-replay',
        name: 'trafficReplay',
        builder: (context, state) => const TrafficReplayPage(),
      ),
    ],
    errorBuilder: (context, state) => Scaffold(
      body: Center(
        child: Text('Page not found: ${state.uri}'),
      ),
    ),
  );
});
