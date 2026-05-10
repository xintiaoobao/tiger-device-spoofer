# TLS JA3 Real-Device Sampling Runbook

This runbook belongs to **tiger-panda-parity Task 17.6** (Real-device JA3
sampling & `expectedJa3Md5` population). Task 17.6 requires physical devices
running real TLS clients against a controlled JA3 collector; it cannot be
completed from a development workstation.

## Status

The Xposed-side JA3 spoofing pipeline is fully wired and registered
(`TlsJa3Hook.install` → Conscrypt `NativeCrypto` hook + HookTracer emission).
However, every preset in `TlsJa3PresetRegistry.PRESETS` currently carries
**placeholder** five-tuples and `PLACEHOLDER_JA3_MD5` (all-zero hex).

Until this runbook is executed:

- Tiger will **rewrite** the TLS ClientHello cipher list + curves list
  according to the placeholder preset values. The rewrite path is real code.
- The `expectedJa3Md5` value is all-zero. Property tests that check the
  rewrite produces the expected JA3 will trivially pass against the
  placeholder (a runtime integrity check in Task 17.6 will detect this).
- **Do NOT ship a release with placeholder presets.** The presets surfaced
  to end users as "Chrome 120 on Android 14" would produce JA3 fingerprints
  that do not match real Chrome and are therefore privacy-regressions.

## Prerequisites

- Physical Android devices covering the preset matrix:
  - Android 12 (Pixel 5 stock recommended) for `httpsurlconnection_android_12`
  - Android 13 device for `firefox_121_android_13` and `okhttp_modern_android_13`
  - Android 14 device (Pixel 7) for `chrome_120_android_14` and `edge_120_android_14`
- Target client apps installed (Chrome 120, Firefox 121, Edge 120) at the
  exact version the preset declares.
- A JA3 collector you trust. Options:
  - Self-hosted `ja3sniffer` / `tls.peet.ws` clone on a VPS you control.
  - `tls.peet.ws` (external, convenient but introduces third-party trust).

## Procedure (per preset)

1. **Capture a baseline**. On the device, open the target client and
   navigate to the JA3 collector. Record:
   - `ja3_md5` (32-char lowercase hex)
   - The raw five-tuple: TLS version, cipher list, extensions list,
     elliptic curves, EC point formats.
2. **Cross-check** with a second collector run ≥10 minutes later on the
   same device to confirm Chrome/Firefox have not rotated their order.
3. **Edit `TlsJa3Hook.kt`**:
   - Replace the preset's `cipherSuites = intArrayOf(...)` with the
     captured IANA IDs in wire order (include GREASE values — they are
     part of the JA3 calculation).
   - Replace `extensions`, `ellipticCurves`, `ellipticCurvePointFormats`
     similarly.
   - Replace `expectedJa3Md5 = PLACEHOLDER_JA3_MD5` with the captured MD5
     string, lowercase.
   - Remove the `// TODO(Task 17.6): ...` comment above the preset.
4. **Verify locally** using Task 17.7's property test (when landed): the
   rewrite pipeline against the new five-tuple should produce the same
   MD5 as `expectedJa3Md5`.
5. **Repeat** for every preset.

## Runtime integrity check

`TlsJa3Hook.install` should log a WARN and emit a CrashReportBridge entry
if the active profile's `expectedJa3Md5 == PLACEHOLDER_JA3_MD5` so QA
builds surface unsampled profiles in logcat. (Implementation landed as
part of Task 17.6 closure — see `TlsJa3Hook.install` for the
`PLACEHOLDER_JA3_MD5` check.)

## Documentation

When you complete this runbook, update the preset's KDoc to record:

- Capture date (YYYY-MM-DD).
- Device model + Android version.
- Collector URL used.

Example after completion:

```kotlin
"chrome_120_android_14" to TlsJa3Profile(
    profileId = "chrome_120_android_14",
    // Captured 2025-03-15 on Pixel 7 (Android 14, OS build UQ1A.250205.002)
    // against tls.peet.ws — JA3 md5 verified 2x 15 min apart.
    tlsVersion = 771,
    cipherSuites = intArrayOf(/* real values */),
    ...
    expectedJa3Md5 = "d41d8cd98f00b204e9800998ecf8427e"  // real sampled MD5
)
```

## Out of scope for this runbook

- Automated sampling via Frida/ObjectionSSL instrumentation. This tends
  to perturb the ClientHello and does not reflect real field behavior.
- Android emulator sampling. BoringSSL builds differ between AVD and
  stock devices enough that the JA3 does not match.
