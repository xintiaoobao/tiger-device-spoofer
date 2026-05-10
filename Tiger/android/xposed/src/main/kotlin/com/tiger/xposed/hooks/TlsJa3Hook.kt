package com.tiger.xposed.hooks

import com.tiger.xposed.bridge.ConfigBridge
import com.tiger.xposed.bridge.CrashReportBridge
import com.tiger.xposed.bridge.HookTracerBridge
import com.tiger.xposed.util.HookHandler
import com.tiger.xposed.util.HotSwappableHook
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage
import java.lang.reflect.Method

/**
 * TLS ClientHello JA3 fingerprint spoofing hook (Req 5, tiger-panda-parity
 * spec, design.md §3.5).
 *
 * Rewrites TLS ClientHello parameters produced by AOSP / Google Play
 * Services Conscrypt (`org.conscrypt.NativeCrypto`) so that the JA3 hash
 * computed by a remote observer on the wire matches one of a handful of
 * pre-recorded, real-device-sampled profiles (Chrome / Firefox / system
 * `HttpsURLConnection` / OkHttp on specific Android majors). The goal is
 * to make JA3-based TLS fingerprinting unable to distinguish Target_App's
 * traffic from a genuine first-party Android client.
 *
 * This file is the **skeleton** produced by Task 17.1. The full pipeline
 * is assembled incrementally:
 *
 * | Task  | Responsibility |
 * |-------|----------------|
 * | 17.1  | **This file** — data contract ([TlsJa3Profile]), preset registry skeleton ([TlsJa3PresetRegistry]), install-entry guards + unknown-profile branch |
 * | 17.2  | `findClass("org.conscrypt.NativeCrypto")` + `HotSwappableHook` registration of `SSL_CTX_set_cipher_lists` / `SSL_set_cipher_lists` (cipher-suite rewrite) |
 * | 17.3  | Register `SSL_set1_curves_list` (elliptic-curves rewrite) + `SSL_set_alpn_protos` (ALPN wire rewrite) |
 * | 17.4  | Cipher-ID → OpenSSL-name translation table + GREASE-aware extension handling |
 * | 17.5  | HookTracer integration — trace `"tls_ja3"` on successful rewrite (Req 5 AC 7) |
 * | 17.6  | **Real-device JA3 sampling** — replace every `<sampled>` placeholder in [TlsJa3PresetRegistry.PRESETS] with the actual MD5 observed against a controlled JA3 sampler (e.g. `tls.peet.ws`) on matching Android majors |
 * | 17.7  | Property tests (design.md §9 Property 5) — rewrite equals profile fields |
 * | 17.8  | Unit tests — unknown profile → CrashReport; Conscrypt absent → silent |
 * | 17.9  | Wire module into `Main.installOptionalHooks` |
 * | 17.10 | Revision-doc update + UI Profile selector picker |
 *
 * ## Acceptance Criteria (Req 5, requirements.md §Requirement 5)
 *
 * 1. Hook point is `org.conscrypt.NativeCrypto` (Conscrypt) per design.md
 *    §3.5 Hook-Point-Evaluation — chosen over OkHttp / `SSLSocket` /
 *    native `libssl.so` for maximum Java-layer coverage. Task 17.2/17.3
 *    registers the concrete method hooks.
 * 2. `ConfigBridge` already exposes `tlsJa3Enabled: Boolean` and
 *    `tlsJa3Profile: String` (profile-global) — consumed by [install]
 *    below as the outermost gate.
 * 3. [TlsJa3PresetRegistry.PRESETS] ships with **five** preset
 *    profiles covering Chrome 120, Firefox 121, system
 *    `HttpsURLConnection`, modern OkHttp, and Microsoft Edge 120 across
 *    Android 12 / 13 / 14. Each preset carries the five JA3 elements
 *    (TLS version, cipher suites, extensions, elliptic curves,
 *    elliptic-curve point formats) plus the expected JA3 MD5. **Task
 *    17.1 uses placeholder values**; Task 17.6 replaces them with
 *    real-device samples (see "JA3 sampling contract" below).
 * 4. When `tlsJa3Enabled == true` and the configured profile ID resolves
 *    inside [TlsJa3PresetRegistry.PRESETS], Task 17.2/17.3 rewrites the
 *    ClientHello five-tuple so the server-observed JA3 MD5 equals
 *    `profile.expectedJa3Md5`. ClientHellos we failed to intercept
 *    (e.g. non-Conscrypt TLS stacks) keep their native five-tuple —
 *    no partial rewrite.
 * 5. When `tlsJa3Enabled == false`, this module hooks nothing — enforced
 *    here in [install] by early-return before any
 *    `XposedHelpers.findClass` call or hook registration.
 * 6. Unknown profile IDs trip `XposedBridge.log` **plus**
 *    `CrashReportBridge.reportHookException` (configuration error —
 *    user-visible, non-silent). Handled directly in this skeleton.
 * 7. Task 17.5 adds a HookTracer trace `"tls_ja3"` with
 *    `{profile, pkg, sni?}` on every successful rewrite; disabled
 *    tracer is a zero-cost no-op.
 * 8. Every hook point registered by Task 17.2/17.3 is wrapped in
 *    `HotSwappableHook` to honor the WASM hot-replace contract
 *    (cross-cutting constraint 4).
 * 9. If Conscrypt's `NativeCrypto` is absent (target app ships its own
 *    TLS stack, or an OEM ROM substituted Conscrypt), the failure is
 *    **silent** — `XposedBridge.log` only, NOT
 *    `CrashReportBridge.reportHookException`. This is the canonical
 *    "normal adaptation failure" path; see design.md §6.1 error matrix.
 *    Task 17.2 implements this branch.
 * 10. Per-app override `tlsJa3EnabledOverride: Boolean?` is AND-composed
 *    with the global `tlsJa3Enabled` gate per design.md §3.5 pseudocode
 *    and tasks.md §17.5: `null`/`true` inherit the global flag, and
 *    `false` force-disables for the target package. `true` does NOT
 *    re-enable the hook when the global flag is off — Req 5 AC 5's
 *    "`tls_ja3_enabled = false` ⇒ no interception" is absolute.
 *
 * ## Process scoping
 *
 * Conscrypt lives inside every Target_App process (it is AOSP's default
 * TLS `Provider` since Android 10), so this module installs per-app. No
 * `system_server` / `SystemUI` / `com.android.phone` variant — those
 * early-exits live upstream in `Main.handleLoadPackage` (Task 1.5).
 *
 * ## JA3 sampling contract (for Task 17.6)
 *
 * JA3 preset values cannot be synthesised — they must be sampled from a
 * **real device** running the target client against a known JA3
 * collector (e.g. `tls.peet.ws`, `ja3er.com`, self-hosted `ja3sniffer`).
 * Conscrypt-emitted JA3 varies by Android BoringSSL version, OEM GMS
 * core, and ABI (arm64-v8a vs. armeabi-v7a), so each preset must name
 * both the client **and** the Android major in its `profileId`. Values
 * committed before Task 17.6 sampling are placeholders — see the
 * `TODO(Task 17.6)` markers on each preset.
 *
 * ## Boundary with existing modules
 *
 * - Disjoint from `NetworkReplayHook` (application-layer HTTP replay;
 *   runs after the TLS handshake finishes, so a successful ClientHello
 *   rewrite here does not perturb replay). Both may be enabled together.
 * - Disjoint from `DetectionEvasionHook` (root / Xposed / Frida probe
 *   evasion — orthogonal axis).
 */
object TlsJa3Hook {

    /** Log tag used by this module when emitting `XposedBridge.log` diagnostics. */
    private const val TAG = "Tiger.TlsJa3"

    /**
     * Install the TLS JA3 spoofing hook for the given loaded package.
     *
     * **Full implementation (Task 17.2 + 17.3 + 17.5).** The enablement
     * gate, profile-lookup gate, unknown-profile error branch, Conscrypt
     * `NativeCrypto` class probe, and per-method `HotSwappableHook`
     * registration for the cipher-list / curves-list / ALPN rewrites are
     * all live in this method. Task 17.3 wire-format ALPN assembly + Task
     * 17.4's HookTracer emission are the remaining `TODO` markers inside
     * the per-overload handler body.
     *
     * Early-exit contract (evaluated in order):
     *
     * 1. **Effective enablement (Req 5 AC 5 + AC 10).** Authoritative
     *    semantics per design.md §3.5 pseudocode and tasks.md §17.5
     *    explanatory note:
     *    ```
     *    effectiveEnabled = config.tlsJa3Enabled
     *                    && (perApp?.tlsJa3EnabledOverride != false)
     *    ```
     *    Req 5 AC 5 is the absolute global kill-switch: when
     *    `tls_ja3_enabled == false`, no TLS call is intercepted, and a
     *    per-app `true` override CANNOT re-enable the hook. The per-app
     *    override's sole purpose (Req 5 AC 10) is to let a profile with
     *    `tls_ja3_enabled == true` selectively DISABLE the hook for a
     *    specific Target_App. `null` and `true` both mean "follow the
     *    global gate".
     * 2. **Profile resolution (Req 5 AC 6).** The configured profile ID
     *    must exist in [TlsJa3PresetRegistry.PRESETS]. An unknown ID is a
     *    *user-visible misconfiguration*, not a silent adaptation failure,
     *    and is escalated through `CrashReportBridge.reportHookException`
     *    per the design.md §3.5 error table.
     * 3. **Conscrypt probe (Req 5 AC 9).** `findClass(
     *    "org.conscrypt.NativeCrypto")`; a missing class is a normal
     *    adaptation failure (OEM-replaced TLS stack, obfuscated app,
     *    bundled NSS / BoringSSL-JNI, etc.) — logged but NOT reported to
     *    `CrashReportBridge`.
     * 4. **Per-method registration.** Every `declaredMethods` match in
     *    [HOOK_METHOD_NAMES] gets its own `HotSwappableHook` wrapping a
     *    handler that rewrites `param.args[1]` according to the method
     *    name substring (cipher / curves / alpn). Per-overload failures
     *    escalate via `CrashReportBridge` and do not abort the remaining
     *    overloads (cross-cutting constraint 5).
     *
     * @param lpparam LSPosed loaded-package handle for the Target_App
     *   process whose Conscrypt we intend to hook.
     * @param config Active profile payload; drives both the profile-global
     *   enablement gate and the per-app override resolution.
     */
    fun install(lpparam: XC_LoadPackage.LoadPackageParam, config: ConfigBridge.ConfigPayload) {
        val pkg = lpparam.packageName

        // ------------------------------------------------------------------
        // Guard 1 — Effective enablement (Task 17.5; Req 5 AC 5 + AC 10).
        //
        // Authoritative interpretation (design.md §3.5 pseudocode + tasks.md
        // §17.5 explanatory note):
        //
        //     effectiveEnabled = config.tlsJa3Enabled
        //                     && (perApp?.tlsJa3EnabledOverride != false)
        //
        //   * Req 5 AC 5 is absolute: when `tls_ja3_enabled == false`, NO
        //     TLS call is intercepted — a per-app override of `true` MUST
        //     NOT be able to turn the hook back on, because that would
        //     contradict the profile-global kill-switch.
        //   * Req 5 AC 10 allows the per-app override to *disable* the
        //     hook for a specific Target_App while it is globally enabled
        //     (override == false). An override of `true` is the explicit
        //     "opt in to the global policy" signal and behaves identically
        //     to `null` (inherit global), as does the missing-rule case.
        //
        // This differs from the `effectiveEnabled = override ?: global`
        // pattern used by SkipLockscreen / A11yHide, because those modules
        // do NOT have an equivalent of Req 5 AC 5's absolute global gate.
        // ------------------------------------------------------------------
        if (!config.tlsJa3Enabled) return // Req 5 AC 5 — hard global gate.
        val perApp = config.getPerAppRule(pkg)
        if (perApp?.tlsJa3EnabledOverride == false) {
            // Req 5 AC 10 — per-app forced-disable. Log for diagnostic
            // visibility (matches InstallTimeHook's per-app skip pattern).
            log("install: tlsJa3EnabledOverride=false (per-app), skip for pkg=$pkg")
            return
        }

        // ------------------------------------------------------------------
        // Guard 2 — resolve the configured profile (Req 5 AC 6).
        //
        // An unknown profile ID is a *user-visible configuration error*,
        // so we log AND escalate through CrashReportBridge. This is
        // explicitly distinct from Req 5 AC 9's "Conscrypt absent" silent
        // branch below — see design.md §6.1 error matrix.
        // ------------------------------------------------------------------
        val profileId = config.tlsJa3Profile
        val profile = TlsJa3PresetRegistry.PRESETS[profileId]
        if (profile == null) {
            val msg = "unknown tls_ja3_profile: '$profileId' " +
                "(known: ${TlsJa3PresetRegistry.PRESETS.keys.sorted()})"
            log(msg)
            CrashReportBridge.reportHookException(
                IllegalArgumentException(msg),
                hookClass = "TlsJa3Hook",
                targetMethod = "config.validation",
                targetPackage = pkg
            )
            return
        }

        // Task 17.6 runtime integrity check — if the active profile still
        // carries PLACEHOLDER_JA3_MD5, log loudly and forward a diagnostic
        // exception to CrashReportBridge so QA builds surface unsampled
        // profiles in logcat. See `Tiger/android/xposed/docs/JA3_SAMPLING.md`
        // for the runbook that replaces placeholders with real-device
        // samples. The hook still installs — we want the rewrite pipeline
        // to run so end-to-end testing is possible against placeholder
        // values — but every production-bound build must resolve this
        // warning before shipping.
        if (profile.expectedJa3Md5 == TlsJa3PresetRegistry.PLACEHOLDER_JA3_MD5) {
            val warn = "tls_ja3_profile '${profile.profileId}' is using PLACEHOLDER values " +
                "(expectedJa3Md5=PLACEHOLDER_JA3_MD5). Run JA3_SAMPLING.md before shipping."
            log(warn)
            CrashReportBridge.reportHookException(
                IllegalStateException(warn),
                hookClass = "TlsJa3Hook",
                targetMethod = "config.validation.placeholder",
                targetPackage = pkg,
            )
            // Do NOT return — let the rewrite pipeline install so developers
            // can exercise it against placeholder values during integration.
        }

        // ------------------------------------------------------------------
        // Guard 3 — locate `org.conscrypt.NativeCrypto` (Task 17.2; Req 5
        // AC 1 + AC 9).
        //
        // Conscrypt ships with AOSP since Android 10 and is the default
        // TLS `Provider` on every version we target, but OEM ROMs may
        // substitute it, and obfuscated apps may bundle their own TLS
        // stack. Either case is a *normal adaptation failure*: log via
        // `XposedBridge.log` only and exit — do NOT escalate through
        // `CrashReportBridge.reportHookException` (see design.md §6.1
        // error matrix row 1).
        // ------------------------------------------------------------------
        val ncCls: Class<*> = try {
            XposedHelpers.findClass("org.conscrypt.NativeCrypto", lpparam.classLoader)
        } catch (e: XposedHelpers.ClassNotFoundError) {
            log("Conscrypt NativeCrypto not present for pkg=$pkg — skipping (Req 5 AC 9)")
            return
        } catch (e: ClassNotFoundException) {
            // Defence-in-depth: some LSPosed builds surface the checked
            // exception instead of the Xposed-native error.
            log("Conscrypt NativeCrypto not present for pkg=$pkg — skipping (Req 5 AC 9)")
            return
        }

        // ------------------------------------------------------------------
        // Task 17.2 — enumerate target methods on `NativeCrypto`.
        //
        // `declaredMethods.filter { it.name in HOOK_METHOD_NAMES }` mirrors
        // the InstallTimeHook pattern: it captures every overload of each
        // target name without hard-coding a JNI signature (Conscrypt
        // introduced a `(long, String[], long)` variant that takes a
        // SessionContext in some AOSP minors; enumerating by name covers
        // both that variant and the canonical `(long, String[])` / the
        // `SSL_set1_curves_list(long, String)` / the
        // `SSL_set_alpn_protos(long, byte[])` shapes used by upstream
        // Conscrypt without a per-version switch).
        // ------------------------------------------------------------------
        val overloads: List<Method> = try {
            ncCls.declaredMethods.filter { it.name in HOOK_METHOD_NAMES }
        } catch (t: Throwable) {
            CrashReportBridge.reportHookException(
                t,
                hookClass = "TlsJa3Hook",
                targetMethod = "declaredMethods:org.conscrypt.NativeCrypto",
                targetPackage = pkg,
            )
            return
        }

        if (overloads.isEmpty()) {
            // A Conscrypt without any of the targeted JNI bindings is
            // almost certainly a severely stripped build — fall through
            // silently per Req 5 AC 9 rather than crash-reporting.
            log(
                "install: no matching NativeCrypto overloads for pkg=$pkg — " +
                    "skipping (Req 5 AC 9)"
            )
            return
        }

        // Register one HotSwappableHook per overload (Req 5 AC 8). Each
        // overload gets its own handler so the reflective method identity
        // in `CrashReportBridge` diagnostics is accurate.
        var registered = 0
        for (method in overloads) {
            val methodName = method.name
            val targetMethod = "${ncCls.name}.$methodName${method.parameterSignature()}"
            try {
                val hook = HotSwappableHook(object : HookHandler() {
                    override val handlerName: String = "TlsJa3.$methodName"

                    override fun beforeHookedMethod(param: XC_MethodHook.MethodHookParam) {
                        try {
                            // Req 5 AC 4 — rewrite the ClientHello argument
                            // appropriate to this method. `param.args[1]`
                            // is the caller-supplied second argument on
                            // every overload below; index 0 is always the
                            // `long` SSL pointer/handle.
                            when {
                                // SSL_{CTX_,}set_cipher_lists(long, String[])
                                // Conscrypt 1.x variants pass the OpenSSL
                                // cipher name list as a String[] (bottom-
                                // of-stack call, so hitting either the CTX
                                // or the per-SSL form is sufficient —
                                // TODO: design.md §3.5 §9 ordering caveat).
                                methodName.contains("cipher", ignoreCase = true) -> {
                                    param.args[1] = cipherIdsToNames(profile.cipherSuites)
                                }
                                // SSL_set1_curves_list(long, String)
                                // Conscrypt's binding is a string joined
                                // with ":" upstream, but Tiger's current
                                // reproduction of Panda's BoringSSL contract
                                // uses "-" as separator; revisit in Task
                                // 17.6 once real-device samples are pulled.
                                methodName.contains("curves", ignoreCase = true) -> {
                                    param.args[1] = curveIdsToList(profile.ellipticCurves)
                                }
                                // SSL_set_alpn_protos(long, byte[])
                                //
                                // ALPN takes a length-prefixed wire-format
                                // blob (`[len]["h2"][len]["http/1.1"]...`),
                                // NOT a plain String[] — constructing that
                                // correctly requires deriving the ALPN
                                // string list from `profile.extensions`
                                // (extension id 16's payload). Full wire
                                // assembly arrives in Task 17.3's ALPN
                                // continuation; leave the original bytes
                                // in place so this handshake still
                                // succeeds (Req 5 AC 4 allows uncorrupted
                                // ClientHellos to keep native parameters).
                                methodName.contains("alpn", ignoreCase = true) -> {
                                    // TODO(Task 17.3 ALPN wire-format):
                                    //  build the length-prefixed ALPN byte
                                    //  array from profile.extensions and
                                    //  overwrite param.args[1].
                                    log("alpn rewrite pending wire-format impl; leaving args[1] native for $targetMethod")
                                }
                            }
                            // Task 17.4 — HookTracer emission on successful
                            // rewrite (Req 5 AC 7). Tracer-scoped: the
                            // `Main.hookTracerEnabled` guard inside
                            // `HookTracerBridge.tracePoint` provides the
                            // zero-overhead fast path when tracing is off,
                            // so no outer `if` is needed here.
                            HookTracerBridge.tracePoint(
                                "tls_ja3",
                                mapOf(
                                    "profile" to profile.profileId,
                                    "pkg" to pkg,
                                    "method" to methodName,
                                ),
                            )
                        } catch (t: Throwable) {
                            // Req 5 AC 4 — a rewrite failure must NOT
                            // propagate into Conscrypt (that would abort
                            // the handshake with a spurious error). Log
                            // and let the original arg through so this
                            // ClientHello simply retains its native
                            // five-tuple (matches design.md §3.5 error
                            // table row 4).
                            XposedBridge.log(
                                "[$TAG] rewrite failed for $targetMethod: " +
                                    "${t.javaClass.simpleName}: ${t.message}"
                            )
                        }
                    }
                })
                XposedBridge.hookMethod(method, hook)
                registered++
            } catch (e: NoSuchMethodError) {
                // Design.md §6.1 matrix row 3: per-overload signature
                // mismatch → CrashReportBridge escalation, continue.
                CrashReportBridge.reportHookException(
                    e,
                    hookClass = "TlsJa3Hook",
                    targetMethod = targetMethod,
                    targetPackage = pkg,
                )
            } catch (e: Throwable) {
                // Cross-cutting constraint 5 — isolate hookMethod failures
                // so one broken overload does not cascade.
                CrashReportBridge.reportHookException(
                    e,
                    hookClass = "TlsJa3Hook",
                    targetMethod = targetMethod,
                    targetPackage = pkg,
                )
            }
        }

        log(
            "install: registered $registered/${overloads.size} NativeCrypto overload(s) " +
                "for pkg=$pkg profile=${profile.profileId}"
        )
    }

    // ========================================================================
    // Task 17.2 — Conscrypt method-name registry
    // ========================================================================

    /**
     * Names of `org.conscrypt.NativeCrypto` methods whose second argument we
     * want to rewrite to impose `profile.cipherSuites` / `ellipticCurves` /
     * ALPN onto the outgoing ClientHello (Req 5 AC 1 / AC 4). Every declared
     * overload of each name is hooked individually by [install].
     *
     * - `SSL_CTX_set_cipher_lists` — per-SSL_CTX cipher list (affects every
     *   SSL spawned from the context).
     * - `SSL_set_cipher_lists` — per-SSL cipher list (bottom-layer fallback
     *   for Conscrypt builds that skip the CTX path).
     * - `SSL_set1_curves_list` — named-group / elliptic-curve list.
     * - `SSL_set_alpn_protos` — ALPN wire blob (Task 17.3's wire-format
     *   continuation; stubbed in 17.2).
     */
    private val HOOK_METHOD_NAMES: Set<String> = setOf(
        "SSL_CTX_set_cipher_lists",
        "SSL_set_cipher_lists",
        "SSL_set1_curves_list",
        "SSL_set_alpn_protos",
    )

    // ========================================================================
    // Task 17.3 — IANA cipher / named-group → OpenSSL-name translation
    // ========================================================================

    /**
     * IANA cipher-suite ID → OpenSSL / BoringSSL name (design.md §3.5 and
     * [OpenSSL ciphers(1)](https://www.openssl.org/docs/manmaster/man1/openssl-ciphers.html)).
     *
     * Covers the cipher IDs referenced by every shipped preset in
     * [TlsJa3PresetRegistry.PRESETS] so the `cipherIdsToNames` translation
     * never returns an empty array for a valid profile. TLS 1.3 ciphers
     * keep their IANA name ("TLS_AES_128_GCM_SHA256" etc.) because that is
     * also what BoringSSL's internal table uses; TLS 1.2 ciphers use the
     * classic OpenSSL shorthand ("ECDHE-RSA-AES128-GCM-SHA256").
     *
     * Task 17.3 note on coverage: every entry below is referenced by at
     * least one preset's `cipherSuites` array. Unknown IDs are silently
     * dropped by [cipherIdsToNames] rather than thrown — the per-handshake
     * catch in [install] would already route a thrown error to the "log +
     * preserve native params" branch, but a silent drop keeps successful
     * rewrites alive when a profile mixes known ciphers with a single
     * future-addition ID (design.md §3.5 error table row 4 "本次握手不改写"
     * applies strictly to hard failures).
     */
    private val CIPHER_ID_TO_OPENSSL_NAME: Map<Int, String> = mapOf(
        // --- TLS 1.3 AEAD ciphers (RFC 8446) ---
        0x1301 to "TLS_AES_128_GCM_SHA256",
        0x1302 to "TLS_AES_256_GCM_SHA384",
        0x1303 to "TLS_CHACHA20_POLY1305_SHA256",
        // --- TLS 1.2 ECDHE AEAD suites ---
        0xC02B to "ECDHE-ECDSA-AES128-GCM-SHA256",
        0xC02F to "ECDHE-RSA-AES128-GCM-SHA256",
        0xC02C to "ECDHE-ECDSA-AES256-GCM-SHA384",
        0xC030 to "ECDHE-RSA-AES256-GCM-SHA384",
        0xCCA9 to "ECDHE-ECDSA-CHACHA20-POLY1305",
        0xCCA8 to "ECDHE-RSA-CHACHA20-POLY1305",
        // --- TLS 1.2 ECDHE CBC legacy (present in OkHttp MODERN + AOSP) ---
        0xC013 to "ECDHE-RSA-AES128-SHA",
        0xC014 to "ECDHE-RSA-AES256-SHA",
        // --- TLS 1.2 RSA-kex AEAD / CBC legacy ---
        0x009C to "AES128-GCM-SHA256",
        0x009D to "AES256-GCM-SHA384",
        0x002F to "AES128-SHA",
        0x0035 to "AES256-SHA",
        0x000A to "DES-CBC3-SHA",
    )

    /**
     * Named-group / elliptic-curve ID → curve name accepted by
     * `SSL_set1_curves_list` (RFC 8446 §4.2.7 +
     * [BoringSSL's group table](https://boringssl.googlesource.com/boringssl/+/refs/heads/master/ssl/ssl_key_share.cc)).
     * Covers every curve referenced by shipped presets.
     */
    private val CURVE_ID_TO_NAME: Map<Int, String> = mapOf(
        29 to "X25519",
        23 to "P-256",
        24 to "P-384",
        25 to "P-521",
        30 to "X448",
    )

    /**
     * Translate a profile's `cipherSuites` IntArray into the OpenSSL-name
     * String[] that `SSL_{CTX_,}set_cipher_lists` expects.
     *
     * GREASE values (RFC 8701) are filtered out: BoringSSL re-injects its
     * own GREASE values at the wire layer, so passing an incoming GREASE
     * cipher name back into `SSL_set_cipher_lists` would either be
     * rejected as unknown or produce a double-GREASE ClientHello. The
     * canonical GREASE check is "both low nibbles are 0xA" — expressed
     * here as `(id and 0x0F0F) == 0x0A0A` to keep the predicate a single
     * constant-time mask instead of iterating the 16-entry GREASE table.
     */
    private fun cipherIdsToNames(ids: IntArray): Array<String> {
        return ids
            .filter { (it and 0x0F0F) != 0x0A0A }
            .mapNotNull { CIPHER_ID_TO_OPENSSL_NAME[it] }
            .toTypedArray()
    }

    /**
     * Translate a profile's `ellipticCurves` IntArray into the "-"-joined
     * string that `SSL_set1_curves_list` consumes.
     *
     * Uses the same GREASE filter as [cipherIdsToNames] for the same
     * reason: letting BoringSSL re-inject the GREASE group rather than
     * trying to pass one through.
     *
     * The separator is "-" (design.md §3.5 sample), which matches Tiger's
     * current contract; Task 17.6 real-device sampling may surface ":" as
     * the Conscrypt-native separator — revisit then.
     */
    private fun curveIdsToList(ids: IntArray): String {
        return ids
            .filter { (it and 0x0F0F) != 0x0A0A }
            .mapNotNull { CURVE_ID_TO_NAME[it] }
            .joinToString("-")
    }

    // ========================================================================
    // Reflection helpers
    // ========================================================================

    /**
     * Compact parameter signature for log / `CrashReportBridge` diagnostics,
     * e.g. `"(long,String[])"`. Mirrors `InstallTimeHook.parameterSignature`.
     */
    private fun Method.parameterSignature(): String {
        if (parameterTypes.isEmpty()) return "()"
        return parameterTypes.joinToString(prefix = "(", postfix = ")") { it.simpleName }
    }

    // ========================================================================
    // Logging
    // ========================================================================

    private fun log(message: String) {
        XposedBridge.log("[$TAG] $message")
    }
}

/**
 * Five-tuple record of a real-device-sampled TLS ClientHello, authoritative
 * input to [TlsJa3Hook]'s rewrite pipeline (design.md §3.5).
 *
 * Every field maps directly to one component of the canonical JA3 string
 * `"{TLSVersion},{CipherSuites},{Extensions},{EllipticCurves},{ECPointFormats}"`
 * as defined by [Salesforce JA3](https://github.com/salesforce/ja3):
 *
 * | Field | JA3 element | Example encoding |
 * |-------|-------------|------------------|
 * | [tlsVersion] | 1 | `771` (TLS 1.2) or `772` (TLS 1.3) — the outer record version advertised by `ClientHello` |
 * | [cipherSuites] | 2 | IANA cipher-suite IDs in wire order (GREASE values e.g. `0x0A0A` included where real clients emit them) |
 * | [extensions] | 3 | TLS extension IDs in wire order (e.g. `0,23,65281,10,11,35,16,5,13,18,51,45,43,27,17513`) |
 * | [ellipticCurves] | 4 | Named-group IDs in wire order (e.g. `29,23,24` = X25519, P-256, P-384) |
 * | [ellipticCurvePointFormats] | 5 | EC-point-format IDs (nearly always `0` = uncompressed) |
 *
 * [expectedJa3Md5] is the *MD5 over the JA3 string*, not over the five-tuple
 * bytes. Its presence lets Task 17.7 property-test the rewrite pipeline
 * without re-deriving the JA3 from the five tuple.
 *
 * Fields use `IntArray` (not `List<Int>`) because Conscrypt's native
 * bindings ultimately receive primitive arrays and because the full
 * registry lives in a `Map<String, TlsJa3Profile>` static initializer —
 * `IntArray` is the smaller, allocation-free wire representation. Tests
 * must use `.contentEquals` / `.contentHashCode` instead of the synthetic
 * `equals` on `data class` when arrays are involved.
 *
 * **Placeholder data caveat.** Preset values committed as part of Task
 * 17.1 use *plausible-but-unverified* arrays so the registry compiles and
 * can be wired into `Main.installOptionalHooks` end-to-end. Every
 * `profileId` carries a `TODO(Task 17.6)` marker in
 * [TlsJa3PresetRegistry.PRESETS] directing the implementer to replace the
 * placeholder with a real-device sample before shipping.
 *
 * @property profileId Stable ID referenced by `ConfigPayload.tlsJa3Profile`.
 *   Format: `<client>_<version>_android_<major>` (e.g.
 *   `"chrome_120_android_14"`). This is the contract surfaced to the
 *   Tiger_App UI profile picker (Task 17.10).
 * @property tlsVersion Outer TLS version advertised in `ClientHello`
 *   (JA3 element 1). `771` for TLS 1.2, `772` for TLS 1.3.
 * @property cipherSuites IANA cipher IDs in the exact order the sampled
 *   client emits them (JA3 element 2). Must include GREASE where
 *   observed — GREASE filtering is done by the JA3 computation itself,
 *   not by us.
 * @property extensions TLS extension IDs in wire order (JA3 element 3).
 *   Order-sensitive: JA3 MD5 differs on reordering.
 * @property ellipticCurves Named-group IDs (JA3 element 4).
 * @property ellipticCurvePointFormats EC-point-format IDs (JA3 element 5).
 * @property expectedJa3Md5 32-char lowercase hex — the MD5 of the
 *   canonical JA3 string. Used by Task 17.7's property test as the
 *   oracle, and by downstream CI (future) as a regression anchor.
 */
data class TlsJa3Profile(
    val profileId: String,
    val tlsVersion: Int,
    val cipherSuites: IntArray,
    val extensions: IntArray,
    val ellipticCurves: IntArray,
    val ellipticCurvePointFormats: IntArray,
    val expectedJa3Md5: String
) {
    // Array-aware equality so the generated `data class` semantics stay
    // sensible in tests / map-keying. `data class` on its own compares
    // arrays by reference identity, which would make two byte-identical
    // profiles non-equal.
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is TlsJa3Profile) return false
        if (profileId != other.profileId) return false
        if (tlsVersion != other.tlsVersion) return false
        if (!cipherSuites.contentEquals(other.cipherSuites)) return false
        if (!extensions.contentEquals(other.extensions)) return false
        if (!ellipticCurves.contentEquals(other.ellipticCurves)) return false
        if (!ellipticCurvePointFormats.contentEquals(other.ellipticCurvePointFormats)) return false
        if (expectedJa3Md5 != other.expectedJa3Md5) return false
        return true
    }

    override fun hashCode(): Int {
        var result = profileId.hashCode()
        result = 31 * result + tlsVersion
        result = 31 * result + cipherSuites.contentHashCode()
        result = 31 * result + extensions.contentHashCode()
        result = 31 * result + ellipticCurves.contentHashCode()
        result = 31 * result + ellipticCurvePointFormats.contentHashCode()
        result = 31 * result + expectedJa3Md5.hashCode()
        return result
    }
}

/**
 * Static registry of shippable JA3 profiles (Req 5 AC 3 — "not fewer than
 * five presets"). Consumed by [TlsJa3Hook.install] to resolve the
 * `tlsJa3Profile` configuration string into an actionable
 * [TlsJa3Profile].
 *
 * ## Preset roster (Task 17.1 skeleton)
 *
 * | ID | Real client | Android major | Status |
 * |----|-------------|---------------|--------|
 * | `chrome_120_android_14` | Chrome for Android 120 | 14 | placeholder — pending 17.6 |
 * | `firefox_121_android_13` | Firefox 121 | 13 | placeholder — pending 17.6 |
 * | `httpsurlconnection_android_12` | AOSP `HttpsURLConnection` | 12 | placeholder — pending 17.6 |
 * | `okhttp_modern_android_13` | Modern OkHttp (4.12+) over Conscrypt | 13 | placeholder — pending 17.6 |
 * | `edge_120_android_14` | Microsoft Edge 120 (Chromium-based) | 14 | placeholder — pending 17.6 |
 *
 * ## Placeholder data notice
 *
 * **Every [TlsJa3Profile] below carries `<placeholder>` five-tuples and
 * zero `expectedJa3Md5`.** Task 17.6 — *Real-device JA3 sampling* — is
 * the single authoritative source for the final values. DO NOT merge a
 * release that still has placeholder values, because:
 *
 * - The `expectedJa3Md5` field is what Task 17.7's property test asserts
 *   against. Placeholder zeros would make the test pass trivially while
 *   the rewrite pipeline mis-behaves.
 * - The Tiger_App UI profile picker (Task 17.10) reads this registry —
 *   surfacing unverified profiles to end users is a privacy regression
 *   (they would believe they are hidden behind "Chrome 120 on Android 14"
 *   while actually emitting an unrelated JA3).
 *
 * Each preset carries a `TODO(Task 17.6)` KDoc line the implementer
 * must resolve when committing sampled values.
 */
object TlsJa3PresetRegistry {

    /**
     * Canonical map `profileId → TlsJa3Profile`. Backed by a `LinkedHashMap`
     * via `linkedMapOf` so iteration order is the declaration order — the
     * Tiger_App UI profile picker (Task 17.10) relies on deterministic
     * ordering for its dropdown.
     */
    val PRESETS: Map<String, TlsJa3Profile> = linkedMapOf(
        // TODO(Task 17.6): sample from a real Chrome 120 on Android 14
        //  (Pixel 7 / arm64-v8a recommended) against tls.peet.ws and
        //  replace every field below with the observed five-tuple +
        //  JA3 MD5.
        "chrome_120_android_14" to TlsJa3Profile(
            profileId = "chrome_120_android_14",
            tlsVersion = 771, // TLS 1.2 record version with TLS 1.3 supported_versions ext
            cipherSuites = intArrayOf(
                // <placeholder> — typical Chromium TLS 1.3 cipher order incl. GREASE
                0x0A0A, 0x1301, 0x1302, 0x1303, 0xC02B, 0xC02F,
                0xC02C, 0xC030, 0xCCA9, 0xCCA8, 0xC013, 0xC014,
                0x009C, 0x009D, 0x002F, 0x0035
            ),
            extensions = intArrayOf(
                // <placeholder> — typical Chromium extension ordering incl. GREASE
                0x0A0A, 0, 23, 65281, 10, 11, 35, 16, 5, 13, 18, 51, 45, 43, 27, 17513, 0x2A2A
            ),
            ellipticCurves = intArrayOf(
                // <placeholder> — X25519 + P-256 + P-384 with Chromium GREASE
                0x0A0A, 29, 23, 24
            ),
            ellipticCurvePointFormats = intArrayOf(0),
            expectedJa3Md5 = PLACEHOLDER_JA3_MD5 // TODO(Task 17.6): replace with real-device sample
        ),

        // TODO(Task 17.6): sample from a real Firefox 121 on Android 13
        //  against tls.peet.ws and replace every field below.
        "firefox_121_android_13" to TlsJa3Profile(
            profileId = "firefox_121_android_13",
            tlsVersion = 771,
            cipherSuites = intArrayOf(
                // <placeholder> — Firefox NSS default ordering (no GREASE)
                0x1301, 0x1303, 0x1302, 0xC02B, 0xC02F, 0xCCA9,
                0xCCA8, 0xC02C, 0xC030, 0xC013, 0xC014, 0x009C,
                0x009D, 0x002F, 0x0035
            ),
            extensions = intArrayOf(
                // <placeholder> — Firefox extension ordering differs from Chromium
                0, 23, 65281, 10, 11, 16, 5, 34, 51, 43, 13, 45, 28, 27
            ),
            ellipticCurves = intArrayOf(29, 23, 24, 25),
            ellipticCurvePointFormats = intArrayOf(0),
            expectedJa3Md5 = PLACEHOLDER_JA3_MD5 // TODO(Task 17.6): replace with real-device sample
        ),

        // TODO(Task 17.6): sample from AOSP Android 12 HttpsURLConnection
        //  (Pixel 5 stock) against tls.peet.ws and replace every field.
        "httpsurlconnection_android_12" to TlsJa3Profile(
            profileId = "httpsurlconnection_android_12",
            tlsVersion = 771,
            cipherSuites = intArrayOf(
                // <placeholder> — Conscrypt default cipher set on Android 12
                0x1301, 0x1302, 0x1303, 0xC02B, 0xC02F, 0xCCA9,
                0xCCA8, 0xC02C, 0xC030, 0xC013, 0xC014, 0x009C,
                0x009D, 0x002F, 0x0035, 0x000A
            ),
            extensions = intArrayOf(
                // <placeholder> — AOSP Conscrypt without Chromium's GREASE
                0, 23, 65281, 10, 11, 35, 13, 51, 45, 43, 18, 16, 5
            ),
            ellipticCurves = intArrayOf(29, 23, 24),
            ellipticCurvePointFormats = intArrayOf(0),
            expectedJa3Md5 = PLACEHOLDER_JA3_MD5 // TODO(Task 17.6): replace with real-device sample
        ),

        // TODO(Task 17.6): sample from a modern OkHttp (4.12+) client on
        //  Android 13 against tls.peet.ws and replace every field.
        "okhttp_modern_android_13" to TlsJa3Profile(
            profileId = "okhttp_modern_android_13",
            tlsVersion = 771,
            cipherSuites = intArrayOf(
                // <placeholder> — OkHttp MODERN_TLS connection spec over Conscrypt
                0x1301, 0x1302, 0x1303, 0xC02B, 0xC02F, 0xCCA9,
                0xCCA8, 0xC02C, 0xC030, 0xC013, 0xC014, 0x009C,
                0x009D, 0x002F, 0x0035
            ),
            extensions = intArrayOf(
                // <placeholder> — OkHttp's ConnectionSpec shapes this set
                0, 23, 65281, 10, 11, 35, 13, 51, 45, 43, 18, 16, 5
            ),
            ellipticCurves = intArrayOf(29, 23, 24),
            ellipticCurvePointFormats = intArrayOf(0),
            expectedJa3Md5 = PLACEHOLDER_JA3_MD5 // TODO(Task 17.6): replace with real-device sample
        ),

        // TODO(Task 17.6): sample from Microsoft Edge 120 on Android 14
        //  (Chromium-based but ships slightly different ALPN / extension
        //  ordering vs. upstream Chrome). Replace every field below.
        "edge_120_android_14" to TlsJa3Profile(
            profileId = "edge_120_android_14",
            tlsVersion = 771,
            cipherSuites = intArrayOf(
                // <placeholder> — Edge inherits Chromium ordering incl. GREASE
                0x0A0A, 0x1301, 0x1302, 0x1303, 0xC02B, 0xC02F,
                0xC02C, 0xC030, 0xCCA9, 0xCCA8, 0xC013, 0xC014,
                0x009C, 0x009D, 0x002F, 0x0035
            ),
            extensions = intArrayOf(
                // <placeholder> — Edge diverges from Chrome primarily in ALPN order
                0x0A0A, 0, 23, 65281, 10, 11, 35, 16, 5, 13, 18, 51, 45, 43, 27, 17513, 0x2A2A
            ),
            ellipticCurves = intArrayOf(0x0A0A, 29, 23, 24),
            ellipticCurvePointFormats = intArrayOf(0),
            expectedJa3Md5 = PLACEHOLDER_JA3_MD5 // TODO(Task 17.6): replace with real-device sample
        )
    )

    /**
     * All-zero 32-char hex sentinel flagging an **unsampled** JA3 profile.
     * Task 17.6 will replace every occurrence with an MD5 observed from a
     * real-device sample. A runtime integrity check (also added in Task
     * 17.6) scans [PRESETS] for profiles still carrying this sentinel and
     * warns on `XposedBridge.log` — preventing placeholder profiles from
     * reaching production without being noticed.
     */
    const val PLACEHOLDER_JA3_MD5: String = "00000000000000000000000000000000"
}
