import 'package:freezed_annotation/freezed_annotation.dart';

part 'profile.freezed.dart';
part 'profile.g.dart';

/// Immutable profile summary model for list display.
@freezed
class ProfileSummary with _$ProfileSummary {
  const factory ProfileSummary({
    required String id,
    required String name,
    required bool isActive,
    required DateTime createdAt,
    required DateTime updatedAt,
    String? sourceDeviceModel,
    int? naturalScore,
  }) = _ProfileSummary;

  factory ProfileSummary.fromJson(Map<String, dynamic> json) =>
      _$ProfileSummaryFromJson(json);
}

/// Immutable device configuration model.
@freezed
class DeviceConfig with _$DeviceConfig {
  const factory DeviceConfig({
    required String brand,
    required String model,
    required String manufacturer,
    required String product,
    required String device,
    required String hardware,
    required String board,
    required String display,
    required String fingerprint,
    required String serial,
    required String imei,
    required String androidId,
    required String macWifi,
    required String macBluetooth,
    required int sdkInt,
    required String release,
    required String securityPatch,
  }) = _DeviceConfig;

  factory DeviceConfig.fromJson(Map<String, dynamic> json) =>
      _$DeviceConfigFromJson(json);
}

/// Immutable SIM configuration model.
@freezed
class SimConfig with _$SimConfig {
  const factory SimConfig({
    required List<SimSlotConfig> slots,
  }) = _SimConfig;

  factory SimConfig.fromJson(Map<String, dynamic> json) =>
      _$SimConfigFromJson(json);
}

/// Immutable SIM slot configuration.
@freezed
class SimSlotConfig with _$SimSlotConfig {
  const factory SimSlotConfig({
    required String operator,
    required String operatorName,
    required String countryIso,
    required String phoneNumber,
    required int networkType,
  }) = _SimSlotConfig;

  factory SimSlotConfig.fromJson(Map<String, dynamic> json) =>
      _$SimSlotConfigFromJson(json);
}

/// Immutable location configuration model.
@freezed
class LocationConfig with _$LocationConfig {
  const factory LocationConfig({
    required double latitude,
    required double longitude,
    required double altitude,
    required double speed,
    required double bearing,
    required double accuracy,
    @Default(false) bool joystickEnabled,
    String? gpxPath,
  }) = _LocationConfig;

  factory LocationConfig.fromJson(Map<String, dynamic> json) =>
      _$LocationConfigFromJson(json);
}
