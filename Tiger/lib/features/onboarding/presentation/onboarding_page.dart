import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:go_router/go_router.dart';

import '../../../core/platform/method_channel.dart';

// ─────────────────────────────────────────────────────────────────────────────
// Models
// ─────────────────────────────────────────────────────────────────────────────

/// Status of each onboarding step.
enum StepStatus { pending, inProgress, success, failed }

/// Root framework type detected during onboarding.
enum OnboardingRootFramework { none, magisk, kernelSu, aPatch }

/// State for the onboarding wizard.
class OnboardingState {
  const OnboardingState({
    this.currentStep = 0,
    this.rootFramework = OnboardingRootFramework.none,
    this.rootVersion,
    this.zygiskEnabled = false,
    this.lsposedInstalled = false,
    this.lsposedVersion,
    this.lsposedModuleActive = false,
    this.permissionsGranted = false,
    this.storagePermission = false,
    this.notificationPermission = false,
    this.overlayPermission = false,
    this.generatedProfileId,
    this.generatedProfileName,
    this.profileActivated = false,
    this.stepStatuses = const [
      StepStatus.inProgress,
      StepStatus.pending,
      StepStatus.pending,
      StepStatus.pending,
      StepStatus.pending,
    ],
    this.isLoading = false,
    this.error,
  });

  final int currentStep;
  final OnboardingRootFramework rootFramework;
  final String? rootVersion;
  final bool zygiskEnabled;
  final bool lsposedInstalled;
  final String? lsposedVersion;
  final bool lsposedModuleActive;
  final bool permissionsGranted;
  final bool storagePermission;
  final bool notificationPermission;
  final bool overlayPermission;
  final String? generatedProfileId;
  final String? generatedProfileName;
  final bool profileActivated;
  final List<StepStatus> stepStatuses;
  final bool isLoading;
  final String? error;

  bool get rootDetected => rootFramework != OnboardingRootFramework.none;

  bool get canProceedFromStep {
    switch (currentStep) {
      case 0:
        return rootDetected;
      case 1:
        return lsposedInstalled && lsposedModuleActive;
      case 2:
        return permissionsGranted;
      case 3:
        return generatedProfileId != null;
      case 4:
        return profileActivated;
      default:
        return false;
    }
  }

  OnboardingState copyWith({
    int? currentStep,
    OnboardingRootFramework? rootFramework,
    String? rootVersion,
    bool? zygiskEnabled,
    bool? lsposedInstalled,
    String? lsposedVersion,
    bool? lsposedModuleActive,
    bool? permissionsGranted,
    bool? storagePermission,
    bool? notificationPermission,
    bool? overlayPermission,
    String? generatedProfileId,
    String? generatedProfileName,
    bool? profileActivated,
    List<StepStatus>? stepStatuses,
    bool? isLoading,
    String? error,
  }) {
    return OnboardingState(
      currentStep: currentStep ?? this.currentStep,
      rootFramework: rootFramework ?? this.rootFramework,
      rootVersion: rootVersion ?? this.rootVersion,
      zygiskEnabled: zygiskEnabled ?? this.zygiskEnabled,
      lsposedInstalled: lsposedInstalled ?? this.lsposedInstalled,
      lsposedVersion: lsposedVersion ?? this.lsposedVersion,
      lsposedModuleActive: lsposedModuleActive ?? this.lsposedModuleActive,
      permissionsGranted: permissionsGranted ?? this.permissionsGranted,
      storagePermission: storagePermission ?? this.storagePermission,
      notificationPermission:
          notificationPermission ?? this.notificationPermission,
      overlayPermission: overlayPermission ?? this.overlayPermission,
      generatedProfileId: generatedProfileId ?? this.generatedProfileId,
      generatedProfileName: generatedProfileName ?? this.generatedProfileName,
      profileActivated: profileActivated ?? this.profileActivated,
      stepStatuses: stepStatuses ?? this.stepStatuses,
      isLoading: isLoading ?? this.isLoading,
      error: error,
    );
  }
}

// ─────────────────────────────────────────────────────────────────────────────
// Provider
// ─────────────────────────────────────────────────────────────────────────────

/// Notifier managing onboarding wizard state and platform interactions.
class OnboardingNotifier extends StateNotifier<OnboardingState> {
  OnboardingNotifier() : super(const OnboardingState()) {
    _runStep0();
  }

  /// Step 0: Detect root framework.
  Future<void> _runStep0() async {
    state = state.copyWith(isLoading: true, error: null);
    try {
      final result = await TigerPlatformBridge.detectRootFramework();

      final frameworkStr = result['framework'] as String? ?? 'none';
      final OnboardingRootFramework framework;
      switch (frameworkStr.toLowerCase()) {
        case 'magisk':
          framework = OnboardingRootFramework.magisk;
        case 'kernelsu':
        case 'kernel_su':
          framework = OnboardingRootFramework.kernelSu;
        case 'apatch':
        case 'a_patch':
          framework = OnboardingRootFramework.aPatch;
        default:
          framework = OnboardingRootFramework.none;
      }

      final statuses = List<StepStatus>.from(state.stepStatuses);
      statuses[0] = framework != OnboardingRootFramework.none
          ? StepStatus.success
          : StepStatus.failed;

      state = state.copyWith(
        rootFramework: framework,
        rootVersion: result['version'] as String?,
        zygiskEnabled: result['zygiskEnabled'] as bool? ?? false,
        lsposedInstalled: result['lsposedInstalled'] as bool? ?? false,
        lsposedVersion: result['lsposedVersion'] as String?,
        stepStatuses: statuses,
        isLoading: false,
      );
    } on PlatformException catch (e) {
      final statuses = List<StepStatus>.from(state.stepStatuses);
      statuses[0] = StepStatus.failed;
      state = state.copyWith(
        stepStatuses: statuses,
        isLoading: false,
        error: 'Root detection failed: ${e.message}',
      );
    } catch (e) {
      final statuses = List<StepStatus>.from(state.stepStatuses);
      statuses[0] = StepStatus.failed;
      state = state.copyWith(
        stepStatuses: statuses,
        isLoading: false,
        error: 'Root detection failed: $e',
      );
    }
  }

  /// Retry root detection.
  Future<void> retryRootDetection() async {
    final statuses = List<StepStatus>.from(state.stepStatuses);
    statuses[0] = StepStatus.inProgress;
    state = state.copyWith(stepStatuses: statuses);
    await _runStep0();
  }

  /// Move to next step.
  void nextStep() {
    if (state.currentStep >= 4) return;
    final next = state.currentStep + 1;
    final statuses = List<StepStatus>.from(state.stepStatuses);
    if (statuses[next] == StepStatus.pending) {
      statuses[next] = StepStatus.inProgress;
    }
    state = state.copyWith(currentStep: next, stepStatuses: statuses);

    // Auto-run step logic
    switch (next) {
      case 1:
        _runStep1();
      case 2:
        _checkPermissions();
      case 3:
        // Wait for user action
        break;
      case 4:
        // Wait for user action
        break;
    }
  }

  /// Step 1: Check LSPosed/Xposed module activation.
  Future<void> _runStep1() async {
    state = state.copyWith(isLoading: true, error: null);
    try {
      final result = await TigerPlatformBridge.getSystemStatus();

      final lsposedActive = result['lsposedModuleActive'] as bool? ?? false;
      final statuses = List<StepStatus>.from(state.stepStatuses);
      statuses[1] = (state.lsposedInstalled && lsposedActive)
          ? StepStatus.success
          : StepStatus.failed;

      state = state.copyWith(
        lsposedModuleActive: lsposedActive,
        stepStatuses: statuses,
        isLoading: false,
      );
    } catch (e) {
      final statuses = List<StepStatus>.from(state.stepStatuses);
      statuses[1] = StepStatus.failed;
      state = state.copyWith(
        stepStatuses: statuses,
        isLoading: false,
        error: 'LSPosed check failed: $e',
      );
    }
  }

  /// Retry LSPosed check.
  Future<void> retryLsposedCheck() async {
    final statuses = List<StepStatus>.from(state.stepStatuses);
    statuses[1] = StepStatus.inProgress;
    state = state.copyWith(stepStatuses: statuses);
    await _runStep1();
  }

  /// Step 2: Check and request permissions.
  Future<void> _checkPermissions() async {
    state = state.copyWith(isLoading: true, error: null);
    try {
      final result = await TigerPlatformBridge.getSystemStatus();

      final storage = result['storagePermission'] as bool? ?? false;
      final notification = result['notificationPermission'] as bool? ?? false;
      final overlay = result['overlayPermission'] as bool? ?? false;
      final allGranted = storage && notification && overlay;

      final statuses = List<StepStatus>.from(state.stepStatuses);
      statuses[2] = allGranted ? StepStatus.success : StepStatus.inProgress;

      state = state.copyWith(
        storagePermission: storage,
        notificationPermission: notification,
        overlayPermission: overlay,
        permissionsGranted: allGranted,
        stepStatuses: statuses,
        isLoading: false,
      );
    } catch (e) {
      state = state.copyWith(
        isLoading: false,
        error: 'Permission check failed: $e',
      );
    }
  }

  /// Request a specific permission via platform.
  Future<void> requestPermission(String permissionType) async {
    state = state.copyWith(isLoading: true, error: null);
    try {
      const channel = MethodChannel('com.tiger.mask/platform');
      await channel.invokeMethod<void>('requestPermission', {
        'type': permissionType,
      });
      // Re-check permissions after request
      await _checkPermissions();
    } catch (e) {
      state = state.copyWith(
        isLoading: false,
        error: 'Permission request failed: $e',
      );
    }
  }

  /// Request all permissions at once.
  Future<void> requestAllPermissions() async {
    await requestPermission('storage');
    await requestPermission('notification');
    await requestPermission('overlay');
  }

  /// Step 3: Generate first profile from DeviceDB.
  Future<void> generateFirstProfile() async {
    state = state.copyWith(isLoading: true, error: null);
    try {
      // Generate a random fingerprint from DeviceDB
      final fingerprintJson = await TigerPlatformBridge.generateFingerprint();

      // Create a profile with the generated fingerprint
      final profileId = await TigerPlatformBridge.createProfile(
        'Default Profile',
        fingerprintJson,
      );

      final statuses = List<StepStatus>.from(state.stepStatuses);
      statuses[3] = StepStatus.success;

      state = state.copyWith(
        generatedProfileId: profileId,
        generatedProfileName: 'Default Profile',
        stepStatuses: statuses,
        isLoading: false,
      );
    } catch (e) {
      final statuses = List<StepStatus>.from(state.stepStatuses);
      statuses[3] = StepStatus.failed;
      state = state.copyWith(
        stepStatuses: statuses,
        isLoading: false,
        error: 'Profile generation failed: $e',
      );
    }
  }

  /// Step 4: Activate the generated profile and verify.
  Future<void> activateProfile() async {
    if (state.generatedProfileId == null) return;

    state = state.copyWith(isLoading: true, error: null);
    try {
      final success = await TigerPlatformBridge.activateProfile(
        state.generatedProfileId!,
      );

      final statuses = List<StepStatus>.from(state.stepStatuses);
      statuses[4] = success ? StepStatus.success : StepStatus.failed;

      state = state.copyWith(
        profileActivated: success,
        stepStatuses: statuses,
        isLoading: false,
      );
    } catch (e) {
      final statuses = List<StepStatus>.from(state.stepStatuses);
      statuses[4] = StepStatus.failed;
      state = state.copyWith(
        stepStatuses: statuses,
        isLoading: false,
        error: 'Profile activation failed: $e',
      );
    }
  }

  /// Clear error message.
  void clearError() {
    state = state.copyWith(error: null);
  }
}

/// Provider for the onboarding state notifier.
final onboardingProvider =
    StateNotifierProvider<OnboardingNotifier, OnboardingState>((ref) {
  return OnboardingNotifier();
});


// ─────────────────────────────────────────────────────────────────────────────
// Page Widget
// ─────────────────────────────────────────────────────────────────────────────

/// Onboarding page — first-run setup wizard guiding users through:
/// 1. Root framework detection
/// 2. LSPosed/Xposed module activation check
/// 3. Permission grants
/// 4. First profile creation (quick generate from DeviceDB)
/// 5. Profile activation and verification
///
/// Requirements: 12.1, 34.1
class OnboardingPage extends ConsumerWidget {
  const OnboardingPage({super.key});

  @override
  Widget build(BuildContext context, WidgetRef ref) {
    final theme = Theme.of(context);
    final colorScheme = theme.colorScheme;
    final state = ref.watch(onboardingProvider);
    final notifier = ref.read(onboardingProvider.notifier);

    // Listen for errors and show snackbar
    ref.listen<OnboardingState>(onboardingProvider, (prev, next) {
      if (next.error != null && prev?.error != next.error) {
        ScaffoldMessenger.of(context).showSnackBar(
          SnackBar(
            content: Text(next.error!),
            backgroundColor: colorScheme.error,
            action: SnackBarAction(
              label: 'Dismiss',
              textColor: colorScheme.onError,
              onPressed: notifier.clearError,
            ),
          ),
        );
        notifier.clearError();
      }
    });

    return Scaffold(
      appBar: AppBar(
        title: const Text('Setup Wizard'),
        automaticallyImplyLeading: false,
      ),
      body: SafeArea(
        child: Column(
          children: [
            // Step indicator
            _StepIndicator(
              currentStep: state.currentStep,
              stepStatuses: state.stepStatuses,
            ),
            const SizedBox(height: 8),

            // Step content
            Expanded(
              child: AnimatedSwitcher(
                duration: const Duration(milliseconds: 300),
                child: _buildStepContent(context, ref, state, notifier),
              ),
            ),

            // Navigation buttons
            _NavigationBar(
              currentStep: state.currentStep,
              canProceed: state.canProceedFromStep,
              isLoading: state.isLoading,
              isLastStep: state.currentStep == 4,
              onNext: () {
                if (state.currentStep == 4) {
                  // Complete onboarding — navigate to home
                  context.go('/');
                } else {
                  notifier.nextStep();
                }
              },
              onSkip: state.currentStep < 4
                  ? () => context.go('/')
                  : null,
            ),
          ],
        ),
      ),
    );
  }

  Widget _buildStepContent(
    BuildContext context,
    WidgetRef ref,
    OnboardingState state,
    OnboardingNotifier notifier,
  ) {
    switch (state.currentStep) {
      case 0:
        return _Step0RootDetection(
          key: const ValueKey('step0'),
          state: state,
          onRetry: notifier.retryRootDetection,
        );
      case 1:
        return _Step1LsposedCheck(
          key: const ValueKey('step1'),
          state: state,
          onRetry: notifier.retryLsposedCheck,
        );
      case 2:
        return _Step2Permissions(
          key: const ValueKey('step2'),
          state: state,
          onRequestAll: notifier.requestAllPermissions,
          onRequestPermission: notifier.requestPermission,
        );
      case 3:
        return _Step3CreateProfile(
          key: const ValueKey('step3'),
          state: state,
          onGenerate: notifier.generateFirstProfile,
        );
      case 4:
        return _Step4ActivateProfile(
          key: const ValueKey('step4'),
          state: state,
          onActivate: notifier.activateProfile,
        );
      default:
        return const SizedBox.shrink();
    }
  }
}

// ─────────────────────────────────────────────────────────────────────────────
// Step Indicator
// ─────────────────────────────────────────────────────────────────────────────

class _StepIndicator extends StatelessWidget {
  const _StepIndicator({
    required this.currentStep,
    required this.stepStatuses,
  });

  final int currentStep;
  final List<StepStatus> stepStatuses;

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    final colorScheme = theme.colorScheme;

    return Padding(
      padding: const EdgeInsets.symmetric(horizontal: 24, vertical: 12),
      child: Row(
        children: List.generate(5, (index) {
          final isActive = index == currentStep;
          final status = stepStatuses[index];

          return Expanded(
            child: Row(
              children: [
                _StepDot(
                  index: index,
                  isActive: isActive,
                  status: status,
                ),
                if (index < 4)
                  Expanded(
                    child: Container(
                      height: 2,
                      color: status == StepStatus.success
                          ? Colors.green
                          : colorScheme.outlineVariant,
                    ),
                  ),
              ],
            ),
          );
        }),
      ),
    );
  }
}

class _StepDot extends StatelessWidget {
  const _StepDot({
    required this.index,
    required this.isActive,
    required this.status,
  });

  final int index;
  final bool isActive;
  final StepStatus status;

  @override
  Widget build(BuildContext context) {
    final colorScheme = Theme.of(context).colorScheme;

    Color backgroundColor;
    Widget child;

    switch (status) {
      case StepStatus.success:
        backgroundColor = Colors.green;
        child = const Icon(Icons.check, size: 14, color: Colors.white);
      case StepStatus.failed:
        backgroundColor = colorScheme.error;
        child = const Icon(Icons.close, size: 14, color: Colors.white);
      case StepStatus.inProgress:
        backgroundColor = colorScheme.primary;
        child = Text(
          '${index + 1}',
          style: const TextStyle(
            color: Colors.white,
            fontSize: 11,
            fontWeight: FontWeight.w600,
          ),
        );
      case StepStatus.pending:
        backgroundColor = colorScheme.outlineVariant;
        child = Text(
          '${index + 1}',
          style: TextStyle(
            color: colorScheme.onSurfaceVariant,
            fontSize: 11,
            fontWeight: FontWeight.w500,
          ),
        );
    }

    return Container(
      width: isActive ? 28 : 24,
      height: isActive ? 28 : 24,
      decoration: BoxDecoration(
        color: backgroundColor,
        shape: BoxShape.circle,
        border: isActive
            ? Border.all(color: colorScheme.primary, width: 2)
            : null,
      ),
      alignment: Alignment.center,
      child: child,
    );
  }
}


// ─────────────────────────────────────────────────────────────────────────────
// Step 0: Root Framework Detection
// ─────────────────────────────────────────────────────────────────────────────

class _Step0RootDetection extends StatelessWidget {
  const _Step0RootDetection({
    super.key,
    required this.state,
    required this.onRetry,
  });

  final OnboardingState state;
  final VoidCallback onRetry;

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    final colorScheme = theme.colorScheme;

    return SingleChildScrollView(
      padding: const EdgeInsets.all(24),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          // Header
          Icon(
            Icons.admin_panel_settings_outlined,
            size: 48,
            color: colorScheme.primary,
          ),
          const SizedBox(height: 16),
          Text(
            'Root Framework Detection',
            style: theme.textTheme.headlineSmall?.copyWith(
              fontWeight: FontWeight.w600,
            ),
          ),
          const SizedBox(height: 8),
          Text(
            'Tiger requires a rooted device with Magisk, KernelSU, or APatch. '
            'Detecting your root environment...',
            style: theme.textTheme.bodyMedium?.copyWith(
              color: colorScheme.onSurfaceVariant,
            ),
          ),
          const SizedBox(height: 32),

          // Detection result
          if (state.isLoading)
            const Center(
              child: Padding(
                padding: EdgeInsets.all(32),
                child: CircularProgressIndicator(),
              ),
            )
          else ...[
            _DetectionResultCard(
              icon: Icons.build_outlined,
              label: 'Root Framework',
              value: state.rootDetected
                  ? _frameworkName(state.rootFramework)
                  : 'Not Detected',
              isSuccess: state.rootDetected,
              detail: state.rootVersion != null
                  ? 'Version: ${state.rootVersion}'
                  : null,
            ),
            const SizedBox(height: 12),
            _DetectionResultCard(
              icon: Icons.memory_outlined,
              label: 'Zygisk',
              value: state.zygiskEnabled ? 'Enabled' : 'Disabled',
              isSuccess: state.zygiskEnabled,
            ),
            const SizedBox(height: 12),
            _DetectionResultCard(
              icon: Icons.extension_outlined,
              label: 'LSPosed',
              value: state.lsposedInstalled
                  ? 'Installed${state.lsposedVersion != null ? ' (${state.lsposedVersion})' : ''}'
                  : 'Not Found',
              isSuccess: state.lsposedInstalled,
            ),

            if (!state.rootDetected) ...[
              const SizedBox(height: 24),
              Card(
                color: colorScheme.errorContainer.withOpacity(0.3),
                child: Padding(
                  padding: const EdgeInsets.all(16),
                  child: Row(
                    children: [
                      Icon(Icons.warning_amber_rounded,
                          color: colorScheme.error),
                      const SizedBox(width: 12),
                      Expanded(
                        child: Text(
                          'No root framework detected. Tiger requires root access '
                          'to function. Please install Magisk, KernelSU, or APatch.',
                          style: theme.textTheme.bodySmall?.copyWith(
                            color: colorScheme.onErrorContainer,
                          ),
                        ),
                      ),
                    ],
                  ),
                ),
              ),
              const SizedBox(height: 16),
              Center(
                child: OutlinedButton.icon(
                  onPressed: onRetry,
                  icon: const Icon(Icons.refresh),
                  label: const Text('Retry Detection'),
                ),
              ),
            ],
          ],
        ],
      ),
    );
  }

  String _frameworkName(OnboardingRootFramework fw) {
    switch (fw) {
      case OnboardingRootFramework.none:
        return 'None';
      case OnboardingRootFramework.magisk:
        return 'Magisk';
      case OnboardingRootFramework.kernelSu:
        return 'KernelSU';
      case OnboardingRootFramework.aPatch:
        return 'APatch';
    }
  }
}

// ─────────────────────────────────────────────────────────────────────────────
// Step 1: LSPosed/Xposed Module Activation Check
// ─────────────────────────────────────────────────────────────────────────────

class _Step1LsposedCheck extends StatelessWidget {
  const _Step1LsposedCheck({
    super.key,
    required this.state,
    required this.onRetry,
  });

  final OnboardingState state;
  final VoidCallback onRetry;

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    final colorScheme = theme.colorScheme;

    return SingleChildScrollView(
      padding: const EdgeInsets.all(24),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          Icon(
            Icons.extension_outlined,
            size: 48,
            color: colorScheme.primary,
          ),
          const SizedBox(height: 16),
          Text(
            'Xposed Module Activation',
            style: theme.textTheme.headlineSmall?.copyWith(
              fontWeight: FontWeight.w600,
            ),
          ),
          const SizedBox(height: 8),
          Text(
            'Tiger uses LSPosed/Xposed framework to hook into target apps. '
            'The Tiger module must be activated in LSPosed Manager.',
            style: theme.textTheme.bodyMedium?.copyWith(
              color: colorScheme.onSurfaceVariant,
            ),
          ),
          const SizedBox(height: 32),

          if (state.isLoading)
            const Center(
              child: Padding(
                padding: EdgeInsets.all(32),
                child: CircularProgressIndicator(),
              ),
            )
          else ...[
            _DetectionResultCard(
              icon: Icons.extension_outlined,
              label: 'LSPosed Framework',
              value: state.lsposedInstalled ? 'Installed' : 'Not Found',
              isSuccess: state.lsposedInstalled,
              detail: state.lsposedVersion,
            ),
            const SizedBox(height: 12),
            _DetectionResultCard(
              icon: Icons.check_circle_outline,
              label: 'Tiger Module Active',
              value: state.lsposedModuleActive ? 'Active' : 'Inactive',
              isSuccess: state.lsposedModuleActive,
            ),

            if (!state.lsposedInstalled || !state.lsposedModuleActive) ...[
              const SizedBox(height: 24),
              Card(
                color: colorScheme.tertiaryContainer.withOpacity(0.3),
                child: Padding(
                  padding: const EdgeInsets.all(16),
                  child: Column(
                    crossAxisAlignment: CrossAxisAlignment.start,
                    children: [
                      Row(
                        children: [
                          Icon(Icons.info_outline,
                              color: colorScheme.tertiary, size: 20),
                          const SizedBox(width: 8),
                          Text(
                            'Setup Instructions',
                            style: theme.textTheme.titleSmall?.copyWith(
                              fontWeight: FontWeight.w600,
                            ),
                          ),
                        ],
                      ),
                      const SizedBox(height: 12),
                      if (!state.lsposedInstalled) ...[
                        _InstructionStep(
                          number: '1',
                          text: 'Install LSPosed from the Magisk/KSU module repository',
                        ),
                        const SizedBox(height: 8),
                        _InstructionStep(
                          number: '2',
                          text: 'Reboot your device after installation',
                        ),
                        const SizedBox(height: 8),
                      ],
                      _InstructionStep(
                        number: state.lsposedInstalled ? '1' : '3',
                        text: 'Open LSPosed Manager',
                      ),
                      const SizedBox(height: 8),
                      _InstructionStep(
                        number: state.lsposedInstalled ? '2' : '4',
                        text: 'Enable the Tiger module and select target apps',
                      ),
                      const SizedBox(height: 8),
                      _InstructionStep(
                        number: state.lsposedInstalled ? '3' : '5',
                        text: 'Force-stop target apps or reboot',
                      ),
                    ],
                  ),
                ),
              ),
              const SizedBox(height: 16),
              Center(
                child: OutlinedButton.icon(
                  onPressed: onRetry,
                  icon: const Icon(Icons.refresh),
                  label: const Text('Re-check Status'),
                ),
              ),
            ],
          ],
        ],
      ),
    );
  }
}

// ─────────────────────────────────────────────────────────────────────────────
// Step 2: Permissions
// ─────────────────────────────────────────────────────────────────────────────

class _Step2Permissions extends StatelessWidget {
  const _Step2Permissions({
    super.key,
    required this.state,
    required this.onRequestAll,
    required this.onRequestPermission,
  });

  final OnboardingState state;
  final VoidCallback onRequestAll;
  final Future<void> Function(String) onRequestPermission;

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    final colorScheme = theme.colorScheme;

    return SingleChildScrollView(
      padding: const EdgeInsets.all(24),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          Icon(
            Icons.security_outlined,
            size: 48,
            color: colorScheme.primary,
          ),
          const SizedBox(height: 16),
          Text(
            'Grant Permissions',
            style: theme.textTheme.headlineSmall?.copyWith(
              fontWeight: FontWeight.w600,
            ),
          ),
          const SizedBox(height: 8),
          Text(
            'Tiger needs the following permissions to operate correctly. '
            'These are required for background operation, notifications, and overlay controls.',
            style: theme.textTheme.bodyMedium?.copyWith(
              color: colorScheme.onSurfaceVariant,
            ),
          ),
          const SizedBox(height: 32),

          if (state.isLoading)
            const Center(
              child: Padding(
                padding: EdgeInsets.all(32),
                child: CircularProgressIndicator(),
              ),
            )
          else ...[
            _PermissionTile(
              icon: Icons.folder_outlined,
              title: 'Storage Access',
              subtitle: 'Required for profile import/export and backups',
              isGranted: state.storagePermission,
              onRequest: () => onRequestPermission('storage'),
            ),
            const SizedBox(height: 12),
            _PermissionTile(
              icon: Icons.notifications_outlined,
              title: 'Notifications',
              subtitle: 'Required for BootGuard foreground service',
              isGranted: state.notificationPermission,
              onRequest: () => onRequestPermission('notification'),
            ),
            const SizedBox(height: 12),
            _PermissionTile(
              icon: Icons.picture_in_picture_outlined,
              title: 'Display Over Other Apps',
              subtitle: 'Required for location joystick overlay',
              isGranted: state.overlayPermission,
              onRequest: () => onRequestPermission('overlay'),
            ),

            if (!state.permissionsGranted) ...[
              const SizedBox(height: 24),
              SizedBox(
                width: double.infinity,
                child: FilledButton.icon(
                  onPressed: onRequestAll,
                  icon: const Icon(Icons.done_all),
                  label: const Text('Grant All Permissions'),
                ),
              ),
            ] else ...[
              const SizedBox(height: 24),
              Card(
                color: Colors.green.withOpacity(0.1),
                child: Padding(
                  padding: const EdgeInsets.all(16),
                  child: Row(
                    children: [
                      const Icon(Icons.check_circle, color: Colors.green),
                      const SizedBox(width: 12),
                      Text(
                        'All permissions granted',
                        style: theme.textTheme.bodyMedium?.copyWith(
                          color: Colors.green.shade700,
                          fontWeight: FontWeight.w500,
                        ),
                      ),
                    ],
                  ),
                ),
              ),
            ],
          ],
        ],
      ),
    );
  }
}


// ─────────────────────────────────────────────────────────────────────────────
// Step 3: Create First Profile
// ─────────────────────────────────────────────────────────────────────────────

class _Step3CreateProfile extends StatelessWidget {
  const _Step3CreateProfile({
    super.key,
    required this.state,
    required this.onGenerate,
  });

  final OnboardingState state;
  final VoidCallback onGenerate;

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    final colorScheme = theme.colorScheme;

    return SingleChildScrollView(
      padding: const EdgeInsets.all(24),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          Icon(
            Icons.fingerprint,
            size: 48,
            color: colorScheme.primary,
          ),
          const SizedBox(height: 16),
          Text(
            'Create First Profile',
            style: theme.textTheme.headlineSmall?.copyWith(
              fontWeight: FontWeight.w600,
            ),
          ),
          const SizedBox(height: 8),
          Text(
            'Generate your first device profile from the built-in DeviceDB. '
            'This creates a fully correlated fingerprint with consistent '
            'IMEI, Build info, MAC, serial, and more.',
            style: theme.textTheme.bodyMedium?.copyWith(
              color: colorScheme.onSurfaceVariant,
            ),
          ),
          const SizedBox(height: 32),

          if (state.isLoading)
            Center(
              child: Column(
                children: [
                  const CircularProgressIndicator(),
                  const SizedBox(height: 16),
                  Text(
                    'Generating correlated fingerprint...',
                    style: theme.textTheme.bodyMedium?.copyWith(
                      color: colorScheme.onSurfaceVariant,
                    ),
                  ),
                ],
              ),
            )
          else if (state.generatedProfileId != null) ...[
            // Profile generated successfully
            Card(
              color: Colors.green.withOpacity(0.1),
              child: Padding(
                padding: const EdgeInsets.all(16),
                child: Column(
                  crossAxisAlignment: CrossAxisAlignment.start,
                  children: [
                    Row(
                      children: [
                        const Icon(Icons.check_circle, color: Colors.green),
                        const SizedBox(width: 12),
                        Text(
                          'Profile Created',
                          style: theme.textTheme.titleSmall?.copyWith(
                            color: Colors.green.shade700,
                            fontWeight: FontWeight.w600,
                          ),
                        ),
                      ],
                    ),
                    const SizedBox(height: 12),
                    _InfoRow(
                      label: 'Name',
                      value: state.generatedProfileName ?? 'Default Profile',
                      icon: Icons.badge_outlined,
                    ),
                    const SizedBox(height: 8),
                    _InfoRow(
                      label: 'ID',
                      value: state.generatedProfileId!.length > 16
                          ? '${state.generatedProfileId!.substring(0, 16)}...'
                          : state.generatedProfileId!,
                      icon: Icons.key_outlined,
                    ),
                  ],
                ),
              ),
            ),
          ] else ...[
            // Show generate button
            Card(
              child: Padding(
                padding: const EdgeInsets.all(20),
                child: Column(
                  children: [
                    Icon(
                      Icons.auto_awesome_outlined,
                      size: 56,
                      color: colorScheme.primary.withOpacity(0.6),
                    ),
                    const SizedBox(height: 16),
                    Text(
                      'Quick Generate',
                      style: theme.textTheme.titleMedium?.copyWith(
                        fontWeight: FontWeight.w600,
                      ),
                    ),
                    const SizedBox(height: 8),
                    Text(
                      'Randomly select a real device from 10,000+ entries in DeviceDB '
                      'and generate all correlated identity fields.',
                      textAlign: TextAlign.center,
                      style: theme.textTheme.bodySmall?.copyWith(
                        color: colorScheme.onSurfaceVariant,
                      ),
                    ),
                    const SizedBox(height: 20),
                    FilledButton.icon(
                      onPressed: onGenerate,
                      icon: const Icon(Icons.auto_awesome),
                      label: const Text('Generate Profile'),
                    ),
                  ],
                ),
              ),
            ),
          ],
        ],
      ),
    );
  }
}

// ─────────────────────────────────────────────────────────────────────────────
// Step 4: Activate Profile and Verify
// ─────────────────────────────────────────────────────────────────────────────

class _Step4ActivateProfile extends StatelessWidget {
  const _Step4ActivateProfile({
    super.key,
    required this.state,
    required this.onActivate,
  });

  final OnboardingState state;
  final VoidCallback onActivate;

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    final colorScheme = theme.colorScheme;

    return SingleChildScrollView(
      padding: const EdgeInsets.all(24),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          Icon(
            Icons.rocket_launch_outlined,
            size: 48,
            color: colorScheme.primary,
          ),
          const SizedBox(height: 16),
          Text(
            'Activate & Verify',
            style: theme.textTheme.headlineSmall?.copyWith(
              fontWeight: FontWeight.w600,
            ),
          ),
          const SizedBox(height: 8),
          Text(
            'Activate your new profile to push the configuration to all '
            'Xposed module instances. Target apps will see the spoofed identity.',
            style: theme.textTheme.bodyMedium?.copyWith(
              color: colorScheme.onSurfaceVariant,
            ),
          ),
          const SizedBox(height: 32),

          if (state.isLoading)
            Center(
              child: Column(
                children: [
                  const CircularProgressIndicator(),
                  const SizedBox(height: 16),
                  Text(
                    'Activating profile and pushing config...',
                    style: theme.textTheme.bodyMedium?.copyWith(
                      color: colorScheme.onSurfaceVariant,
                    ),
                  ),
                ],
              ),
            )
          else if (state.profileActivated) ...[
            // Success state
            Card(
              color: Colors.green.withOpacity(0.1),
              child: Padding(
                padding: const EdgeInsets.all(20),
                child: Column(
                  children: [
                    const Icon(
                      Icons.check_circle_rounded,
                      color: Colors.green,
                      size: 56,
                    ),
                    const SizedBox(height: 16),
                    Text(
                      'Setup Complete!',
                      style: theme.textTheme.titleLarge?.copyWith(
                        color: Colors.green.shade700,
                        fontWeight: FontWeight.w600,
                      ),
                    ),
                    const SizedBox(height: 8),
                    Text(
                      'Your profile "${state.generatedProfileName}" is now active. '
                      'Target apps will see the spoofed device identity.',
                      textAlign: TextAlign.center,
                      style: theme.textTheme.bodyMedium?.copyWith(
                        color: colorScheme.onSurfaceVariant,
                      ),
                    ),
                  ],
                ),
              ),
            ),
          ] else ...[
            // Show activate button
            Card(
              child: Padding(
                padding: const EdgeInsets.all(20),
                child: Column(
                  children: [
                    Icon(
                      Icons.play_circle_outline,
                      size: 56,
                      color: colorScheme.primary.withOpacity(0.6),
                    ),
                    const SizedBox(height: 16),
                    Text(
                      'Ready to Activate',
                      style: theme.textTheme.titleMedium?.copyWith(
                        fontWeight: FontWeight.w600,
                      ),
                    ),
                    const SizedBox(height: 8),
                    Text(
                      'Profile: ${state.generatedProfileName ?? "Default Profile"}',
                      style: theme.textTheme.bodyMedium?.copyWith(
                        color: colorScheme.onSurfaceVariant,
                      ),
                    ),
                    const SizedBox(height: 8),
                    Text(
                      'This will push the spoofed configuration to ConfigProvider '
                      'and notify all active Xposed module instances.',
                      textAlign: TextAlign.center,
                      style: theme.textTheme.bodySmall?.copyWith(
                        color: colorScheme.onSurfaceVariant,
                      ),
                    ),
                    const SizedBox(height: 20),
                    FilledButton.icon(
                      onPressed: onActivate,
                      icon: const Icon(Icons.power_settings_new),
                      label: const Text('Activate Profile'),
                    ),
                  ],
                ),
              ),
            ),
          ],
        ],
      ),
    );
  }
}

// ─────────────────────────────────────────────────────────────────────────────
// Shared Widgets
// ─────────────────────────────────────────────────────────────────────────────

/// Navigation bar at the bottom with Next/Skip buttons.
class _NavigationBar extends StatelessWidget {
  const _NavigationBar({
    required this.currentStep,
    required this.canProceed,
    required this.isLoading,
    required this.isLastStep,
    required this.onNext,
    this.onSkip,
  });

  final int currentStep;
  final bool canProceed;
  final bool isLoading;
  final bool isLastStep;
  final VoidCallback onNext;
  final VoidCallback? onSkip;

  @override
  Widget build(BuildContext context) {
    final colorScheme = Theme.of(context).colorScheme;

    return Container(
      padding: const EdgeInsets.symmetric(horizontal: 24, vertical: 16),
      decoration: BoxDecoration(
        color: colorScheme.surface,
        border: Border(
          top: BorderSide(color: colorScheme.outlineVariant, width: 0.5),
        ),
      ),
      child: Row(
        children: [
          if (onSkip != null && !isLastStep)
            TextButton(
              onPressed: isLoading ? null : onSkip,
              child: const Text('Skip'),
            ),
          const Spacer(),
          FilledButton(
            onPressed: (canProceed && !isLoading) ? onNext : null,
            child: Text(isLastStep ? 'Finish' : 'Next'),
          ),
        ],
      ),
    );
  }
}

/// Card showing a detection result with icon, label, value, and status.
class _DetectionResultCard extends StatelessWidget {
  const _DetectionResultCard({
    required this.icon,
    required this.label,
    required this.value,
    required this.isSuccess,
    this.detail,
  });

  final IconData icon;
  final String label;
  final String value;
  final bool isSuccess;
  final String? detail;

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    final colorScheme = theme.colorScheme;

    return Card(
      child: Padding(
        padding: const EdgeInsets.symmetric(horizontal: 16, vertical: 14),
        child: Row(
          children: [
            Icon(icon, color: colorScheme.onSurfaceVariant, size: 22),
            const SizedBox(width: 12),
            Expanded(
              child: Column(
                crossAxisAlignment: CrossAxisAlignment.start,
                children: [
                  Text(label, style: theme.textTheme.bodyMedium),
                  if (detail != null)
                    Text(
                      detail!,
                      style: theme.textTheme.bodySmall?.copyWith(
                        color: colorScheme.onSurfaceVariant,
                      ),
                    ),
                ],
              ),
            ),
            Icon(
              isSuccess ? Icons.check_circle : Icons.cancel,
              color: isSuccess ? Colors.green : colorScheme.error,
              size: 20,
            ),
            const SizedBox(width: 8),
            Text(
              value,
              style: theme.textTheme.labelMedium?.copyWith(
                color: isSuccess ? Colors.green : colorScheme.error,
                fontWeight: FontWeight.w500,
              ),
            ),
          ],
        ),
      ),
    );
  }
}

/// Permission tile with grant button.
class _PermissionTile extends StatelessWidget {
  const _PermissionTile({
    required this.icon,
    required this.title,
    required this.subtitle,
    required this.isGranted,
    required this.onRequest,
  });

  final IconData icon;
  final String title;
  final String subtitle;
  final bool isGranted;
  final VoidCallback onRequest;

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    final colorScheme = theme.colorScheme;

    return Card(
      child: Padding(
        padding: const EdgeInsets.symmetric(horizontal: 16, vertical: 12),
        child: Row(
          children: [
            Icon(icon, color: colorScheme.onSurfaceVariant, size: 22),
            const SizedBox(width: 12),
            Expanded(
              child: Column(
                crossAxisAlignment: CrossAxisAlignment.start,
                children: [
                  Text(title, style: theme.textTheme.bodyMedium?.copyWith(
                    fontWeight: FontWeight.w500,
                  )),
                  Text(
                    subtitle,
                    style: theme.textTheme.bodySmall?.copyWith(
                      color: colorScheme.onSurfaceVariant,
                    ),
                  ),
                ],
              ),
            ),
            if (isGranted)
              const Icon(Icons.check_circle, color: Colors.green, size: 22)
            else
              TextButton(
                onPressed: onRequest,
                child: const Text('Grant'),
              ),
          ],
        ),
      ),
    );
  }
}

/// Instruction step with number badge.
class _InstructionStep extends StatelessWidget {
  const _InstructionStep({
    required this.number,
    required this.text,
  });

  final String number;
  final String text;

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    final colorScheme = theme.colorScheme;

    return Row(
      crossAxisAlignment: CrossAxisAlignment.start,
      children: [
        Container(
          width: 20,
          height: 20,
          decoration: BoxDecoration(
            color: colorScheme.primary.withOpacity(0.1),
            shape: BoxShape.circle,
          ),
          alignment: Alignment.center,
          child: Text(
            number,
            style: theme.textTheme.labelSmall?.copyWith(
              color: colorScheme.primary,
              fontWeight: FontWeight.w600,
            ),
          ),
        ),
        const SizedBox(width: 10),
        Expanded(
          child: Text(
            text,
            style: theme.textTheme.bodySmall?.copyWith(
              color: colorScheme.onSurfaceVariant,
            ),
          ),
        ),
      ],
    );
  }
}

/// Info row with icon, label, and value.
class _InfoRow extends StatelessWidget {
  const _InfoRow({
    required this.label,
    required this.value,
    required this.icon,
    this.valueColor,
  });

  final String label;
  final String value;
  final IconData icon;
  final Color? valueColor;

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);

    return Row(
      children: [
        Icon(icon, size: 18, color: theme.colorScheme.onSurfaceVariant),
        const SizedBox(width: 8),
        Text(label, style: theme.textTheme.bodySmall),
        const Spacer(),
        Text(
          value,
          style: theme.textTheme.bodySmall?.copyWith(
            color: valueColor ?? theme.colorScheme.onSurfaceVariant,
            fontWeight: FontWeight.w500,
          ),
        ),
      ],
    );
  }
}
