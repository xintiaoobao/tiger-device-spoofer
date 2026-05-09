import 'dart:convert';
import 'dart:io';

import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';

import '../../../core/platform/method_channel.dart';
import '../../../shared/widgets/tiger_card.dart';

// ─────────────────────────────────────────────────────────────────────────────
// Models
// ─────────────────────────────────────────────────────────────────────────────

/// Represents a parsed certificate with its metadata.
class CertificateInfo {
  const CertificateInfo({
    required this.subject,
    required this.issuer,
    required this.validFrom,
    required this.validTo,
    required this.hash,
    required this.filePath,
    this.serialNumber,
    this.signatureAlgorithm,
  });

  final String subject;
  final String issuer;
  final String validFrom;
  final String validTo;
  final String hash;
  final String filePath;
  final String? serialNumber;
  final String? signatureAlgorithm;

  factory CertificateInfo.fromMap(Map<String, dynamic> map) {
    return CertificateInfo(
      subject: map['subject'] as String? ?? 'Unknown',
      issuer: map['issuer'] as String? ?? 'Unknown',
      validFrom: map['validFrom'] as String? ?? '',
      validTo: map['validTo'] as String? ?? '',
      hash: map['hash'] as String? ?? '',
      filePath: map['filePath'] as String? ?? '',
      serialNumber: map['serialNumber'] as String?,
      signatureAlgorithm: map['signatureAlgorithm'] as String?,
    );
  }

  Map<String, dynamic> toMap() => {
        'subject': subject,
        'issuer': issuer,
        'validFrom': validFrom,
        'validTo': validTo,
        'hash': hash,
        'filePath': filePath,
        if (serialNumber != null) 'serialNumber': serialNumber,
        if (signatureAlgorithm != null) 'signatureAlgorithm': signatureAlgorithm,
      };
}

/// Represents an installed Tiger certificate in the system store.
class InstalledCertificate {
  const InstalledCertificate({
    required this.hash,
    required this.subject,
    required this.issuer,
    required this.installedAt,
    this.isApexMode = false,
  });

  final String hash;
  final String subject;
  final String issuer;
  final String installedAt;
  final bool isApexMode;

  factory InstalledCertificate.fromMap(Map<String, dynamic> map) {
    return InstalledCertificate(
      hash: map['hash'] as String? ?? '',
      subject: map['subject'] as String? ?? 'Unknown',
      issuer: map['issuer'] as String? ?? 'Unknown',
      installedAt: map['installedAt'] as String? ?? '',
      isApexMode: map['isApexMode'] as bool? ?? false,
    );
  }
}

// ─────────────────────────────────────────────────────────────────────────────
// State Management (Riverpod)
// ─────────────────────────────────────────────────────────────────────────────

/// State for the CertInstaller page.
class CertInstallerState {
  const CertInstallerState({
    this.isLoading = false,
    this.isInstalling = false,
    this.isUninstalling = false,
    this.selectedCert,
    this.installedCerts = const [],
    this.rootFramework,
    this.androidVersion,
    this.isApexMode = false,
    this.errorMessage,
    this.successMessage,
  });

  final bool isLoading;
  final bool isInstalling;
  final bool isUninstalling;
  final CertificateInfo? selectedCert;
  final List<InstalledCertificate> installedCerts;
  final String? rootFramework;
  final int? androidVersion;
  final bool isApexMode;
  final String? errorMessage;
  final String? successMessage;

  CertInstallerState copyWith({
    bool? isLoading,
    bool? isInstalling,
    bool? isUninstalling,
    CertificateInfo? selectedCert,
    bool clearSelectedCert = false,
    List<InstalledCertificate>? installedCerts,
    String? rootFramework,
    int? androidVersion,
    bool? isApexMode,
    String? errorMessage,
    bool clearError = false,
    String? successMessage,
    bool clearSuccess = false,
  }) {
    return CertInstallerState(
      isLoading: isLoading ?? this.isLoading,
      isInstalling: isInstalling ?? this.isInstalling,
      isUninstalling: isUninstalling ?? this.isUninstalling,
      selectedCert: clearSelectedCert ? null : (selectedCert ?? this.selectedCert),
      installedCerts: installedCerts ?? this.installedCerts,
      rootFramework: rootFramework ?? this.rootFramework,
      androidVersion: androidVersion ?? this.androidVersion,
      isApexMode: isApexMode ?? this.isApexMode,
      errorMessage: clearError ? null : (errorMessage ?? this.errorMessage),
      successMessage: clearSuccess ? null : (successMessage ?? this.successMessage),
    );
  }
}
