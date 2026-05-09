/// Application-wide constants for Tiger Device Spoofer.
class AppConstants {
  AppConstants._();

  /// Application package name.
  static const String packageName = 'com.tiger.mask';

  /// Method channel name for Flutter ↔ Kotlin communication.
  static const String methodChannelName = 'com.tiger.mask/platform';

  /// ConfigProvider authority for Xposed module IPC.
  static const String configProviderAuthority = 'com.tiger.mask.config';

  /// OneKey API ContentProvider authority.
  static const String oneKeyAuthority = 'com.tiger.mask.onekey';

  /// Maximum number of profiles supported.
  static const int maxProfiles = 200;

  /// AI Validator minimum acceptable score.
  static const int minNaturalScore = 70;

  /// Hook tracer ring buffer max entries.
  static const int hookTracerMaxEntries = 10000;

  /// Boot event log ring buffer max entries.
  static const int bootEventMaxEntries = 1000;

  /// tigerd health check interval in seconds.
  static const int tigerdHealthCheckInterval = 30;

  /// Profile activation timeout in milliseconds.
  static const int profileActivationTimeout = 2000;

  /// OneKey API execution timeout in minutes.
  static const int oneKeyTimeout = 10;

  /// Cloud sync minimum passphrase length.
  static const int cloudSyncMinPassphraseLength = 12;
}
