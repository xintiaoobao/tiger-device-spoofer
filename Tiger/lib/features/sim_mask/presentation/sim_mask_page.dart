import 'dart:convert';

import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';

import '../../../core/platform/method_channel.dart';

// ─────────────────────────────────────────────────────────────────────────────
// Data Models
// ─────────────────────────────────────────────────────────────────────────────

/// Represents a single SIM slot configuration.
class SimSlotConfig {
  final String mcc; // 3 digits
  final String mnc; // 2-3 digits
  final String operatorName;
  final String countryIso; // ISO 3166-1 alpha-2 (e.g. "cn")
  final String iccid; // 19-20 digits
  final String imsi; // 15 digits
  final String phoneNumber;
  final int networkType; // TelephonyManager.NETWORK_TYPE_*
  final int signalStrength; // dBm

  const SimSlotConfig({
    this.mcc = '',
    this.mnc = '',
    this.operatorName = '',
    this.countryIso = '',
    this.iccid = '',
    this.imsi = '',
    this.phoneNumber = '',
    this.networkType = 13, // LTE
    this.signalStrength = -85,
  });

  /// Combined MCC+MNC operator code.
  String get operatorCode => '$mcc$mnc';

  SimSlotConfig copyWith({
    String? mcc,
    String? mnc,
    String? operatorName,
    String? countryIso,
    String? iccid,
    String? imsi,
    String? phoneNumber,
    int? networkType,
    int? signalStrength,
  }) {
    return SimSlotConfig(
      mcc: mcc ?? this.mcc,
      mnc: mnc ?? this.mnc,
      operatorName: operatorName ?? this.operatorName,
      countryIso: countryIso ?? this.countryIso,
      iccid: iccid ?? this.iccid,
      imsi: imsi ?? this.imsi,
      phoneNumber: phoneNumber ?? this.phoneNumber,
      networkType: networkType ?? this.networkType,
      signalStrength: signalStrength ?? this.signalStrength,
    );
  }

  Map<String, dynamic> toJson() => {
        'mcc': mcc,
        'mnc': mnc,
        'operatorCode': operatorCode,
        'operatorName': operatorName,
        'countryIso': countryIso,
        'iccid': iccid,
        'imsi': imsi,
        'phoneNumber': phoneNumber,
        'networkType': networkType,
        'signalStrength': signalStrength,
      };
}

/// 5G NR configuration parameters.
class FiveGNrConfig {
  final List<int> selectedBands; // Multiple NR Band numbers
  final int ssbIndex; // SSB beam index (0-63)
  final int gnbId; // gNodeB ID
  final int rsrpSs; // SS-RSRP in dBm (-140 to -44)
  final int rsrqSs; // SS-RSRQ in dB (-20 to -3)
  final int sinrSs; // SS-SINR in dB (-23 to 40)

  const FiveGNrConfig({
    this.selectedBands = const [78],
    this.ssbIndex = 0,
    this.gnbId = 0,
    this.rsrpSs = -90,
    this.rsrqSs = -10,
    this.sinrSs = 15,
  });

  FiveGNrConfig copyWith({
    List<int>? selectedBands,
    int? ssbIndex,
    int? gnbId,
    int? rsrpSs,
    int? rsrqSs,
    int? sinrSs,
  }) {
    return FiveGNrConfig(
      selectedBands: selectedBands ?? this.selectedBands,
      ssbIndex: ssbIndex ?? this.ssbIndex,
      gnbId: gnbId ?? this.gnbId,
      rsrpSs: rsrpSs ?? this.rsrpSs,
      rsrqSs: rsrqSs ?? this.rsrqSs,
      sinrSs: sinrSs ?? this.sinrSs,
    );
  }

  Map<String, dynamic> toJson() => {
        'selectedBands': selectedBands,
        'ssbIndex': ssbIndex,
        'gnbId': gnbId,
        'rsrpSs': rsrpSs,
        'rsrqSs': rsrqSs,
        'sinrSs': sinrSs,
      };
}

/// eSIM configuration.
class ESimConfig {
  final String eid; // 32-digit EID
  final List<ESimProfile> profiles;

  const ESimConfig({
    this.eid = '',
    this.profiles = const [],
  });

  ESimConfig copyWith({
    String? eid,
    List<ESimProfile>? profiles,
  }) {
    return ESimConfig(
      eid: eid ?? this.eid,
      profiles: profiles ?? this.profiles,
    );
  }

  Map<String, dynamic> toJson() => {
        'eid': eid,
        'profiles': profiles.map((p) => p.toJson()).toList(),
      };
}

/// A single eSIM profile entry.
class ESimProfile {
  final String iccid;
  final String nickname;
  final String operatorName;
  final bool isActive;

  const ESimProfile({
    this.iccid = '',
    this.nickname = '',
    this.operatorName = '',
    this.isActive = false,
  });

  ESimProfile copyWith({
    String? iccid,
    String? nickname,
    String? operatorName,
    bool? isActive,
  }) {
    return ESimProfile(
      iccid: iccid ?? this.iccid,
      nickname: nickname ?? this.nickname,
      operatorName: operatorName ?? this.operatorName,
      isActive: isActive ?? this.isActive,
    );
  }

  Map<String, dynamic> toJson() => {
        'iccid': iccid,
        'nickname': nickname,
        'operatorName': operatorName,
        'isActive': isActive,
      };
}

/// Operator preset definition.
class OperatorPreset {
  final String name;
  final String mcc;
  final String mnc;
  final String operatorName;
  final String countryIso;
  final String region;

  const OperatorPreset({
    required this.name,
    required this.mcc,
    required this.mnc,
    required this.operatorName,
    required this.countryIso,
    required this.region,
  });

  String get operatorCode => '$mcc$mnc';
}

// ─────────────────────────────────────────────────────────────────────────────
// Validators
// ─────────────────────────────────────────────────────────────────────────────

/// Validates MCC (Mobile Country Code) — exactly 3 digits.
class MccValidator {
  static String? validate(String? value) {
    if (value == null || value.isEmpty) return null;
    if (!RegExp(r'^\d{3}$').hasMatch(value)) {
      return 'MCC 必须为 3 位数字';
    }
    return null;
  }
}

/// Validates MNC (Mobile Network Code) — 2 or 3 digits.
class MncValidator {
  static String? validate(String? value) {
    if (value == null || value.isEmpty) return null;
    if (!RegExp(r'^\d{2,3}$').hasMatch(value)) {
      return 'MNC 必须为 2-3 位数字';
    }
    return null;
  }
}

/// Validates phone number format.
class PhoneNumberValidator {
  static String? validate(String? value) {
    if (value == null || value.isEmpty) return null;
    // Allow + prefix, digits, spaces, dashes
    if (!RegExp(r'^\+?[\d\s\-]{7,20}$').hasMatch(value)) {
      return '电话号码格式无效';
    }
    return null;
  }
}

// ─────────────────────────────────────────────────────────────────────────────
// Operator Presets Data
// ─────────────────────────────────────────────────────────────────────────────

const List<OperatorPreset> _operatorPresets = [
  // China
  OperatorPreset(name: '中国移动', mcc: '460', mnc: '00', operatorName: 'CMCC', countryIso: 'cn', region: '中国'),
  OperatorPreset(name: '中国移动 (TD)', mcc: '460', mnc: '02', operatorName: 'CMCC', countryIso: 'cn', region: '中国'),
  OperatorPreset(name: '中国移动 (5G)', mcc: '460', mnc: '15', operatorName: 'CMCC', countryIso: 'cn', region: '中国'),
  OperatorPreset(name: '中国联通', mcc: '460', mnc: '01', operatorName: 'China Unicom', countryIso: 'cn', region: '中国'),
  OperatorPreset(name: '中国联通 (WCDMA)', mcc: '460', mnc: '06', operatorName: 'China Unicom', countryIso: 'cn', region: '中国'),
  OperatorPreset(name: '中国电信', mcc: '460', mnc: '03', operatorName: 'China Telecom', countryIso: 'cn', region: '中国'),
  OperatorPreset(name: '中国电信 (LTE)', mcc: '460', mnc: '11', operatorName: 'China Telecom', countryIso: 'cn', region: '中国'),
  OperatorPreset(name: '中国广电', mcc: '460', mnc: '15', operatorName: 'CBN', countryIso: 'cn', region: '中国'),
  // United States
  OperatorPreset(name: 'AT&T', mcc: '310', mnc: '410', operatorName: 'AT&T', countryIso: 'us', region: 'US'),
  OperatorPreset(name: 'T-Mobile US', mcc: '310', mnc: '260', operatorName: 'T-Mobile', countryIso: 'us', region: 'US'),
  OperatorPreset(name: 'Verizon', mcc: '311', mnc: '480', operatorName: 'Verizon', countryIso: 'us', region: 'US'),
  OperatorPreset(name: 'US Cellular', mcc: '311', mnc: '580', operatorName: 'US Cellular', countryIso: 'us', region: 'US'),
  // Japan
  OperatorPreset(name: 'NTT docomo', mcc: '440', mnc: '10', operatorName: 'NTT DOCOMO', countryIso: 'jp', region: '日本'),
  OperatorPreset(name: 'SoftBank', mcc: '440', mnc: '20', operatorName: 'SoftBank', countryIso: 'jp', region: '日本'),
  OperatorPreset(name: 'au (KDDI)', mcc: '440', mnc: '50', operatorName: 'KDDI', countryIso: 'jp', region: '日本'),
  OperatorPreset(name: 'Rakuten Mobile', mcc: '440', mnc: '11', operatorName: 'Rakuten', countryIso: 'jp', region: '日本'),
  // South Korea
  OperatorPreset(name: 'SK Telecom', mcc: '450', mnc: '05', operatorName: 'SKTelecom', countryIso: 'kr', region: '韩国'),
  OperatorPreset(name: 'KT', mcc: '450', mnc: '08', operatorName: 'KT', countryIso: 'kr', region: '韩国'),
  OperatorPreset(name: 'LG U+', mcc: '450', mnc: '06', operatorName: 'LG U+', countryIso: 'kr', region: '韩国'),
  // United Kingdom
  OperatorPreset(name: 'Vodafone UK', mcc: '234', mnc: '15', operatorName: 'Vodafone', countryIso: 'gb', region: 'UK'),
  OperatorPreset(name: 'EE (BT)', mcc: '234', mnc: '30', operatorName: 'EE', countryIso: 'gb', region: 'UK'),
  OperatorPreset(name: 'Three UK', mcc: '234', mnc: '20', operatorName: '3', countryIso: 'gb', region: 'UK'),
  OperatorPreset(name: 'O2 UK', mcc: '234', mnc: '10', operatorName: 'O2', countryIso: 'gb', region: 'UK'),
  // Germany
  OperatorPreset(name: 'Telekom DE', mcc: '262', mnc: '01', operatorName: 'Telekom.de', countryIso: 'de', region: 'DE'),
  OperatorPreset(name: 'Vodafone DE', mcc: '262', mnc: '02', operatorName: 'Vodafone.de', countryIso: 'de', region: 'DE'),
  OperatorPreset(name: 'O2 DE', mcc: '262', mnc: '07', operatorName: 'o2-de', countryIso: 'de', region: 'DE'),
  // India
  OperatorPreset(name: 'Jio', mcc: '405', mnc: '872', operatorName: 'Jio', countryIso: 'in', region: 'IN'),
  OperatorPreset(name: 'Airtel', mcc: '404', mnc: '10', operatorName: 'AirTel', countryIso: 'in', region: 'IN'),
  OperatorPreset(name: 'Vi (Vodafone Idea)', mcc: '404', mnc: '20', operatorName: 'Vi', countryIso: 'in', region: 'IN'),
  // Hong Kong
  OperatorPreset(name: '3 HK', mcc: '454', mnc: '03', operatorName: '3 HK', countryIso: 'hk', region: '香港'),
  OperatorPreset(name: 'CSL', mcc: '454', mnc: '00', operatorName: 'CSL', countryIso: 'hk', region: '香港'),
  OperatorPreset(name: 'SmarTone', mcc: '454', mnc: '06', operatorName: 'SmarTone', countryIso: 'hk', region: '香港'),
  // Taiwan
  OperatorPreset(name: '中華電信', mcc: '466', mnc: '92', operatorName: 'Chunghwa', countryIso: 'tw', region: '台湾'),
  OperatorPreset(name: '遠傳電信', mcc: '466', mnc: '01', operatorName: 'FarEasTone', countryIso: 'tw', region: '台湾'),
  OperatorPreset(name: '台灣大哥大', mcc: '466', mnc: '97', operatorName: 'TWM', countryIso: 'tw', region: '台湾'),
];

/// Network type constants matching TelephonyManager.NETWORK_TYPE_*
const Map<int, String> _networkTypes = {
  0: 'UNKNOWN',
  1: 'GPRS',
  2: 'EDGE',
  3: 'UMTS',
  4: 'CDMA',
  5: 'EVDO_0',
  6: 'EVDO_A',
  7: '1xRTT',
  8: 'HSDPA',
  9: 'HSUPA',
  10: 'HSPA',
  11: 'iDEN',
  12: 'EVDO_B',
  13: 'LTE',
  14: 'eHRPD',
  15: 'HSPA+',
  18: 'GSM',
  19: 'TD-SCDMA',
  20: 'NR (5G)',
};

/// Common 5G NR bands with descriptions for multi-select.
class NrBandInfo {
  final int band;
  final String label;
  final String frequency;

  const NrBandInfo({
    required this.band,
    required this.label,
    required this.frequency,
  });
}

const List<NrBandInfo> _availableNrBands = [
  NrBandInfo(band: 1, label: 'n1', frequency: '2100 MHz (FDD)'),
  NrBandInfo(band: 2, label: 'n2', frequency: '1900 MHz (FDD)'),
  NrBandInfo(band: 3, label: 'n3', frequency: '1800 MHz (FDD)'),
  NrBandInfo(band: 5, label: 'n5', frequency: '850 MHz (FDD)'),
  NrBandInfo(band: 7, label: 'n7', frequency: '2600 MHz (FDD)'),
  NrBandInfo(band: 8, label: 'n8', frequency: '900 MHz (FDD)'),
  NrBandInfo(band: 12, label: 'n12', frequency: '700 MHz (FDD)'),
  NrBandInfo(band: 20, label: 'n20', frequency: '800 MHz (FDD)'),
  NrBandInfo(band: 25, label: 'n25', frequency: '1900 MHz (FDD)'),
  NrBandInfo(band: 28, label: 'n28', frequency: '700 MHz (FDD)'),
  NrBandInfo(band: 38, label: 'n38', frequency: '2600 MHz (TDD)'),
  NrBandInfo(band: 40, label: 'n40', frequency: '2300 MHz (TDD)'),
  NrBandInfo(band: 41, label: 'n41', frequency: '2500 MHz (TDD)'),
  NrBandInfo(band: 66, label: 'n66', frequency: '1700/2100 MHz (FDD)'),
  NrBandInfo(band: 71, label: 'n71', frequency: '600 MHz (FDD)'),
  NrBandInfo(band: 77, label: 'n77', frequency: '3.3-4.2 GHz (TDD)'),
  NrBandInfo(band: 78, label: 'n78', frequency: '3.3-3.8 GHz (TDD)'),
  NrBandInfo(band: 79, label: 'n79', frequency: '4.4-5.0 GHz (TDD)'),
  NrBandInfo(band: 257, label: 'n257', frequency: '28 GHz (mmWave)'),
  NrBandInfo(band: 258, label: 'n258', frequency: '26 GHz (mmWave)'),
  NrBandInfo(band: 260, label: 'n260', frequency: '39 GHz (mmWave)'),
  NrBandInfo(band: 261, label: 'n261', frequency: '28 GHz (mmWave)'),
];

// ─────────────────────────────────────────────────────────────────────────────
// State Management (Riverpod)
// ─────────────────────────────────────────────────────────────────────────────

/// State for the SIM Mask page.
class SimMaskState {
  final int activeSlot; // 0 or 1
  final bool dualSimEnabled;
  final SimSlotConfig slot0;
  final SimSlotConfig slot1;
  final bool fiveGEnabled;
  final FiveGNrConfig fiveGConfig;
  final bool eSimEnabled;
  final ESimConfig eSimConfig;

  const SimMaskState({
    this.activeSlot = 0,
    this.dualSimEnabled = false,
    this.slot0 = const SimSlotConfig(),
    this.slot1 = const SimSlotConfig(),
    this.fiveGEnabled = false,
    this.fiveGConfig = const FiveGNrConfig(),
    this.eSimEnabled = false,
    this.eSimConfig = const ESimConfig(),
  });

  SimMaskState copyWith({
    int? activeSlot,
    bool? dualSimEnabled,
    SimSlotConfig? slot0,
    SimSlotConfig? slot1,
    bool? fiveGEnabled,
    FiveGNrConfig? fiveGConfig,
    bool? eSimEnabled,
    ESimConfig? eSimConfig,
  }) {
    return SimMaskState(
      activeSlot: activeSlot ?? this.activeSlot,
      dualSimEnabled: dualSimEnabled ?? this.dualSimEnabled,
      slot0: slot0 ?? this.slot0,
      slot1: slot1 ?? this.slot1,
      fiveGEnabled: fiveGEnabled ?? this.fiveGEnabled,
      fiveGConfig: fiveGConfig ?? this.fiveGConfig,
      eSimEnabled: eSimEnabled ?? this.eSimEnabled,
      eSimConfig: eSimConfig ?? this.eSimConfig,
    );
  }

  /// Get the config for the currently active slot.
  SimSlotConfig get activeSlotConfig => activeSlot == 0 ? slot0 : slot1;
}

class SimMaskNotifier extends StateNotifier<SimMaskState> {
  SimMaskNotifier() : super(const SimMaskState());

  void setActiveSlot(int slot) {
    state = state.copyWith(activeSlot: slot);
  }

  void setDualSimEnabled(bool enabled) {
    state = state.copyWith(dualSimEnabled: enabled);
  }

  void updateSlot(int slot, SimSlotConfig config) {
    if (slot == 0) {
      state = state.copyWith(slot0: config);
    } else {
      state = state.copyWith(slot1: config);
    }
  }

  void setFiveGEnabled(bool enabled) {
    state = state.copyWith(fiveGEnabled: enabled);
  }

  void updateFiveGConfig(FiveGNrConfig config) {
    state = state.copyWith(fiveGConfig: config);
  }

  void toggleNrBand(int band) {
    final current = [...state.fiveGConfig.selectedBands];
    if (current.contains(band)) {
      current.remove(band);
    } else {
      current.add(band);
    }
    state = state.copyWith(
      fiveGConfig: state.fiveGConfig.copyWith(selectedBands: current),
    );
  }

  void setESimEnabled(bool enabled) {
    state = state.copyWith(eSimEnabled: enabled);
  }

  void updateESimConfig(ESimConfig config) {
    state = state.copyWith(eSimConfig: config);
  }

  /// Apply an operator preset to the currently active slot.
  void applyPreset(OperatorPreset preset) {
    final updatedSlot = (state.activeSlot == 0 ? state.slot0 : state.slot1).copyWith(
      mcc: preset.mcc,
      mnc: preset.mnc,
      operatorName: preset.operatorName,
      countryIso: preset.countryIso,
    );
    updateSlot(state.activeSlot, updatedSlot);
  }

  /// Add an eSIM profile.
  void addESimProfile(ESimProfile profile) {
    final profiles = [...state.eSimConfig.profiles, profile];
    state = state.copyWith(eSimConfig: state.eSimConfig.copyWith(profiles: profiles));
  }

  /// Remove an eSIM profile by index.
  void removeESimProfile(int index) {
    final profiles = [...state.eSimConfig.profiles]..removeAt(index);
    state = state.copyWith(eSimConfig: state.eSimConfig.copyWith(profiles: profiles));
  }

  /// Toggle eSIM profile active state.
  void toggleESimProfileActive(int index) {
    final profiles = [...state.eSimConfig.profiles];
    profiles[index] = profiles[index].copyWith(isActive: !profiles[index].isActive);
    state = state.copyWith(eSimConfig: state.eSimConfig.copyWith(profiles: profiles));
  }
}

final simMaskProvider = StateNotifierProvider<SimMaskNotifier, SimMaskState>(
  (ref) => SimMaskNotifier(),
);


// ─────────────────────────────────────────────────────────────────────────────
// SimMaskPage Widget
// ─────────────────────────────────────────────────────────────────────────────

/// SIM/eSIM/5G NR configuration page.
///
/// Provides dual-SIM slot configuration with independent fields per slot,
/// carrier selection dropdown, separate MCC/MNC validation, phone number
/// spoofing, 5G NR band multi-select, and eSIM profile management.
///
/// Validates: Requirements 14.2, 14.9, 14.10
class SimMaskPage extends ConsumerStatefulWidget {
  const SimMaskPage({super.key});

  @override
  ConsumerState<SimMaskPage> createState() => _SimMaskPageState();
}

class _SimMaskPageState extends ConsumerState<SimMaskPage>
    with SingleTickerProviderStateMixin {
  late TabController _slotTabController;
  final _formKey = GlobalKey<FormState>();

  // Controllers for SIM slot fields (slot 0)
  final _slot0MccCtrl = TextEditingController();
  final _slot0MncCtrl = TextEditingController();
  final _slot0OperatorNameCtrl = TextEditingController();
  final _slot0CountryIsoCtrl = TextEditingController();
  final _slot0IccidCtrl = TextEditingController();
  final _slot0ImsiCtrl = TextEditingController();
  final _slot0PhoneCtrl = TextEditingController();

  // Controllers for SIM slot fields (slot 1)
  final _slot1MccCtrl = TextEditingController();
  final _slot1MncCtrl = TextEditingController();
  final _slot1OperatorNameCtrl = TextEditingController();
  final _slot1CountryIsoCtrl = TextEditingController();
  final _slot1IccidCtrl = TextEditingController();
  final _slot1ImsiCtrl = TextEditingController();
  final _slot1PhoneCtrl = TextEditingController();

  // Controllers for 5G NR fields
  final _ssbIndexCtrl = TextEditingController();
  final _gnbIdCtrl = TextEditingController();
  final _rsrpSsCtrl = TextEditingController();
  final _rsrqSsCtrl = TextEditingController();
  final _sinrSsCtrl = TextEditingController();

  // Controllers for eSIM fields
  final _eidCtrl = TextEditingController();

  @override
  void initState() {
    super.initState();
    _slotTabController = TabController(length: 2, vsync: this);
    _slotTabController.addListener(() {
      if (!_slotTabController.indexIsChanging) {
        ref.read(simMaskProvider.notifier).setActiveSlot(_slotTabController.index);
      }
    });
  }

  @override
  void dispose() {
    _slotTabController.dispose();
    _slot0MccCtrl.dispose();
    _slot0MncCtrl.dispose();
    _slot0OperatorNameCtrl.dispose();
    _slot0CountryIsoCtrl.dispose();
    _slot0IccidCtrl.dispose();
    _slot0ImsiCtrl.dispose();
    _slot0PhoneCtrl.dispose();
    _slot1MccCtrl.dispose();
    _slot1MncCtrl.dispose();
    _slot1OperatorNameCtrl.dispose();
    _slot1CountryIsoCtrl.dispose();
    _slot1IccidCtrl.dispose();
    _slot1ImsiCtrl.dispose();
    _slot1PhoneCtrl.dispose();
    _ssbIndexCtrl.dispose();
    _gnbIdCtrl.dispose();
    _rsrpSsCtrl.dispose();
    _rsrqSsCtrl.dispose();
    _sinrSsCtrl.dispose();
    _eidCtrl.dispose();
    super.dispose();
  }

  /// Sync text controllers with state when state changes externally (e.g. preset applied).
  void _syncControllersFromState(SimMaskState state) {
    final slot0 = state.slot0;
    _setIfDifferent(_slot0MccCtrl, slot0.mcc);
    _setIfDifferent(_slot0MncCtrl, slot0.mnc);
    _setIfDifferent(_slot0OperatorNameCtrl, slot0.operatorName);
    _setIfDifferent(_slot0CountryIsoCtrl, slot0.countryIso);
    _setIfDifferent(_slot0IccidCtrl, slot0.iccid);
    _setIfDifferent(_slot0ImsiCtrl, slot0.imsi);
    _setIfDifferent(_slot0PhoneCtrl, slot0.phoneNumber);

    final slot1 = state.slot1;
    _setIfDifferent(_slot1MccCtrl, slot1.mcc);
    _setIfDifferent(_slot1MncCtrl, slot1.mnc);
    _setIfDifferent(_slot1OperatorNameCtrl, slot1.operatorName);
    _setIfDifferent(_slot1CountryIsoCtrl, slot1.countryIso);
    _setIfDifferent(_slot1IccidCtrl, slot1.iccid);
    _setIfDifferent(_slot1ImsiCtrl, slot1.imsi);
    _setIfDifferent(_slot1PhoneCtrl, slot1.phoneNumber);

    final nr = state.fiveGConfig;
    _setIfDifferent(_ssbIndexCtrl, nr.ssbIndex.toString());
    _setIfDifferent(_gnbIdCtrl, nr.gnbId.toString());
    _setIfDifferent(_rsrpSsCtrl, nr.rsrpSs.toString());
    _setIfDifferent(_rsrqSsCtrl, nr.rsrqSs.toString());
    _setIfDifferent(_sinrSsCtrl, nr.sinrSs.toString());

    _setIfDifferent(_eidCtrl, state.eSimConfig.eid);
  }

  void _setIfDifferent(TextEditingController ctrl, String value) {
    if (ctrl.text != value) {
      ctrl.text = value;
    }
  }

  @override
  Widget build(BuildContext context) {
    final state = ref.watch(simMaskProvider);
    // Sync controllers when state changes (e.g. from preset application)
    WidgetsBinding.instance.addPostFrameCallback((_) {
      _syncControllersFromState(state);
    });

    final theme = Theme.of(context);
    final colorScheme = theme.colorScheme;

    return Scaffold(
      appBar: AppBar(
        title: const Text('SIM 伪装'),
        actions: [
          IconButton(
            icon: const Icon(Icons.playlist_add_outlined),
            tooltip: '运营商预设',
            onPressed: () => _showOperatorPresetsSheet(context),
          ),
          IconButton(
            icon: const Icon(Icons.save_outlined),
            tooltip: '保存配置',
            onPressed: _saveConfig,
          ),
        ],
      ),
      body: SafeArea(
        child: Form(
          key: _formKey,
          child: SingleChildScrollView(
            padding: const EdgeInsets.symmetric(horizontal: 16, vertical: 8),
            child: Column(
              crossAxisAlignment: CrossAxisAlignment.start,
              children: [
                // Carrier Selection Dropdown
                _buildCarrierSelectionDropdown(state, theme, colorScheme),
                const SizedBox(height: 16),

                // Dual-SIM toggle
                _buildDualSimToggle(state, theme, colorScheme),
                const SizedBox(height: 16),

                // SIM Slot Tabs
                _buildSlotTabs(state, theme, colorScheme),
                const SizedBox(height: 16),

                // SIM Slot Configuration Fields
                _buildSlotConfigSection(state, theme, colorScheme),
                const SizedBox(height: 24),

                // 5G NR Section
                _buildFiveGSection(state, theme, colorScheme),
                const SizedBox(height: 24),

                // eSIM Section
                _buildESimSection(state, theme, colorScheme),
                const SizedBox(height: 32),
              ],
            ),
          ),
        ),
      ),
    );
  }

  // ───────────────────────────────────────────────────────────────────────────
  // Carrier Selection Dropdown
  // ───────────────────────────────────────────────────────────────────────────

  Widget _buildCarrierSelectionDropdown(
    SimMaskState state,
    ThemeData theme,
    ColorScheme colorScheme,
  ) {
    final currentSlot = state.activeSlotConfig;
    // Find matching preset for current MCC+MNC
    final matchingPreset = _operatorPresets.where(
      (p) => p.mcc == currentSlot.mcc && p.mnc == currentSlot.mnc,
    );

    return Card(
      child: Padding(
        padding: const EdgeInsets.all(16),
        child: Column(
          crossAxisAlignment: CrossAxisAlignment.start,
          children: [
            Row(
              children: [
                Icon(Icons.cell_tower_outlined, color: colorScheme.primary, size: 20),
                const SizedBox(width: 8),
                Text('快速选择运营商', style: theme.textTheme.titleMedium),
              ],
            ),
            const SizedBox(height: 12),
            DropdownButtonFormField<OperatorPreset>(
              value: matchingPreset.isNotEmpty ? matchingPreset.first : null,
              decoration: InputDecoration(
                labelText: '运营商',
                hintText: '选择运营商预设',
                prefixIcon: const Icon(Icons.sim_card_outlined),
                border: const OutlineInputBorder(),
                contentPadding: const EdgeInsets.symmetric(
                  horizontal: 16,
                  vertical: 14,
                ),
              ),
              isExpanded: true,
              items: _operatorPresets.map((preset) {
                return DropdownMenuItem<OperatorPreset>(
                  value: preset,
                  child: Text(
                    '${preset.name} (${preset.operatorCode})',
                    overflow: TextOverflow.ellipsis,
                  ),
                );
              }).toList(),
              onChanged: (preset) {
                if (preset != null) {
                  ref.read(simMaskProvider.notifier).applyPreset(preset);
                }
              },
            ),
          ],
        ),
      ),
    );
  }

  // ───────────────────────────────────────────────────────────────────────────
  // Dual-SIM Toggle
  // ───────────────────────────────────────────────────────────────────────────

  Widget _buildDualSimToggle(SimMaskState state, ThemeData theme, ColorScheme colorScheme) {
    return Card(
      child: Padding(
        padding: const EdgeInsets.symmetric(horizontal: 16, vertical: 8),
        child: Row(
          children: [
            Icon(Icons.sim_card_outlined, color: colorScheme.primary),
            const SizedBox(width: 12),
            Expanded(
              child: Column(
                crossAxisAlignment: CrossAxisAlignment.start,
                children: [
                  Text('双卡模式', style: theme.textTheme.titleSmall),
                  Text(
                    '启用后可独立配置两个 SIM 卡槽',
                    style: theme.textTheme.bodySmall?.copyWith(
                      color: colorScheme.onSurfaceVariant,
                    ),
                  ),
                ],
              ),
            ),
            Switch(
              value: state.dualSimEnabled,
              onChanged: (v) {
                ref.read(simMaskProvider.notifier).setDualSimEnabled(v);
              },
            ),
          ],
        ),
      ),
    );
  }

  // ───────────────────────────────────────────────────────────────────────────
  // Slot Tabs
  // ───────────────────────────────────────────────────────────────────────────

  Widget _buildSlotTabs(SimMaskState state, ThemeData theme, ColorScheme colorScheme) {
    return Card(
      child: Padding(
        padding: const EdgeInsets.all(8),
        child: TabBar(
          controller: _slotTabController,
          tabs: [
            Tab(
              icon: const Icon(Icons.sim_card, size: 18),
              text: 'SIM 1 (Slot 0)',
            ),
            Tab(
              icon: Icon(
                Icons.sim_card_outlined,
                size: 18,
                color: state.dualSimEnabled ? null : colorScheme.onSurface.withValues(alpha: 0.38),
              ),
              text: 'SIM 2 (Slot 1)',
            ),
          ],
          indicatorSize: TabBarIndicatorSize.tab,
          dividerColor: Colors.transparent,
          // Disable slot 1 tab if dual-SIM is off
          onTap: (index) {
            if (index == 1 && !state.dualSimEnabled) {
              _slotTabController.animateTo(0);
              ScaffoldMessenger.of(context).showSnackBar(
                const SnackBar(content: Text('请先启用双卡模式')),
              );
            }
          },
        ),
      ),
    );
  }

  // ───────────────────────────────────────────────────────────────────────────
  // SIM Slot Configuration Fields
  // ───────────────────────────────────────────────────────────────────────────

  Widget _buildSlotConfigSection(SimMaskState state, ThemeData theme, ColorScheme colorScheme) {
    final isSlot0 = state.activeSlot == 0;
    final slotConfig = isSlot0 ? state.slot0 : state.slot1;

    final mccCtrl = isSlot0 ? _slot0MccCtrl : _slot1MccCtrl;
    final mncCtrl = isSlot0 ? _slot0MncCtrl : _slot1MncCtrl;
    final operatorNameCtrl = isSlot0 ? _slot0OperatorNameCtrl : _slot1OperatorNameCtrl;
    final countryIsoCtrl = isSlot0 ? _slot0CountryIsoCtrl : _slot1CountryIsoCtrl;
    final iccidCtrl = isSlot0 ? _slot0IccidCtrl : _slot1IccidCtrl;
    final imsiCtrl = isSlot0 ? _slot0ImsiCtrl : _slot1ImsiCtrl;
    final phoneCtrl = isSlot0 ? _slot0PhoneCtrl : _slot1PhoneCtrl;

    return Card(
      child: Padding(
        padding: const EdgeInsets.all(16),
        child: Column(
          crossAxisAlignment: CrossAxisAlignment.start,
          children: [
            Row(
              children: [
                Icon(Icons.settings_cell_outlined, color: colorScheme.primary, size: 20),
                const SizedBox(width: 8),
                Text(
                  'Slot ${state.activeSlot} 配置',
                  style: theme.textTheme.titleMedium,
                ),
                const Spacer(),
                TextButton.icon(
                  icon: const Icon(Icons.auto_fix_high, size: 16),
                  label: const Text('预设'),
                  onPressed: () => _showOperatorPresetsSheet(context),
                ),
              ],
            ),
            const SizedBox(height: 16),

            // MCC and MNC — separate fields with individual validation
            Row(
              crossAxisAlignment: CrossAxisAlignment.start,
              children: [
                Expanded(
                  flex: 3,
                  child: TextFormField(
                    controller: mccCtrl,
                    decoration: const InputDecoration(
                      labelText: 'MCC',
                      hintText: '460',
                      helperText: '国家代码 (3位)',
                      border: OutlineInputBorder(),
                      counterText: '',
                      contentPadding: EdgeInsets.symmetric(
                        horizontal: 12,
                        vertical: 14,
                      ),
                    ),
                    keyboardType: TextInputType.number,
                    maxLength: 3,
                    inputFormatters: [
                      FilteringTextInputFormatter.digitsOnly,
                      LengthLimitingTextInputFormatter(3),
                    ],
                    validator: MccValidator.validate,
                    onChanged: (v) => _updateSlotField(state.activeSlot, mcc: v),
                  ),
                ),
                const SizedBox(width: 12),
                Expanded(
                  flex: 3,
                  child: TextFormField(
                    controller: mncCtrl,
                    decoration: const InputDecoration(
                      labelText: 'MNC',
                      hintText: '00',
                      helperText: '网络代码 (2-3位)',
                      border: OutlineInputBorder(),
                      counterText: '',
                      contentPadding: EdgeInsets.symmetric(
                        horizontal: 12,
                        vertical: 14,
                      ),
                    ),
                    keyboardType: TextInputType.number,
                    maxLength: 3,
                    inputFormatters: [
                      FilteringTextInputFormatter.digitsOnly,
                      LengthLimitingTextInputFormatter(3),
                    ],
                    validator: MncValidator.validate,
                    onChanged: (v) => _updateSlotField(state.activeSlot, mnc: v),
                  ),
                ),
                const SizedBox(width: 12),
                Expanded(
                  flex: 4,
                  child: TextFormField(
                    controller: countryIsoCtrl,
                    decoration: const InputDecoration(
                      labelText: '国家 (ISO)',
                      hintText: 'cn',
                      helperText: 'ISO 3166-1 alpha-2',
                      border: OutlineInputBorder(),
                      counterText: '',
                      contentPadding: EdgeInsets.symmetric(
                        horizontal: 12,
                        vertical: 14,
                      ),
                    ),
                    maxLength: 2,
                    inputFormatters: [
                      FilteringTextInputFormatter.allow(RegExp(r'[a-zA-Z]')),
                      LengthLimitingTextInputFormatter(2),
                    ],
                    onChanged: (v) => _updateSlotField(
                      state.activeSlot,
                      countryIso: v.toLowerCase(),
                    ),
                  ),
                ),
              ],
            ),
            const SizedBox(height: 16),

            // Operator Name
            TextFormField(
              controller: operatorNameCtrl,
              decoration: const InputDecoration(
                labelText: '运营商名称',
                hintText: '例: CMCC / China Mobile',
                border: OutlineInputBorder(),
                prefixIcon: Icon(Icons.business_outlined),
                contentPadding: EdgeInsets.symmetric(
                  horizontal: 12,
                  vertical: 14,
                ),
              ),
              onChanged: (v) => _updateSlotField(state.activeSlot, operatorName: v),
            ),
            const SizedBox(height: 16),

            // ICCID
            TextFormField(
              controller: iccidCtrl,
              decoration: const InputDecoration(
                labelText: 'ICCID',
                hintText: '19-20 位数字',
                helperText: 'SIM 卡序列号',
                border: OutlineInputBorder(),
                prefixIcon: Icon(Icons.credit_card_outlined),
                contentPadding: EdgeInsets.symmetric(
                  horizontal: 12,
                  vertical: 14,
                ),
              ),
              keyboardType: TextInputType.number,
              inputFormatters: [
                FilteringTextInputFormatter.digitsOnly,
                LengthLimitingTextInputFormatter(20),
              ],
              validator: (v) {
                if (v == null || v.isEmpty) return null;
                if (v.length < 19 || v.length > 20) return 'ICCID 必须为 19-20 位';
                return null;
              },
              onChanged: (v) => _updateSlotField(state.activeSlot, iccid: v),
            ),
            const SizedBox(height: 16),

            // IMSI
            TextFormField(
              controller: imsiCtrl,
              decoration: const InputDecoration(
                labelText: 'IMSI',
                hintText: '15 位数字',
                helperText: '国际移动用户识别码',
                border: OutlineInputBorder(),
                prefixIcon: Icon(Icons.perm_identity_outlined),
                contentPadding: EdgeInsets.symmetric(
                  horizontal: 12,
                  vertical: 14,
                ),
              ),
              keyboardType: TextInputType.number,
              inputFormatters: [
                FilteringTextInputFormatter.digitsOnly,
                LengthLimitingTextInputFormatter(15),
              ],
              validator: (v) {
                if (v == null || v.isEmpty) return null;
                if (v.length != 15) return 'IMSI 必须为 15 位数字';
                return null;
              },
              onChanged: (v) => _updateSlotField(state.activeSlot, imsi: v),
            ),
            const SizedBox(height: 16),

            // Phone Number
            TextFormField(
              controller: phoneCtrl,
              decoration: const InputDecoration(
                labelText: '电话号码',
                hintText: '例: +8613800138000',
                helperText: '伪装的电话号码',
                border: OutlineInputBorder(),
                prefixIcon: Icon(Icons.phone_outlined),
                contentPadding: EdgeInsets.symmetric(
                  horizontal: 12,
                  vertical: 14,
                ),
              ),
              keyboardType: TextInputType.phone,
              validator: PhoneNumberValidator.validate,
              onChanged: (v) => _updateSlotField(state.activeSlot, phoneNumber: v),
            ),
            const SizedBox(height: 16),

            // Network Type Dropdown
            _buildNetworkTypeDropdown(state, slotConfig, theme, colorScheme),
            const SizedBox(height: 16),

            // Signal Strength Slider
            _buildSignalStrengthSlider(state, slotConfig, theme, colorScheme),
          ],
        ),
      ),
    );
  }

  Widget _buildNetworkTypeDropdown(
    SimMaskState state,
    SimSlotConfig slotConfig,
    ThemeData theme,
    ColorScheme colorScheme,
  ) {
    return DropdownButtonFormField<int>(
      value: slotConfig.networkType,
      decoration: InputDecoration(
        labelText: '网络类型',
        border: const OutlineInputBorder(),
        prefixIcon: const Icon(Icons.signal_cellular_alt_outlined),
        contentPadding: const EdgeInsets.symmetric(horizontal: 12, vertical: 14),
      ),
      items: _networkTypes.entries.map((entry) {
        return DropdownMenuItem<int>(
          value: entry.key,
          child: Text(entry.value),
        );
      }).toList(),
      onChanged: (value) {
        if (value != null) {
          _updateSlotField(state.activeSlot, networkType: value);
        }
      },
    );
  }

  Widget _buildSignalStrengthSlider(
    SimMaskState state,
    SimSlotConfig slotConfig,
    ThemeData theme,
    ColorScheme colorScheme,
  ) {
    return Column(
      crossAxisAlignment: CrossAxisAlignment.start,
      children: [
        Row(
          children: [
            Text(
              '信号强度',
              style: theme.textTheme.bodyMedium?.copyWith(
                color: colorScheme.onSurfaceVariant,
              ),
            ),
            const Spacer(),
            Container(
              padding: const EdgeInsets.symmetric(horizontal: 8, vertical: 4),
              decoration: BoxDecoration(
                color: colorScheme.primaryContainer,
                borderRadius: BorderRadius.circular(8),
              ),
              child: Text(
                '${slotConfig.signalStrength} dBm',
                style: theme.textTheme.labelMedium?.copyWith(
                  color: colorScheme.onPrimaryContainer,
                  fontWeight: FontWeight.w600,
                ),
              ),
            ),
          ],
        ),
        const SizedBox(height: 4),
        Slider(
          value: slotConfig.signalStrength.toDouble(),
          min: -120,
          max: -50,
          divisions: 70,
          label: '${slotConfig.signalStrength} dBm',
          onChanged: (v) {
            _updateSlotField(state.activeSlot, signalStrength: v.round());
          },
        ),
        Row(
          mainAxisAlignment: MainAxisAlignment.spaceBetween,
          children: [
            Text('弱 (-120)', style: theme.textTheme.labelSmall),
            Text('强 (-50)', style: theme.textTheme.labelSmall),
          ],
        ),
      ],
    );
  }

  void _updateSlotField(
    int slot, {
    String? mcc,
    String? mnc,
    String? operatorName,
    String? countryIso,
    String? iccid,
    String? imsi,
    String? phoneNumber,
    int? networkType,
    int? signalStrength,
  }) {
    final notifier = ref.read(simMaskProvider.notifier);
    final currentConfig = slot == 0
        ? ref.read(simMaskProvider).slot0
        : ref.read(simMaskProvider).slot1;

    notifier.updateSlot(
      slot,
      currentConfig.copyWith(
        mcc: mcc,
        mnc: mnc,
        operatorName: operatorName,
        countryIso: countryIso,
        iccid: iccid,
        imsi: imsi,
        phoneNumber: phoneNumber,
        networkType: networkType,
        signalStrength: signalStrength,
      ),
    );
  }


  // ───────────────────────────────────────────────────────────────────────────
  // 5G NR Section with Band Multi-Select
  // ───────────────────────────────────────────────────────────────────────────

  Widget _buildFiveGSection(SimMaskState state, ThemeData theme, ColorScheme colorScheme) {
    return Card(
      child: Padding(
        padding: const EdgeInsets.all(16),
        child: Column(
          crossAxisAlignment: CrossAxisAlignment.start,
          children: [
            Row(
              children: [
                Icon(Icons.five_g_outlined, color: colorScheme.tertiary, size: 20),
                const SizedBox(width: 8),
                Text('5G NR 配置', style: theme.textTheme.titleMedium),
                const Spacer(),
                Switch(
                  value: state.fiveGEnabled,
                  onChanged: (v) {
                    ref.read(simMaskProvider.notifier).setFiveGEnabled(v);
                  },
                ),
              ],
            ),
            if (state.fiveGEnabled) ...[
              const SizedBox(height: 12),
              Text(
                '配置 5G NR 网络参数，用于伪装 5G 信号信息',
                style: theme.textTheme.bodySmall?.copyWith(
                  color: colorScheme.onSurfaceVariant,
                ),
              ),
              const SizedBox(height: 16),

              // NR Band Multi-Select
              Text(
                'NR 频段 (多选)',
                style: theme.textTheme.titleSmall,
              ),
              const SizedBox(height: 8),
              _buildNrBandMultiSelect(state, theme, colorScheme),
              const SizedBox(height: 16),

              // SSB Index & gNB ID row
              Row(
                crossAxisAlignment: CrossAxisAlignment.start,
                children: [
                  Expanded(
                    child: TextFormField(
                      controller: _ssbIndexCtrl,
                      decoration: const InputDecoration(
                        labelText: 'SSB Index',
                        hintText: '0-63',
                        helperText: 'SSB 波束索引',
                        border: OutlineInputBorder(),
                        contentPadding: EdgeInsets.symmetric(
                          horizontal: 12,
                          vertical: 14,
                        ),
                      ),
                      keyboardType: TextInputType.number,
                      inputFormatters: [FilteringTextInputFormatter.digitsOnly],
                      validator: (v) {
                        if (v == null || v.isEmpty) return null;
                        final val = int.tryParse(v);
                        if (val == null || val < 0 || val > 63) {
                          return '范围: 0-63';
                        }
                        return null;
                      },
                      onChanged: (v) {
                        final val = int.tryParse(v);
                        if (val != null && val >= 0 && val <= 63) {
                          ref.read(simMaskProvider.notifier).updateFiveGConfig(
                                state.fiveGConfig.copyWith(ssbIndex: val),
                              );
                        }
                      },
                    ),
                  ),
                  const SizedBox(width: 12),
                  Expanded(
                    child: TextFormField(
                      controller: _gnbIdCtrl,
                      decoration: const InputDecoration(
                        labelText: 'gNB ID',
                        hintText: '基站标识',
                        helperText: 'gNodeB 标识符',
                        border: OutlineInputBorder(),
                        contentPadding: EdgeInsets.symmetric(
                          horizontal: 12,
                          vertical: 14,
                        ),
                      ),
                      keyboardType: TextInputType.number,
                      inputFormatters: [FilteringTextInputFormatter.digitsOnly],
                      onChanged: (v) {
                        final val = int.tryParse(v);
                        if (val != null) {
                          ref.read(simMaskProvider.notifier).updateFiveGConfig(
                                state.fiveGConfig.copyWith(gnbId: val),
                              );
                        }
                      },
                    ),
                  ),
                ],
              ),
              const SizedBox(height: 16),

              // Signal quality parameters
              Text(
                '信号质量参数',
                style: theme.textTheme.titleSmall,
              ),
              const SizedBox(height: 12),

              // RSRP-SS & RSRQ-SS row
              Row(
                crossAxisAlignment: CrossAxisAlignment.start,
                children: [
                  Expanded(
                    child: TextFormField(
                      controller: _rsrpSsCtrl,
                      decoration: const InputDecoration(
                        labelText: 'SS-RSRP (dBm)',
                        hintText: '-140 ~ -44',
                        helperText: '参考信号接收功率',
                        border: OutlineInputBorder(),
                        contentPadding: EdgeInsets.symmetric(
                          horizontal: 12,
                          vertical: 14,
                        ),
                      ),
                      keyboardType: const TextInputType.numberWithOptions(signed: true),
                      inputFormatters: [
                        FilteringTextInputFormatter.allow(RegExp(r'^-?\d*')),
                      ],
                      validator: (v) {
                        if (v == null || v.isEmpty || v == '-') return null;
                        final val = int.tryParse(v);
                        if (val == null || val < -140 || val > -44) {
                          return '范围: -140 ~ -44';
                        }
                        return null;
                      },
                      onChanged: (v) {
                        final val = int.tryParse(v);
                        if (val != null) {
                          ref.read(simMaskProvider.notifier).updateFiveGConfig(
                                state.fiveGConfig.copyWith(rsrpSs: val.clamp(-140, -44)),
                              );
                        }
                      },
                    ),
                  ),
                  const SizedBox(width: 12),
                  Expanded(
                    child: TextFormField(
                      controller: _rsrqSsCtrl,
                      decoration: const InputDecoration(
                        labelText: 'SS-RSRQ (dB)',
                        hintText: '-20 ~ -3',
                        helperText: '参考信号接收质量',
                        border: OutlineInputBorder(),
                        contentPadding: EdgeInsets.symmetric(
                          horizontal: 12,
                          vertical: 14,
                        ),
                      ),
                      keyboardType: const TextInputType.numberWithOptions(signed: true),
                      inputFormatters: [
                        FilteringTextInputFormatter.allow(RegExp(r'^-?\d*')),
                      ],
                      validator: (v) {
                        if (v == null || v.isEmpty || v == '-') return null;
                        final val = int.tryParse(v);
                        if (val == null || val < -20 || val > -3) {
                          return '范围: -20 ~ -3';
                        }
                        return null;
                      },
                      onChanged: (v) {
                        final val = int.tryParse(v);
                        if (val != null) {
                          ref.read(simMaskProvider.notifier).updateFiveGConfig(
                                state.fiveGConfig.copyWith(rsrqSs: val.clamp(-20, -3)),
                              );
                        }
                      },
                    ),
                  ),
                ],
              ),
              const SizedBox(height: 16),

              // SINR-SS
              TextFormField(
                controller: _sinrSsCtrl,
                decoration: const InputDecoration(
                  labelText: 'SS-SINR (dB)',
                  hintText: '-23 ~ 40',
                  helperText: '信号与干扰加噪声比',
                  border: OutlineInputBorder(),
                  contentPadding: EdgeInsets.symmetric(
                    horizontal: 12,
                    vertical: 14,
                  ),
                ),
                keyboardType: const TextInputType.numberWithOptions(signed: true),
                inputFormatters: [
                  FilteringTextInputFormatter.allow(RegExp(r'^-?\d*')),
                ],
                validator: (v) {
                  if (v == null || v.isEmpty || v == '-') return null;
                  final val = int.tryParse(v);
                  if (val == null || val < -23 || val > 40) {
                    return '范围: -23 ~ 40';
                  }
                  return null;
                },
                onChanged: (v) {
                  final val = int.tryParse(v);
                  if (val != null) {
                    ref.read(simMaskProvider.notifier).updateFiveGConfig(
                          state.fiveGConfig.copyWith(sinrSs: val.clamp(-23, 40)),
                        );
                  }
                },
              ),
            ],
          ],
        ),
      ),
    );
  }

  /// 5G NR Band multi-select using FilterChip widgets.
  Widget _buildNrBandMultiSelect(
    SimMaskState state,
    ThemeData theme,
    ColorScheme colorScheme,
  ) {
    final selectedBands = state.fiveGConfig.selectedBands;

    return Wrap(
      spacing: 8,
      runSpacing: 8,
      children: _availableNrBands.map((bandInfo) {
        final isSelected = selectedBands.contains(bandInfo.band);
        return FilterChip(
          label: Text(bandInfo.label),
          tooltip: '${bandInfo.label}: ${bandInfo.frequency}',
          selected: isSelected,
          onSelected: (_) {
            ref.read(simMaskProvider.notifier).toggleNrBand(bandInfo.band);
          },
          avatar: isSelected
              ? Icon(Icons.check, size: 16, color: colorScheme.onSecondaryContainer)
              : null,
          selectedColor: colorScheme.secondaryContainer,
          checkmarkColor: colorScheme.onSecondaryContainer,
          materialTapTargetSize: MaterialTapTargetSize.padded,
        );
      }).toList(),
    );
  }


  // ───────────────────────────────────────────────────────────────────────────
  // eSIM Section
  // ───────────────────────────────────────────────────────────────────────────

  Widget _buildESimSection(SimMaskState state, ThemeData theme, ColorScheme colorScheme) {
    return Card(
      child: Padding(
        padding: const EdgeInsets.all(16),
        child: Column(
          crossAxisAlignment: CrossAxisAlignment.start,
          children: [
            Row(
              children: [
                Icon(Icons.sim_card_download_outlined, color: colorScheme.secondary, size: 20),
                const SizedBox(width: 8),
                Text('eSIM 管理', style: theme.textTheme.titleMedium),
                const Spacer(),
                Switch(
                  value: state.eSimEnabled,
                  onChanged: (v) {
                    ref.read(simMaskProvider.notifier).setESimEnabled(v);
                  },
                ),
              ],
            ),
            if (state.eSimEnabled) ...[
              const SizedBox(height: 12),
              Text(
                '配置 eSIM EID 和 Profile 列表，用于伪装 EuiccManager 查询结果',
                style: theme.textTheme.bodySmall?.copyWith(
                  color: colorScheme.onSurfaceVariant,
                ),
              ),
              const SizedBox(height: 16),

              // EID field
              TextFormField(
                controller: _eidCtrl,
                decoration: const InputDecoration(
                  labelText: 'EID',
                  hintText: '32 位 eSIM 标识符',
                  helperText: 'eUICC Identifier (32 位数字)',
                  border: OutlineInputBorder(),
                  prefixIcon: Icon(Icons.fingerprint_outlined),
                  contentPadding: EdgeInsets.symmetric(
                    horizontal: 12,
                    vertical: 14,
                  ),
                ),
                keyboardType: TextInputType.number,
                inputFormatters: [
                  FilteringTextInputFormatter.digitsOnly,
                  LengthLimitingTextInputFormatter(32),
                ],
                validator: (v) {
                  if (v == null || v.isEmpty) return null;
                  if (v.length != 32) return 'EID 必须为 32 位数字';
                  return null;
                },
                onChanged: (v) {
                  ref.read(simMaskProvider.notifier).updateESimConfig(
                        state.eSimConfig.copyWith(eid: v),
                      );
                },
              ),
              const SizedBox(height: 16),

              // eSIM Profile List Header
              Row(
                children: [
                  Text('eSIM Profiles', style: theme.textTheme.titleSmall),
                  const SizedBox(width: 8),
                  Container(
                    padding: const EdgeInsets.symmetric(horizontal: 8, vertical: 2),
                    decoration: BoxDecoration(
                      color: colorScheme.tertiaryContainer,
                      borderRadius: BorderRadius.circular(12),
                    ),
                    child: Text(
                      '${state.eSimConfig.profiles.length}',
                      style: theme.textTheme.labelSmall?.copyWith(
                        color: colorScheme.onTertiaryContainer,
                      ),
                    ),
                  ),
                  const Spacer(),
                  FilledButton.tonalIcon(
                    icon: const Icon(Icons.add, size: 18),
                    label: const Text('添加'),
                    onPressed: () => _showAddESimProfileDialog(context),
                  ),
                ],
              ),
              const SizedBox(height: 12),

              if (state.eSimConfig.profiles.isEmpty)
                Container(
                  width: double.infinity,
                  padding: const EdgeInsets.all(24),
                  decoration: BoxDecoration(
                    color: colorScheme.surfaceContainerHighest.withValues(alpha: 0.3),
                    borderRadius: BorderRadius.circular(12),
                  ),
                  child: Column(
                    children: [
                      Icon(
                        Icons.sim_card_alert_outlined,
                        size: 32,
                        color: colorScheme.onSurfaceVariant.withValues(alpha: 0.5),
                      ),
                      const SizedBox(height: 8),
                      Text(
                        '暂无 eSIM Profile',
                        style: theme.textTheme.bodyMedium?.copyWith(
                          color: colorScheme.onSurfaceVariant,
                        ),
                      ),
                      const SizedBox(height: 4),
                      Text(
                        '点击"添加"创建虚拟 eSIM Profile',
                        style: theme.textTheme.bodySmall?.copyWith(
                          color: colorScheme.onSurfaceVariant.withValues(alpha: 0.7),
                        ),
                      ),
                    ],
                  ),
                )
              else
                ...state.eSimConfig.profiles.asMap().entries.map((entry) {
                  final index = entry.key;
                  final profile = entry.value;
                  return _buildESimProfileTile(profile, index, theme, colorScheme);
                }),
            ],
          ],
        ),
      ),
    );
  }

  Widget _buildESimProfileTile(
    ESimProfile profile,
    int index,
    ThemeData theme,
    ColorScheme colorScheme,
  ) {
    return Padding(
      padding: const EdgeInsets.only(bottom: 8),
      child: Container(
        decoration: BoxDecoration(
          border: Border.all(
            color: profile.isActive ? colorScheme.primary : colorScheme.outlineVariant,
            width: profile.isActive ? 2 : 1,
          ),
          borderRadius: BorderRadius.circular(12),
        ),
        child: ListTile(
          contentPadding: const EdgeInsets.symmetric(horizontal: 12),
          leading: CircleAvatar(
            backgroundColor: profile.isActive
                ? colorScheme.primaryContainer
                : colorScheme.surfaceContainerHighest,
            child: Icon(
              profile.isActive ? Icons.sim_card : Icons.sim_card_outlined,
              color: profile.isActive ? colorScheme.primary : colorScheme.onSurfaceVariant,
              size: 20,
            ),
          ),
          title: Text(
            profile.nickname.isNotEmpty ? profile.nickname : 'Profile ${index + 1}',
            style: theme.textTheme.bodyMedium?.copyWith(
              fontWeight: profile.isActive ? FontWeight.w600 : null,
            ),
          ),
          subtitle: Text(
            '${profile.operatorName.isNotEmpty ? profile.operatorName : "未知运营商"}'
            ' • ${profile.iccid.isNotEmpty ? "${profile.iccid.substring(0, profile.iccid.length > 8 ? 8 : profile.iccid.length)}..." : "N/A"}',
            style: theme.textTheme.bodySmall?.copyWith(
              color: colorScheme.onSurfaceVariant,
            ),
          ),
          trailing: Row(
            mainAxisSize: MainAxisSize.min,
            children: [
              // Active toggle — minimum 48dp touch target
              SizedBox(
                width: 48,
                height: 48,
                child: IconButton(
                  icon: Icon(
                    profile.isActive ? Icons.toggle_on : Icons.toggle_off_outlined,
                    color: profile.isActive ? colorScheme.primary : colorScheme.onSurfaceVariant,
                    size: 28,
                  ),
                  tooltip: profile.isActive ? '停用' : '启用',
                  onPressed: () {
                    ref.read(simMaskProvider.notifier).toggleESimProfileActive(index);
                  },
                ),
              ),
              // Delete — minimum 48dp touch target
              SizedBox(
                width: 48,
                height: 48,
                child: IconButton(
                  icon: Icon(Icons.delete_outline, color: colorScheme.error),
                  tooltip: '删除',
                  onPressed: () {
                    ref.read(simMaskProvider.notifier).removeESimProfile(index);
                  },
                ),
              ),
            ],
          ),
        ),
      ),
    );
  }

  // ───────────────────────────────────────────────────────────────────────────
  // Operator Presets Bottom Sheet
  // ───────────────────────────────────────────────────────────────────────────

  void _showOperatorPresetsSheet(BuildContext context) {
    final theme = Theme.of(context);
    final colorScheme = theme.colorScheme;

    // Group presets by region
    final grouped = <String, List<OperatorPreset>>{};
    for (final preset in _operatorPresets) {
      grouped.putIfAbsent(preset.region, () => []).add(preset);
    }

    showModalBottomSheet(
      context: context,
      isScrollControlled: true,
      useSafeArea: true,
      builder: (ctx) {
        return DraggableScrollableSheet(
          initialChildSize: 0.7,
          minChildSize: 0.4,
          maxChildSize: 0.9,
          expand: false,
          builder: (ctx, scrollController) {
            return Column(
              children: [
                // Handle bar
                Padding(
                  padding: const EdgeInsets.symmetric(vertical: 12),
                  child: Container(
                    width: 40,
                    height: 4,
                    decoration: BoxDecoration(
                      color: colorScheme.onSurfaceVariant.withValues(alpha: 0.4),
                      borderRadius: BorderRadius.circular(2),
                    ),
                  ),
                ),
                Padding(
                  padding: const EdgeInsets.symmetric(horizontal: 16),
                  child: Row(
                    children: [
                      Icon(Icons.cell_tower, color: colorScheme.primary),
                      const SizedBox(width: 8),
                      Text('运营商预设', style: theme.textTheme.titleLarge),
                    ],
                  ),
                ),
                const SizedBox(height: 8),
                Padding(
                  padding: const EdgeInsets.symmetric(horizontal: 16),
                  child: Text(
                    '选择预设将自动填充 MCC、MNC、运营商名称和国家代码',
                    style: theme.textTheme.bodySmall?.copyWith(
                      color: colorScheme.onSurfaceVariant,
                    ),
                  ),
                ),
                const SizedBox(height: 12),
                Expanded(
                  child: ListView.builder(
                    controller: scrollController,
                    itemCount: grouped.length,
                    itemBuilder: (ctx, regionIndex) {
                      final region = grouped.keys.elementAt(regionIndex);
                      final presets = grouped[region]!;
                      return Column(
                        crossAxisAlignment: CrossAxisAlignment.start,
                        children: [
                          Padding(
                            padding: const EdgeInsets.fromLTRB(16, 12, 16, 4),
                            child: Text(
                              region,
                              style: theme.textTheme.labelLarge?.copyWith(
                                color: colorScheme.primary,
                                fontWeight: FontWeight.w600,
                              ),
                            ),
                          ),
                          ...presets.map((preset) {
                            return ListTile(
                              leading: CircleAvatar(
                                radius: 16,
                                backgroundColor: colorScheme.secondaryContainer,
                                child: Text(
                                  preset.countryIso.toUpperCase(),
                                  style: theme.textTheme.labelSmall?.copyWith(
                                    fontWeight: FontWeight.w700,
                                  ),
                                ),
                              ),
                              title: Text(preset.name),
                              subtitle: Text(
                                'MCC: ${preset.mcc} / MNC: ${preset.mnc} • ${preset.operatorName}',
                                style: theme.textTheme.bodySmall,
                              ),
                              onTap: () {
                                ref.read(simMaskProvider.notifier).applyPreset(preset);
                                Navigator.of(ctx).pop();
                                ScaffoldMessenger.of(context).showSnackBar(
                                  SnackBar(
                                    content: Text('已应用预设: ${preset.name}'),
                                    behavior: SnackBarBehavior.floating,
                                  ),
                                );
                              },
                            );
                          }),
                          if (regionIndex < grouped.length - 1)
                            const Divider(indent: 16, endIndent: 16),
                        ],
                      );
                    },
                  ),
                ),
              ],
            );
          },
        );
      },
    );
  }

  // ───────────────────────────────────────────────────────────────────────────
  // Add eSIM Profile Dialog
  // ───────────────────────────────────────────────────────────────────────────

  void _showAddESimProfileDialog(BuildContext context) {
    final iccidCtrl = TextEditingController();
    final nicknameCtrl = TextEditingController();
    final operatorCtrl = TextEditingController();
    final dialogFormKey = GlobalKey<FormState>();

    showDialog(
      context: context,
      builder: (ctx) {
        return AlertDialog(
          title: const Text('添加 eSIM Profile'),
          content: Form(
            key: dialogFormKey,
            child: SingleChildScrollView(
              child: Column(
                mainAxisSize: MainAxisSize.min,
                children: [
                  TextFormField(
                    controller: nicknameCtrl,
                    decoration: const InputDecoration(
                      labelText: '名称',
                      hintText: '例: 工作卡',
                      border: OutlineInputBorder(),
                    ),
                    validator: (v) {
                      if (v == null || v.isEmpty) return '请输入名称';
                      return null;
                    },
                  ),
                  const SizedBox(height: 12),
                  TextFormField(
                    controller: operatorCtrl,
                    decoration: const InputDecoration(
                      labelText: '运营商',
                      hintText: '例: China Mobile',
                      border: OutlineInputBorder(),
                    ),
                  ),
                  const SizedBox(height: 12),
                  TextFormField(
                    controller: iccidCtrl,
                    decoration: const InputDecoration(
                      labelText: 'ICCID',
                      hintText: '19-20 位数字',
                      border: OutlineInputBorder(),
                    ),
                    keyboardType: TextInputType.number,
                    inputFormatters: [
                      FilteringTextInputFormatter.digitsOnly,
                      LengthLimitingTextInputFormatter(20),
                    ],
                    validator: (v) {
                      if (v == null || v.isEmpty) return null;
                      if (v.length < 19) return 'ICCID 至少 19 位';
                      return null;
                    },
                  ),
                ],
              ),
            ),
          ),
          actions: [
            TextButton(
              onPressed: () => Navigator.of(ctx).pop(),
              child: const Text('取消'),
            ),
            FilledButton(
              onPressed: () {
                if (dialogFormKey.currentState?.validate() ?? false) {
                  final profile = ESimProfile(
                    iccid: iccidCtrl.text,
                    nickname: nicknameCtrl.text,
                    operatorName: operatorCtrl.text,
                    isActive: false,
                  );
                  ref.read(simMaskProvider.notifier).addESimProfile(profile);
                  Navigator.of(ctx).pop();
                }
              },
              child: const Text('添加'),
            ),
          ],
        );
      },
    );
  }

  // ───────────────────────────────────────────────────────────────────────────
  // Save Configuration
  // ───────────────────────────────────────────────────────────────────────────

  void _saveConfig() {
    // Run form validation
    if (!(_formKey.currentState?.validate() ?? false)) {
      ScaffoldMessenger.of(context).showSnackBar(
        SnackBar(
          content: const Text('请修正表单中的错误'),
          backgroundColor: Theme.of(context).colorScheme.error,
          behavior: SnackBarBehavior.floating,
        ),
      );
      return;
    }

    final state = ref.read(simMaskProvider);

    // Additional cross-field validation
    if (state.slot0.mcc.isNotEmpty && state.slot0.mcc.length != 3) {
      _showValidationError('Slot 0 MCC 必须为 3 位数字');
      return;
    }
    if (state.slot0.mnc.isNotEmpty &&
        (state.slot0.mnc.length < 2 || state.slot0.mnc.length > 3)) {
      _showValidationError('Slot 0 MNC 必须为 2-3 位数字');
      return;
    }

    if (state.dualSimEnabled) {
      if (state.slot1.mcc.isNotEmpty && state.slot1.mcc.length != 3) {
        _showValidationError('Slot 1 MCC 必须为 3 位数字');
        return;
      }
      if (state.slot1.mnc.isNotEmpty &&
          (state.slot1.mnc.length < 2 || state.slot1.mnc.length > 3)) {
        _showValidationError('Slot 1 MNC 必须为 2-3 位数字');
        return;
      }
    }

    // Validate 5G NR
    if (state.fiveGEnabled && state.fiveGConfig.selectedBands.isEmpty) {
      _showValidationError('请至少选择一个 5G NR 频段');
      return;
    }

    // Validate EID
    if (state.eSimEnabled &&
        state.eSimConfig.eid.isNotEmpty &&
        state.eSimConfig.eid.length != 32) {
      _showValidationError('EID 必须为 32 位数字');
      return;
    }

    // Persist to platform via MethodChannel
    _persistSimConfig(state);

    ScaffoldMessenger.of(context).showSnackBar(
      const SnackBar(
        content: Text('SIM 配置已保存'),
        behavior: SnackBarBehavior.floating,
      ),
    );
  }

  /// Persist SIM configuration to MMKV_Store via platform bridge.
  /// Requirement 14.9: persist within 200ms and notify ConfigProvider.
  Future<void> _persistSimConfig(SimMaskState state) async {
    try {
      final configJson = _buildSimConfigJson(state);
      await TigerPlatformBridge.invokeMethod<bool>(
        'updateSimConfig',
        {'configJson': configJson},
      );
    } catch (e) {
      // Silently handle — platform may not be connected in dev mode
      debugPrint('Failed to persist SIM config: $e');
    }
  }

  String _buildSimConfigJson(SimMaskState state) {
    final config = <String, dynamic>{
      'dualSimEnabled': state.dualSimEnabled,
      'slot0': state.slot0.toJson(),
      'fiveGEnabled': state.fiveGEnabled,
      'fiveGConfig': state.fiveGConfig.toJson(),
      'eSimEnabled': state.eSimEnabled,
      'eSimConfig': state.eSimConfig.toJson(),
    };
    if (state.dualSimEnabled) {
      config['slot1'] = state.slot1.toJson();
    }
    return jsonEncode(config);
  }

  void _showValidationError(String message) {
    ScaffoldMessenger.of(context).showSnackBar(
      SnackBar(
        content: Text(message),
        backgroundColor: Theme.of(context).colorScheme.error,
        behavior: SnackBarBehavior.floating,
      ),
    );
  }
}
