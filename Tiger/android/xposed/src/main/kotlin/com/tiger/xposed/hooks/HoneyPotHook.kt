package com.tiger.xposed.hooks

import android.annotation.SuppressLint
import android.content.ContentResolver
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Bundle
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage
import com.tiger.xposed.bridge.ConfigBridge
import com.tiger.xposed.bridge.ConfigBridge.HoneyPotMaskConfig
import com.tiger.xposed.util.HookHandler
import com.tiger.xposed.util.HotSwappableHook

/**
 * Advertising ID / Attribution honeypot hooks.
 *
 * This hook module intercepts ALL advertising and tracking identifier queries
 * and returns per-Profile spoofed values to poison tracking systems. Target apps
 * believe they have identified the device, but actually receive a unique virtual
 * identity controlled by the user.
 *
 * Covered surfaces:
 * 1. **Google Advertising ID (AAID)** — AdvertisingIdClient.Info.getId()
 * 2. **OAID** — Huawei/MSA Open Anonymous Device Identifier (Chinese devices)
 * 3. **VAID** — Vivo Anonymous Device Identifier
 * 4. **TIFA** — Samsung Tracking Identifier For Advertising
 * 5. **Install Referrer** — Google Play InstallReferrerClient API
 * 6. **Facebook Referrer** — FB Install Referrer ContentProvider
 * 7. **Attribution SDKs** — Adjust, AppsFlyer, Branch, Kochava device IDs
 *
 * Always installed regardless of per-app rules (anti-tracking is universal).
 *
 * Requirements: 31.1, 31.2, 31.3, 31.4, 31.5
 */
@SuppressLint("PrivateApi", "DiscouragedPrivateApi")
object HoneyPotHook {

    private const val TAG = "Tiger.HoneyPot"

    /**
     * Install all honeypot hooks for the target package.
     *
     * @param lpparam the loaded package parameters from Xposed framework
     * @param config the active profile configuration containing all spoof values
     */
    fun install(lpparam: XC_LoadPackage.LoadPackageParam, config: ConfigBridge.ConfigPayload) {
        val honeyPot = config.honeyPot

        // Skip if no honeypot config is set at all
        if (isConfigEmpty(honeyPot)) {
            log("install: No honeypot config for ${lpparam.packageName}, skipping")
            return
        }

        // 1. Google Advertising ID (AAID)
        hookGoogleAdvertisingId(lpparam.classLoader, honeyPot)

        // 2. OAID — Huawei HMS / MSA (Mobile Security Alliance) OAID
        hookOaid(lpparam.classLoader, honeyPot)

        // 3. VAID — Vivo Anonymous Device Identifier
        hookVaid(lpparam.classLoader, honeyPot)

        // 4. TIFA — Samsung Tracking Identifier For Advertising
        hookTifa(lpparam.classLoader, honeyPot)

        // 5. Install Referrer — Google Play Install Referrer API
        hookInstallReferrer(lpparam.classLoader, honeyPot)

        // 6. Facebook Install Referrer
        hookFacebookReferrer(lpparam.classLoader, honeyPot)

        // 7. Attribution SDK IDs (Adjust, AppsFlyer, Branch, Kochava)
        hookAttributionSdks(lpparam.classLoader, honeyPot)

        log("install: All honeypot hooks installed for ${lpparam.packageName}")
    }

    /**
     * Check if the honeypot config is essentially empty (nothing to spoof).
     */
    private fun isConfigEmpty(config: HoneyPotMaskConfig): Boolean {
        return config.aaid.isEmpty() &&
            config.oaid.isEmpty() &&
            config.vaid.isEmpty() &&
            config.tifa.isEmpty() &&
            config.fbReferrer.isEmpty() &&
            config.installReferrerJson.isEmpty() &&
            config.adjustId.isEmpty() &&
            config.appsflyerId.isEmpty() &&
            config.branchId.isEmpty() &&
            config.kochavaId.isEmpty()
    }


    // ========================================================================
    // 1. Google Advertising ID (AAID)
    // ========================================================================

    /**
     * Hook Google Play Services Advertising ID retrieval.
     *
     * Target classes:
     * - `com.google.android.gms.ads.identifier.AdvertisingIdClient$Info` — getId()
     * - `com.google.android.gms.ads.identifier.AdvertisingIdClient` — getAdvertisingIdInfo()
     * - ContentProvider query to `com.google.android.gms.ads.identifier` authority
     *
     * The AAID is a UUID format string (e.g., "38400000-8cf0-11bd-b23e-10b96e40000d").
     */
    private fun hookGoogleAdvertisingId(classLoader: ClassLoader, config: HoneyPotMaskConfig) {
        if (config.aaid.isEmpty()) return

        // Hook AdvertisingIdClient$Info.getId()
        try {
            val infoClass = XposedHelpers.findClass(
                "com.google.android.gms.ads.identifier.AdvertisingIdClient\$Info",
                classLoader
            )

            XposedHelpers.findAndHookMethod(
                infoClass, "getId",
                HotSwappableHook(object : HookHandler() {
                    override val handlerName = "AdvertisingIdClient.Info.getId"

                    override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                        param.result = config.aaid
                    }
                })
            )

            log("hookGoogleAdvertisingId: Info.getId() hooked")
        } catch (_: XposedHelpers.ClassNotFoundError) {
            // GMS ads library not present in this app — normal for non-ad apps
        } catch (e: Throwable) {
            logError("hookGoogleAdvertisingId: Info.getId() hook failed", e)
        }

        // Hook AdvertisingIdClient.getAdvertisingIdInfo() — returns Info object
        // We hook the Info object's getId() above, but some apps cache the Info object
        // and call getId() later. Also hook the static method to intercept early.
        try {
            val clientClass = XposedHelpers.findClass(
                "com.google.android.gms.ads.identifier.AdvertisingIdClient",
                classLoader
            )

            // getAdvertisingIdInfo(Context) — static method returning Info
            XposedHelpers.findAndHookMethod(
                clientClass, "getAdvertisingIdInfo",
                "android.content.Context",
                HotSwappableHook(object : HookHandler() {
                    override val handlerName = "AdvertisingIdClient.getAdvertisingIdInfo"

                    override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                        val info = param.result ?: return
                        // Set the internal ID field directly via reflection
                        try {
                            val idField = info.javaClass.getDeclaredField("zzb")
                            idField.isAccessible = true
                            idField.set(info, config.aaid)
                        } catch (_: NoSuchFieldException) {
                            // Try alternative field names across GMS versions
                            try {
                                val idField = info.javaClass.getDeclaredField("mId")
                                idField.isAccessible = true
                                idField.set(info, config.aaid)
                            } catch (_: Throwable) {
                                // getId() hook above will still catch it
                            }
                        }
                    }
                })
            )

            log("hookGoogleAdvertisingId: getAdvertisingIdInfo() hooked")
        } catch (_: XposedHelpers.ClassNotFoundError) {
            // GMS not present
        } catch (e: Throwable) {
            logError("hookGoogleAdvertisingId: getAdvertisingIdInfo() hook failed", e)
        }

        // Hook ContentProvider-based AAID query (some apps query directly)
        // Authority: com.google.android.gms.ads.identifier
        hookContentProviderQuery(
            classLoader,
            "content://com.google.android.gms.ads.identifier",
            "advertising_id",
            config.aaid
        )
    }

    // ========================================================================
    // 2. OAID — Open Anonymous Device Identifier (Chinese devices)
    // ========================================================================

    /**
     * Hook OAID retrieval for Chinese device ecosystems.
     *
     * OAID is provided by:
     * - Huawei HMS: `com.huawei.hms.ads.identifier.AdvertisingIdClient`
     * - MSA (Mobile Security Alliance): `com.bun.miitmdid.core.MdidSdkHelper`
     * - Direct IIdentifierService AIDL interface
     * - Various manufacturer-specific implementations
     *
     * The OAID is a UUID format string similar to AAID.
     */
    private fun hookOaid(classLoader: ClassLoader, config: HoneyPotMaskConfig) {
        if (config.oaid.isEmpty()) return

        // --- Huawei HMS AdvertisingIdClient ---
        hookHuaweiOaid(classLoader, config)

        // --- MSA SDK (Mobile Security Alliance / 移动安全联盟) ---
        hookMsaOaid(classLoader, config)

        // --- Direct AIDL IIdentifierService ---
        hookIdentifierService(classLoader, config)

        // --- Samsung Ads ID (alternative OAID path) ---
        hookSamsungOaid(classLoader, config)
    }

    /**
     * Hook Huawei HMS Advertising ID (OAID via HMS).
     * Class: com.huawei.hms.ads.identifier.AdvertisingIdClient
     */
    private fun hookHuaweiOaid(classLoader: ClassLoader, config: HoneyPotMaskConfig) {
        // Hook AdvertisingIdClient.Info.getId() (Huawei variant)
        try {
            val infoClass = XposedHelpers.findClass(
                "com.huawei.hms.ads.identifier.AdvertisingIdClient\$Info",
                classLoader
            )

            XposedHelpers.findAndHookMethod(
                infoClass, "getId",
                HotSwappableHook(object : HookHandler() {
                    override val handlerName = "Huawei.AdvertisingIdClient.Info.getId"

                    override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                        param.result = config.oaid
                    }
                })
            )

            log("hookHuaweiOaid: Huawei Info.getId() hooked")
        } catch (_: XposedHelpers.ClassNotFoundError) {
            // HMS not present
        } catch (e: Throwable) {
            logError("hookHuaweiOaid: Failed", e)
        }

        // Hook getAdvertisingIdInfo static method (Huawei)
        try {
            val clientClass = XposedHelpers.findClass(
                "com.huawei.hms.ads.identifier.AdvertisingIdClient",
                classLoader
            )

            XposedHelpers.findAndHookMethod(
                clientClass, "getAdvertisingIdInfo",
                "android.content.Context",
                HotSwappableHook(object : HookHandler() {
                    override val handlerName = "Huawei.AdvertisingIdClient.getAdvertisingIdInfo"

                    override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                        val info = param.result ?: return
                        try {
                            val idField = info.javaClass.getDeclaredField("id")
                            idField.isAccessible = true
                            idField.set(info, config.oaid)
                        } catch (_: Throwable) {
                            // getId() hook above will catch it
                        }
                    }
                })
            )
        } catch (_: XposedHelpers.ClassNotFoundError) {
            // HMS not present
        } catch (e: Throwable) {
            logError("hookHuaweiOaid: getAdvertisingIdInfo failed", e)
        }
    }

    /**
     * Hook MSA (Mobile Security Alliance) OAID SDK.
     * This is the standard OAID implementation used by most Chinese apps.
     *
     * Classes:
     * - com.bun.miitmdid.core.MdidSdkHelper — initSdk() callback
     * - com.bun.miitmdid.interfaces.IIdentifierListener — OnSupport(boolean, IdSupplier)
     * - com.bun.miitmdid.supplier.IdSupplier — getOAID()
     */
    private fun hookMsaOaid(classLoader: ClassLoader, config: HoneyPotMaskConfig) {
        // Hook IdSupplier.getOAID()
        try {
            val supplierClass = XposedHelpers.findClass(
                "com.bun.miitmdid.supplier.IdSupplier",
                classLoader
            )

            XposedHelpers.findAndHookMethod(
                supplierClass, "getOAID",
                HotSwappableHook(object : HookHandler() {
                    override val handlerName = "MSA.IdSupplier.getOAID"

                    override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                        param.result = config.oaid
                    }
                })
            )

            log("hookMsaOaid: IdSupplier.getOAID() hooked")
        } catch (_: XposedHelpers.ClassNotFoundError) {
            // MSA SDK not present
        } catch (e: Throwable) {
            logError("hookMsaOaid: IdSupplier.getOAID() failed", e)
        }

        // Also hook the interface method if the app uses the interface directly
        try {
            val iSupplierClass = XposedHelpers.findClass(
                "com.bun.miitmdid.interfaces.IdSupplier",
                classLoader
            )

            XposedHelpers.findAndHookMethod(
                iSupplierClass, "getOAID",
                HotSwappableHook(object : HookHandler() {
                    override val handlerName = "MSA.IIdSupplier.getOAID"

                    override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                        param.result = config.oaid
                    }
                })
            )
        } catch (_: XposedHelpers.ClassNotFoundError) {
            // Interface not present
        } catch (_: Throwable) {
            // May fail on interface — that's OK, concrete class hook above covers it
        }

        // Hook JLibrary.getOaid() — alternative MSA entry point
        try {
            val jLibClass = XposedHelpers.findClass(
                "com.bun.miitmdid.core.JLibrary",
                classLoader
            )

            XposedHelpers.findAndHookMethod(
                jLibClass, "getOaid",
                HotSwappableHook(object : HookHandler() {
                    override val handlerName = "MSA.JLibrary.getOaid"

                    override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                        param.result = config.oaid
                    }
                })
            )
        } catch (_: XposedHelpers.ClassNotFoundError) {
            // Not present
        } catch (_: Throwable) {
            // Silently skip
        }
    }

    /**
     * Hook IIdentifierService AIDL interface (direct binder call for OAID).
     * Some apps bypass the SDK and call the service directly.
     */
    private fun hookIdentifierService(classLoader: ClassLoader, config: HoneyPotMaskConfig) {
        // Hook com.uodis.opendevice.aidl.OpenDeviceIdentifierService.Stub
        try {
            val stubClass = XposedHelpers.findClass(
                "com.uodis.opendevice.aidl.OpenDeviceIdentifierService\$Stub\$Proxy",
                classLoader
            )

            XposedHelpers.findAndHookMethod(
                stubClass, "getOAID",
                HotSwappableHook(object : HookHandler() {
                    override val handlerName = "OpenDeviceIdentifierService.getOAID"

                    override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                        param.result = config.oaid
                    }
                })
            )

            log("hookIdentifierService: AIDL getOAID() hooked")
        } catch (_: XposedHelpers.ClassNotFoundError) {
            // Service not present
        } catch (_: Throwable) {
            // Silently skip
        }

        // Hook Huawei OpenDevice AIDL
        try {
            val hwStubClass = XposedHelpers.findClass(
                "com.huawei.hms.ads.identifier.aidl.IAdvertisingIdService\$Stub\$Proxy",
                classLoader
            )

            XposedHelpers.findAndHookMethod(
                hwStubClass, "getOaid",
                HotSwappableHook(object : HookHandler() {
                    override val handlerName = "HW.IAdvertisingIdService.getOaid"

                    override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                        param.result = config.oaid
                    }
                })
            )
        } catch (_: XposedHelpers.ClassNotFoundError) {
            // Not present
        } catch (_: Throwable) {
            // Silently skip
        }
    }

    /**
     * Hook Samsung-specific OAID path.
     */
    private fun hookSamsungOaid(classLoader: ClassLoader, config: HoneyPotMaskConfig) {
        // Samsung AdvertisingIdClient (com.samsung.android.deviceidservice)
        try {
            val samsungClass = XposedHelpers.findClass(
                "com.samsung.android.deviceidservice.IDeviceIdService\$Stub\$Proxy",
                classLoader
            )

            XposedHelpers.findAndHookMethod(
                samsungClass, "getOAID",
                HotSwappableHook(object : HookHandler() {
                    override val handlerName = "Samsung.IDeviceIdService.getOAID"

                    override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                        param.result = config.oaid
                    }
                })
            )
        } catch (_: XposedHelpers.ClassNotFoundError) {
            // Not present
        } catch (_: Throwable) {
            // Silently skip
        }
    }


    // ========================================================================
    // 3. VAID — Vivo Anonymous Device Identifier
    // ========================================================================

    /**
     * Hook Vivo's VAID (Anonymous Device Identifier) retrieval.
     *
     * Vivo provides VAID through:
     * - `com.vivo.identifier.IdentifierClient` — getVAID() callback
     * - `com.vivo.vms.IdProvider` — ContentProvider-based query
     * - `com.vivo.identifier.IIdentifierService` — AIDL service
     *
     * VAID is a UUID format string unique per device + app signing key.
     */
    private fun hookVaid(classLoader: ClassLoader, config: HoneyPotMaskConfig) {
        if (config.vaid.isEmpty()) return

        // --- Vivo IdentifierClient callback-based API ---
        try {
            val clientClass = XposedHelpers.findClass(
                "com.vivo.identifier.IdentifierClient",
                classLoader
            )

            // Hook getVAID() — returns String directly in newer SDK versions
            try {
                XposedHelpers.findAndHookMethod(
                    clientClass, "getVAID",
                    HotSwappableHook(object : HookHandler() {
                        override val handlerName = "Vivo.IdentifierClient.getVAID"

                        override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                            param.result = config.vaid
                        }
                    })
                )
                log("hookVaid: IdentifierClient.getVAID() hooked")
            } catch (_: NoSuchMethodError) {
                // Method signature may differ
            }
        } catch (_: XposedHelpers.ClassNotFoundError) {
            // Vivo SDK not present
        } catch (e: Throwable) {
            logError("hookVaid: IdentifierClient hook failed", e)
        }

        // --- Vivo IdProvider ContentProvider ---
        hookContentProviderQuery(
            classLoader,
            "content://com.vivo.vms.IdProvider/IdentifierId/VAID",
            "value",
            config.vaid
        )

        // --- Vivo AIDL service interface ---
        try {
            val serviceClass = XposedHelpers.findClass(
                "com.vivo.identifier.IIdentifierService\$Stub\$Proxy",
                classLoader
            )

            XposedHelpers.findAndHookMethod(
                serviceClass, "getVAID",
                HotSwappableHook(object : HookHandler() {
                    override val handlerName = "Vivo.IIdentifierService.getVAID"

                    override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                        param.result = config.vaid
                    }
                })
            )

            log("hookVaid: IIdentifierService.getVAID() hooked")
        } catch (_: XposedHelpers.ClassNotFoundError) {
            // Not present
        } catch (_: Throwable) {
            // Silently skip
        }

        // --- Alternative: com.vivo.ai.burypoint.VDeviceId ---
        try {
            val vDeviceIdClass = XposedHelpers.findClass(
                "com.vivo.ai.burypoint.VDeviceId",
                classLoader
            )

            XposedHelpers.findAndHookMethod(
                vDeviceIdClass, "getVAID",
                "android.content.Context",
                HotSwappableHook(object : HookHandler() {
                    override val handlerName = "Vivo.VDeviceId.getVAID"

                    override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                        param.result = config.vaid
                    }
                })
            )
        } catch (_: XposedHelpers.ClassNotFoundError) {
            // Not present
        } catch (_: Throwable) {
            // Silently skip
        }

        // --- Vivo OAID (some Vivo devices expose OAID alongside VAID) ---
        try {
            val vivoOaidClass = XposedHelpers.findClass(
                "com.vivo.identifier.IdentifierClient",
                classLoader
            )

            XposedHelpers.findAndHookMethod(
                vivoOaidClass, "getOAID",
                HotSwappableHook(object : HookHandler() {
                    override val handlerName = "Vivo.IdentifierClient.getOAID"

                    override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                        // Use OAID config if available, otherwise fall back to VAID
                        param.result = config.oaid.ifEmpty { config.vaid }
                    }
                })
            )
        } catch (_: XposedHelpers.ClassNotFoundError) {
            // Not present
        } catch (_: Throwable) {
            // Silently skip
        }
    }

    // ========================================================================
    // 4. TIFA — Samsung Tracking Identifier For Advertising
    // ========================================================================

    /**
     * Hook Samsung's TIFA (Tracking Identifier For Advertising).
     *
     * Samsung provides TIFA through:
     * - `com.samsung.android.deviceidservice.IDeviceIdService` — AIDL service
     * - `com.samsung.android.ads.identifier.AdvertisingIdClient` — Samsung Ads SDK
     * - ContentProvider: `content://com.samsung.android.deviceidservice`
     *
     * TIFA is a UUID format string, similar to AAID but Samsung-specific.
     */
    private fun hookTifa(classLoader: ClassLoader, config: HoneyPotMaskConfig) {
        if (config.tifa.isEmpty()) return

        // --- Samsung AdvertisingIdClient (Samsung Ads SDK) ---
        try {
            val samsungAdInfoClass = XposedHelpers.findClass(
                "com.samsung.android.ads.identifier.AdvertisingIdClient\$Info",
                classLoader
            )

            XposedHelpers.findAndHookMethod(
                samsungAdInfoClass, "getId",
                HotSwappableHook(object : HookHandler() {
                    override val handlerName = "Samsung.AdvertisingIdClient.Info.getId"

                    override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                        param.result = config.tifa
                    }
                })
            )

            log("hookTifa: Samsung AdvertisingIdClient.Info.getId() hooked")
        } catch (_: XposedHelpers.ClassNotFoundError) {
            // Samsung Ads SDK not present
        } catch (e: Throwable) {
            logError("hookTifa: Samsung Info.getId() failed", e)
        }

        // --- Samsung IDeviceIdService AIDL (getTIFA) ---
        try {
            val serviceClass = XposedHelpers.findClass(
                "com.samsung.android.deviceidservice.IDeviceIdService\$Stub\$Proxy",
                classLoader
            )

            // getTIFA() method
            try {
                XposedHelpers.findAndHookMethod(
                    serviceClass, "getTIFA",
                    HotSwappableHook(object : HookHandler() {
                        override val handlerName = "Samsung.IDeviceIdService.getTIFA"

                        override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                            param.result = config.tifa
                        }
                    })
                )
                log("hookTifa: IDeviceIdService.getTIFA() hooked")
            } catch (_: NoSuchMethodError) {
                // Method may not exist
            }

            // getID() method — generic Samsung device ID
            try {
                XposedHelpers.findAndHookMethod(
                    serviceClass, "getID",
                    HotSwappableHook(object : HookHandler() {
                        override val handlerName = "Samsung.IDeviceIdService.getID"

                        override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                            param.result = config.tifa
                        }
                    })
                )
            } catch (_: NoSuchMethodError) {
                // Method may not exist
            }
        } catch (_: XposedHelpers.ClassNotFoundError) {
            // Samsung service not present
        } catch (_: Throwable) {
            // Silently skip
        }

        // --- Samsung AdvertisingIdClient static method ---
        try {
            val clientClass = XposedHelpers.findClass(
                "com.samsung.android.ads.identifier.AdvertisingIdClient",
                classLoader
            )

            XposedHelpers.findAndHookMethod(
                clientClass, "getAdvertisingIdInfo",
                "android.content.Context",
                HotSwappableHook(object : HookHandler() {
                    override val handlerName = "Samsung.AdvertisingIdClient.getAdvertisingIdInfo"

                    override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                        val info = param.result ?: return
                        try {
                            val idField = info.javaClass.getDeclaredField("mId")
                            idField.isAccessible = true
                            idField.set(info, config.tifa)
                        } catch (_: Throwable) {
                            // getId() hook above will catch it
                        }
                    }
                })
            )
        } catch (_: XposedHelpers.ClassNotFoundError) {
            // Not present
        } catch (_: Throwable) {
            // Silently skip
        }

        // --- ContentProvider-based TIFA query ---
        hookContentProviderQuery(
            classLoader,
            "content://com.samsung.android.deviceidservice",
            "tifa",
            config.tifa
        )
    }


    // ========================================================================
    // 5. Install Referrer — Google Play Install Referrer API
    // ========================================================================

    /**
     * Hook Google Play Install Referrer API.
     *
     * The Install Referrer API provides attribution data about how the app was
     * installed (UTM parameters, referrer URL, install timestamps). We intercept
     * this to return spoofed referrer data from the Profile.
     *
     * Target classes:
     * - `com.android.installreferrer.api.InstallReferrerClient` — getInstallReferrer()
     * - `com.android.installreferrer.api.ReferrerDetails` — getInstallReferrer(), etc.
     * - `com.google.android.finsky.externalreferrer.IGetInstallReferrerService` — AIDL
     *
     * The installReferrerJson config contains:
     * {
     *   "referrer": "utm_source=google&utm_medium=cpc&utm_campaign=brand",
     *   "install_begin_timestamp_seconds": 1704067200,
     *   "referrer_click_timestamp_seconds": 1704067100,
     *   "install_begin_timestamp_server_seconds": 1704067200,
     *   "referrer_click_timestamp_server_seconds": 1704067100,
     *   "install_version": "1.0.0",
     *   "google_play_instant": false
     * }
     */
    private fun hookInstallReferrer(classLoader: ClassLoader, config: HoneyPotMaskConfig) {
        if (config.installReferrerJson.isEmpty()) return

        // Parse the referrer JSON config
        val referrerData = parseInstallReferrerJson(config.installReferrerJson) ?: return

        // --- Hook ReferrerDetails methods ---
        try {
            val detailsClass = XposedHelpers.findClass(
                "com.android.installreferrer.api.ReferrerDetails",
                classLoader
            )

            // getInstallReferrer() -> String
            XposedHelpers.findAndHookMethod(
                detailsClass, "getInstallReferrer",
                HotSwappableHook(object : HookHandler() {
                    override val handlerName = "ReferrerDetails.getInstallReferrer"

                    override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                        param.result = referrerData.referrer
                    }
                })
            )

            // getInstallBeginTimestampSeconds() -> long
            try {
                XposedHelpers.findAndHookMethod(
                    detailsClass, "getInstallBeginTimestampSeconds",
                    HotSwappableHook(object : HookHandler() {
                        override val handlerName = "ReferrerDetails.getInstallBeginTimestampSeconds"

                        override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                            param.result = referrerData.installBeginTimestamp
                        }
                    })
                )
            } catch (_: NoSuchMethodError) { /* May not exist */ }

            // getReferrerClickTimestampSeconds() -> long
            try {
                XposedHelpers.findAndHookMethod(
                    detailsClass, "getReferrerClickTimestampSeconds",
                    HotSwappableHook(object : HookHandler() {
                        override val handlerName = "ReferrerDetails.getReferrerClickTimestampSeconds"

                        override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                            param.result = referrerData.referrerClickTimestamp
                        }
                    })
                )
            } catch (_: NoSuchMethodError) { /* May not exist */ }

            // getInstallBeginTimestampServerSeconds() -> long
            try {
                XposedHelpers.findAndHookMethod(
                    detailsClass, "getInstallBeginTimestampServerSeconds",
                    HotSwappableHook(object : HookHandler() {
                        override val handlerName = "ReferrerDetails.getInstallBeginTimestampServerSeconds"

                        override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                            param.result = referrerData.installBeginTimestampServer
                        }
                    })
                )
            } catch (_: NoSuchMethodError) { /* May not exist */ }

            // getReferrerClickTimestampServerSeconds() -> long
            try {
                XposedHelpers.findAndHookMethod(
                    detailsClass, "getReferrerClickTimestampServerSeconds",
                    HotSwappableHook(object : HookHandler() {
                        override val handlerName = "ReferrerDetails.getReferrerClickTimestampServerSeconds"

                        override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                            param.result = referrerData.referrerClickTimestampServer
                        }
                    })
                )
            } catch (_: NoSuchMethodError) { /* May not exist */ }

            // getInstallVersion() -> String
            try {
                XposedHelpers.findAndHookMethod(
                    detailsClass, "getInstallVersion",
                    HotSwappableHook(object : HookHandler() {
                        override val handlerName = "ReferrerDetails.getInstallVersion"

                        override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                            if (referrerData.installVersion.isNotEmpty()) {
                                param.result = referrerData.installVersion
                            }
                        }
                    })
                )
            } catch (_: NoSuchMethodError) { /* May not exist */ }

            // getGooglePlayInstantParam() -> boolean
            try {
                XposedHelpers.findAndHookMethod(
                    detailsClass, "getGooglePlayInstantParam",
                    HotSwappableHook(object : HookHandler() {
                        override val handlerName = "ReferrerDetails.getGooglePlayInstantParam"

                        override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                            param.result = referrerData.googlePlayInstant
                        }
                    })
                )
            } catch (_: NoSuchMethodError) { /* May not exist */ }

            log("hookInstallReferrer: ReferrerDetails hooks installed")
        } catch (_: XposedHelpers.ClassNotFoundError) {
            // Install Referrer library not present
        } catch (e: Throwable) {
            logError("hookInstallReferrer: ReferrerDetails hook failed", e)
        }

        // --- Hook the AIDL service response (Bundle-based) ---
        // Some apps use the raw AIDL interface: IGetInstallReferrerService.getInstallReferrer()
        try {
            val serviceClass = XposedHelpers.findClass(
                "com.google.android.finsky.externalreferrer.IGetInstallReferrerService\$Stub\$Proxy",
                classLoader
            )

            XposedHelpers.findAndHookMethod(
                serviceClass, "getInstallReferrer",
                Bundle::class.java,
                HotSwappableHook(object : HookHandler() {
                    override val handlerName = "IGetInstallReferrerService.getInstallReferrer"

                    override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                        val resultBundle = param.result as? Bundle ?: Bundle().also { param.result = it }
                        resultBundle.putString("install_referrer", referrerData.referrer)
                        resultBundle.putLong("referrer_click_timestamp_seconds", referrerData.referrerClickTimestamp)
                        resultBundle.putLong("install_begin_timestamp_seconds", referrerData.installBeginTimestamp)
                        resultBundle.putLong("referrer_click_timestamp_server_seconds", referrerData.referrerClickTimestampServer)
                        resultBundle.putLong("install_begin_timestamp_server_seconds", referrerData.installBeginTimestampServer)
                        resultBundle.putBoolean("google_play_instant", referrerData.googlePlayInstant)
                        param.result = resultBundle
                    }
                })
            )

            log("hookInstallReferrer: AIDL service hooked")
        } catch (_: XposedHelpers.ClassNotFoundError) {
            // Service not present
        } catch (_: Throwable) {
            // Silently skip
        }

        // --- Hook SharedPreferences-based referrer caching ---
        // Many attribution SDKs cache the referrer in SharedPreferences
        // We hook getString to intercept cached referrer reads
        hookSharedPrefsReferrer(classLoader, referrerData.referrer)
    }

    /**
     * Hook SharedPreferences.getString() to intercept cached install referrer reads.
     * Attribution SDKs (Adjust, AppsFlyer, etc.) often cache the referrer string.
     */
    private fun hookSharedPrefsReferrer(classLoader: ClassLoader, referrer: String) {
        // Common SharedPreferences keys used by attribution SDKs for referrer caching
        val referrerKeys = setOf(
            "install_referrer",
            "installReferrer",
            "referrer",
            "com.adjust.sdk.referrer",
            "appsflyer_install_referrer",
            "bnc_referrer",
        )

        try {
            val spClass = XposedHelpers.findClass(
                "android.app.SharedPreferencesImpl",
                classLoader
            )

            XposedHelpers.findAndHookMethod(
                spClass, "getString",
                String::class.java, String::class.java,
                HotSwappableHook(object : HookHandler() {
                    override val handlerName = "SharedPreferences.getString(referrer)"

                    override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                        val key = param.args[0] as? String ?: return
                        if (key in referrerKeys) {
                            param.result = referrer
                        }
                    }
                })
            )
        } catch (_: Throwable) {
            // SharedPreferencesImpl may not be hookable on all ROMs
        }
    }


    // ========================================================================
    // 6. Facebook Install Referrer
    // ========================================================================

    /**
     * Hook Facebook Install Referrer retrieval.
     *
     * Facebook provides install attribution through:
     * - ContentProvider: `content://com.facebook.katana.provider.InstallReferrerProvider`
     * - `com.facebook.applinks.AppLinkData` — getTargetUri() / getRef()
     * - `com.facebook.FacebookSdk` — getApplicationSignature() (used for deferred deep links)
     *
     * The fbReferrer config is the raw referrer string from Facebook attribution.
     */
    private fun hookFacebookReferrer(classLoader: ClassLoader, config: HoneyPotMaskConfig) {
        if (config.fbReferrer.isEmpty()) return

        // --- Facebook ContentProvider query ---
        // Authority: com.facebook.katana.provider.InstallReferrerProvider
        hookContentProviderQuery(
            classLoader,
            "content://com.facebook.katana.provider.InstallReferrerProvider",
            "install_referrer",
            config.fbReferrer
        )

        // Also hook the alternative Facebook Lite provider
        hookContentProviderQuery(
            classLoader,
            "content://com.facebook.lite.provider.InstallReferrerProvider",
            "install_referrer",
            config.fbReferrer
        )

        // --- Facebook AppLinkData ---
        try {
            val appLinkDataClass = XposedHelpers.findClass(
                "com.facebook.applinks.AppLinkData",
                classLoader
            )

            // getRef() -> String
            try {
                XposedHelpers.findAndHookMethod(
                    appLinkDataClass, "getRef",
                    HotSwappableHook(object : HookHandler() {
                        override val handlerName = "Facebook.AppLinkData.getRef"

                        override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                            param.result = config.fbReferrer
                        }
                    })
                )
            } catch (_: NoSuchMethodError) { /* May not exist */ }

            // getArgumentBundle() -> Bundle (contains referrer data)
            try {
                XposedHelpers.findAndHookMethod(
                    appLinkDataClass, "getArgumentBundle",
                    HotSwappableHook(object : HookHandler() {
                        override val handlerName = "Facebook.AppLinkData.getArgumentBundle"

                        override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                            val bundle = param.result as? Bundle ?: Bundle()
                            bundle.putString("com.facebook.platform.APPLINK_NATIVE_URL", config.fbReferrer)
                            param.result = bundle
                        }
                    })
                )
            } catch (_: NoSuchMethodError) { /* May not exist */ }

            log("hookFacebookReferrer: AppLinkData hooks installed")
        } catch (_: XposedHelpers.ClassNotFoundError) {
            // Facebook SDK not present
        } catch (e: Throwable) {
            logError("hookFacebookReferrer: AppLinkData hook failed", e)
        }

        // --- Facebook Deferred Deep Link (fetchDeferredAppLinkData callback) ---
        try {
            val appLinkDataClass = XposedHelpers.findClass(
                "com.facebook.applinks.AppLinkData",
                classLoader
            )

            // Hook the static fetchDeferredAppLinkData to inject our referrer
            // into the callback's AppLinkData object
            XposedHelpers.findAndHookMethod(
                appLinkDataClass, "fetchDeferredAppLinkData",
                "android.content.Context",
                "com.facebook.applinks.AppLinkData\$CompletionHandler",
                HotSwappableHook(object : HookHandler() {
                    override val handlerName = "Facebook.AppLinkData.fetchDeferredAppLinkData"

                    override fun beforeHookedMethod(param: XC_MethodHook.MethodHookParam) {
                        // We don't block the original call — we'll intercept the result
                        // via the getRef() hook above
                    }
                })
            )
        } catch (_: XposedHelpers.ClassNotFoundError) {
            // Not present
        } catch (_: Throwable) {
            // Silently skip
        }
    }

    // ========================================================================
    // 7. Attribution SDK Device IDs
    // ========================================================================

    /**
     * Hook attribution SDK device identifiers.
     *
     * Major attribution SDKs maintain their own device IDs for cross-app tracking:
     * - **Adjust** — Adjust Device ID (adid)
     * - **AppsFlyer** — AppsFlyer Device ID (afuid)
     * - **Branch** — Branch Device Fingerprint ID
     * - **Kochava** — Kochava Device ID
     *
     * Each SDK stores and retrieves these IDs differently, so we hook
     * multiple entry points per SDK.
     */
    private fun hookAttributionSdks(classLoader: ClassLoader, config: HoneyPotMaskConfig) {
        // --- Adjust SDK ---
        if (config.adjustId.isNotEmpty()) {
            hookAdjustSdk(classLoader, config.adjustId)
        }

        // --- AppsFlyer SDK ---
        if (config.appsflyerId.isNotEmpty()) {
            hookAppsFlyerSdk(classLoader, config.appsflyerId)
        }

        // --- Branch SDK ---
        if (config.branchId.isNotEmpty()) {
            hookBranchSdk(classLoader, config.branchId)
        }

        // --- Kochava SDK ---
        if (config.kochavaId.isNotEmpty()) {
            hookKochavaSdk(classLoader, config.kochavaId)
        }
    }

    /**
     * Hook Adjust SDK device ID retrieval.
     *
     * Adjust uses:
     * - `com.adjust.sdk.Adjust` — getAdid() static method
     * - `com.adjust.sdk.AdjustAttribution` — adid field
     * - `com.adjust.sdk.ActivityHandler` — getAdidLocked()
     * - SharedPreferences key: "adid"
     */
    private fun hookAdjustSdk(classLoader: ClassLoader, adjustId: String) {
        // Hook Adjust.getAdid()
        try {
            val adjustClass = XposedHelpers.findClass(
                "com.adjust.sdk.Adjust",
                classLoader
            )

            try {
                XposedHelpers.findAndHookMethod(
                    adjustClass, "getAdid",
                    HotSwappableHook(object : HookHandler() {
                        override val handlerName = "Adjust.getAdid"

                        override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                            param.result = adjustId
                        }
                    })
                )
                log("hookAdjustSdk: Adjust.getAdid() hooked")
            } catch (_: NoSuchMethodError) { /* May not exist */ }
        } catch (_: XposedHelpers.ClassNotFoundError) {
            // Adjust SDK not present
        } catch (e: Throwable) {
            logError("hookAdjustSdk: Adjust.getAdid() failed", e)
        }

        // Hook AdjustAttribution.adid field access
        try {
            val attrClass = XposedHelpers.findClass(
                "com.adjust.sdk.AdjustAttribution",
                classLoader
            )

            // Hook the getter if it exists
            try {
                XposedHelpers.findAndHookMethod(
                    attrClass, "getAdid",
                    HotSwappableHook(object : HookHandler() {
                        override val handlerName = "AdjustAttribution.getAdid"

                        override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                            param.result = adjustId
                        }
                    })
                )
            } catch (_: NoSuchMethodError) {
                // Field is public — set it directly when attribution is created
            }
        } catch (_: XposedHelpers.ClassNotFoundError) {
            // Not present
        } catch (_: Throwable) {
            // Silently skip
        }

        // Hook ActivityHandler.getAdidLocked() — internal Adjust method
        try {
            val handlerClass = XposedHelpers.findClass(
                "com.adjust.sdk.ActivityHandler",
                classLoader
            )

            XposedHelpers.findAndHookMethod(
                handlerClass, "getAdidLocked",
                HotSwappableHook(object : HookHandler() {
                    override val handlerName = "Adjust.ActivityHandler.getAdidLocked"

                    override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                        param.result = adjustId
                    }
                })
            )
        } catch (_: XposedHelpers.ClassNotFoundError) {
            // Not present
        } catch (_: Throwable) {
            // Silently skip
        }
    }

    /**
     * Hook AppsFlyer SDK device ID retrieval.
     *
     * AppsFlyer uses:
     * - `com.appsflyer.AppsFlyerLib` — getAppsFlyerUID(Context)
     * - `com.appsflyer.internal.ah` — internal UID storage (obfuscated)
     * - SharedPreferences key: "AF_UID" or "appsflyer_uid"
     */
    private fun hookAppsFlyerSdk(classLoader: ClassLoader, appsflyerId: String) {
        // Hook AppsFlyerLib.getAppsFlyerUID(Context)
        try {
            val afLibClass = XposedHelpers.findClass(
                "com.appsflyer.AppsFlyerLib",
                classLoader
            )

            XposedHelpers.findAndHookMethod(
                afLibClass, "getAppsFlyerUID",
                "android.content.Context",
                HotSwappableHook(object : HookHandler() {
                    override val handlerName = "AppsFlyerLib.getAppsFlyerUID"

                    override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                        param.result = appsflyerId
                    }
                })
            )

            log("hookAppsFlyerSdk: getAppsFlyerUID() hooked")
        } catch (_: XposedHelpers.ClassNotFoundError) {
            // AppsFlyer SDK not present
        } catch (e: Throwable) {
            logError("hookAppsFlyerSdk: getAppsFlyerUID() failed", e)
        }

        // Hook getInstance().getAppsFlyerUID() — instance method variant
        try {
            val afLibClass = XposedHelpers.findClass(
                "com.appsflyer.AppsFlyerLib",
                classLoader
            )

            // Some versions use a non-static variant
            try {
                XposedHelpers.findAndHookMethod(
                    afLibClass, "getUniqueId",
                    HotSwappableHook(object : HookHandler() {
                        override val handlerName = "AppsFlyerLib.getUniqueId"

                        override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                            param.result = appsflyerId
                        }
                    })
                )
            } catch (_: NoSuchMethodError) { /* May not exist */ }
        } catch (_: XposedHelpers.ClassNotFoundError) {
            // Not present
        } catch (_: Throwable) {
            // Silently skip
        }
    }

    /**
     * Hook Branch SDK device fingerprint ID retrieval.
     *
     * Branch uses:
     * - `io.branch.referral.Branch` — getFirstReferringParams() / getLatestReferringParams()
     * - `io.branch.referral.PrefHelper` — getDeviceFingerPrintID()
     * - `io.branch.referral.Branch` — getDeviceFingerPrintID() (newer versions)
     * - SharedPreferences key: "bnc_device_fingerprint_id"
     */
    private fun hookBranchSdk(classLoader: ClassLoader, branchId: String) {
        // Hook PrefHelper.getDeviceFingerPrintID()
        try {
            val prefHelperClass = XposedHelpers.findClass(
                "io.branch.referral.PrefHelper",
                classLoader
            )

            XposedHelpers.findAndHookMethod(
                prefHelperClass, "getDeviceFingerPrintID",
                HotSwappableHook(object : HookHandler() {
                    override val handlerName = "Branch.PrefHelper.getDeviceFingerPrintID"

                    override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                        param.result = branchId
                    }
                })
            )

            log("hookBranchSdk: PrefHelper.getDeviceFingerPrintID() hooked")
        } catch (_: XposedHelpers.ClassNotFoundError) {
            // Branch SDK not present
        } catch (e: Throwable) {
            logError("hookBranchSdk: PrefHelper hook failed", e)
        }

        // Hook Branch.getDeviceFingerPrintID() — newer API
        try {
            val branchClass = XposedHelpers.findClass(
                "io.branch.referral.Branch",
                classLoader
            )

            try {
                XposedHelpers.findAndHookMethod(
                    branchClass, "getDeviceFingerPrintID",
                    HotSwappableHook(object : HookHandler() {
                        override val handlerName = "Branch.getDeviceFingerPrintID"

                        override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                            param.result = branchId
                        }
                    })
                )
            } catch (_: NoSuchMethodError) { /* May not exist */ }
        } catch (_: XposedHelpers.ClassNotFoundError) {
            // Not present
        } catch (_: Throwable) {
            // Silently skip
        }

        // Hook Branch.getRandomizedDeviceToken() — newer Branch SDK versions
        try {
            val branchClass = XposedHelpers.findClass(
                "io.branch.referral.Branch",
                classLoader
            )

            try {
                XposedHelpers.findAndHookMethod(
                    branchClass, "getRandomizedDeviceToken",
                    HotSwappableHook(object : HookHandler() {
                        override val handlerName = "Branch.getRandomizedDeviceToken"

                        override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                            param.result = branchId
                        }
                    })
                )
            } catch (_: NoSuchMethodError) { /* May not exist */ }
        } catch (_: XposedHelpers.ClassNotFoundError) {
            // Not present
        } catch (_: Throwable) {
            // Silently skip
        }
    }

    /**
     * Hook Kochava SDK device ID retrieval.
     *
     * Kochava uses:
     * - `com.kochava.tracker.Tracker` — getDeviceId()
     * - `com.kochava.base.Tracker` — getDeviceId() (older versions)
     * - `com.kochava.tracker.events.BaseEvent` — internal device ID field
     * - SharedPreferences key: "kochava_device_id"
     */
    private fun hookKochavaSdk(classLoader: ClassLoader, kochavaId: String) {
        // Hook Tracker.getDeviceId() — newer Kochava SDK
        try {
            val trackerClass = XposedHelpers.findClass(
                "com.kochava.tracker.Tracker",
                classLoader
            )

            XposedHelpers.findAndHookMethod(
                trackerClass, "getDeviceId",
                HotSwappableHook(object : HookHandler() {
                    override val handlerName = "Kochava.Tracker.getDeviceId"

                    override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                        param.result = kochavaId
                    }
                })
            )

            log("hookKochavaSdk: Tracker.getDeviceId() hooked")
        } catch (_: XposedHelpers.ClassNotFoundError) {
            // Kochava SDK not present — try older package
            try {
                val oldTrackerClass = XposedHelpers.findClass(
                    "com.kochava.base.Tracker",
                    classLoader
                )

                XposedHelpers.findAndHookMethod(
                    oldTrackerClass, "getDeviceId",
                    HotSwappableHook(object : HookHandler() {
                        override val handlerName = "Kochava.Base.Tracker.getDeviceId"

                        override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                            param.result = kochavaId
                        }
                    })
                )

                log("hookKochavaSdk: Base.Tracker.getDeviceId() hooked (legacy)")
            } catch (_: XposedHelpers.ClassNotFoundError) {
                // Neither version present
            } catch (_: Throwable) {
                // Silently skip
            }
        } catch (e: Throwable) {
            logError("hookKochavaSdk: Tracker.getDeviceId() failed", e)
        }

        // Hook Kochava getDeviceIdString() — alternative method name
        try {
            val trackerClass = XposedHelpers.findClass(
                "com.kochava.tracker.Tracker",
                classLoader
            )

            try {
                XposedHelpers.findAndHookMethod(
                    trackerClass, "getDeviceIdString",
                    HotSwappableHook(object : HookHandler() {
                        override val handlerName = "Kochava.Tracker.getDeviceIdString"

                        override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                            param.result = kochavaId
                        }
                    })
                )
            } catch (_: NoSuchMethodError) { /* May not exist */ }
        } catch (_: XposedHelpers.ClassNotFoundError) {
            // Not present
        } catch (_: Throwable) {
            // Silently skip
        }
    }


    // ========================================================================
    // Helper: ContentProvider Query Hook
    // ========================================================================

    /**
     * Hook ContentResolver.query() to intercept queries to a specific authority
     * and return spoofed values.
     *
     * This is a generic helper used for:
     * - Google AAID ContentProvider
     * - Facebook Install Referrer ContentProvider
     * - Vivo VAID ContentProvider
     * - Samsung TIFA ContentProvider
     *
     * @param classLoader the target app's class loader
     * @param targetUri the ContentProvider URI to intercept (prefix match)
     * @param columnName the column name in the result cursor containing the ID
     * @param spoofedValue the value to return instead of the real one
     */
    private fun hookContentProviderQuery(
        classLoader: ClassLoader,
        targetUri: String,
        columnName: String,
        spoofedValue: String
    ) {
        try {
            val crClass = XposedHelpers.findClass(
                "android.content.ContentResolver",
                classLoader
            )

            // Hook query(Uri, String[], String, String[], String) -> Cursor
            XposedHelpers.findAndHookMethod(
                crClass, "query",
                Uri::class.java,
                Array<String>::class.java,
                String::class.java,
                Array<String>::class.java,
                String::class.java,
                HotSwappableHook(object : HookHandler() {
                    override val handlerName = "ContentResolver.query($targetUri)"

                    override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                        val uri = param.args[0] as? Uri ?: return
                        if (!uri.toString().startsWith(targetUri)) return

                        // Replace the cursor with our spoofed value
                        val cursor = MatrixCursor(arrayOf(columnName))
                        cursor.addRow(arrayOf(spoofedValue))
                        // Close the original cursor to prevent leaks
                        (param.result as? Cursor)?.close()
                        param.result = cursor
                    }
                })
            )

            // Also hook the Bundle-based query variant (API 26+)
            try {
                XposedHelpers.findAndHookMethod(
                    crClass, "query",
                    Uri::class.java,
                    Array<String>::class.java,
                    Bundle::class.java,
                    "android.os.CancellationSignal",
                    HotSwappableHook(object : HookHandler() {
                        override val handlerName = "ContentResolver.query(Bundle)($targetUri)"

                        override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                            val uri = param.args[0] as? Uri ?: return
                            if (!uri.toString().startsWith(targetUri)) return

                            val cursor = MatrixCursor(arrayOf(columnName))
                            cursor.addRow(arrayOf(spoofedValue))
                            (param.result as? Cursor)?.close()
                            param.result = cursor
                        }
                    })
                )
            } catch (_: NoSuchMethodError) {
                // Bundle-based query may not exist on older APIs
            }
        } catch (e: Throwable) {
            logError("hookContentProviderQuery: Failed for $targetUri", e)
        }
    }

    // ========================================================================
    // Helper: Install Referrer JSON Parsing
    // ========================================================================

    /**
     * Parsed install referrer data from the Profile's installReferrerJson.
     */
    private data class InstallReferrerData(
        val referrer: String,
        val installBeginTimestamp: Long,
        val referrerClickTimestamp: Long,
        val installBeginTimestampServer: Long,
        val referrerClickTimestampServer: Long,
        val installVersion: String,
        val googlePlayInstant: Boolean,
    )

    /**
     * Parse the install referrer JSON config string into structured data.
     *
     * Expected format:
     * ```json
     * {
     *   "referrer": "utm_source=google&utm_medium=cpc&utm_campaign=brand",
     *   "install_begin_timestamp_seconds": 1704067200,
     *   "referrer_click_timestamp_seconds": 1704067100,
     *   "install_begin_timestamp_server_seconds": 1704067200,
     *   "referrer_click_timestamp_server_seconds": 1704067100,
     *   "install_version": "1.0.0",
     *   "google_play_instant": false
     * }
     * ```
     */
    private fun parseInstallReferrerJson(json: String): InstallReferrerData? {
        return try {
            // Simple JSON parsing without external library dependency
            // (Xposed module should minimize dependencies)
            val obj = org.json.JSONObject(json)
            InstallReferrerData(
                referrer = obj.optString("referrer", ""),
                installBeginTimestamp = obj.optLong("install_begin_timestamp_seconds", System.currentTimeMillis() / 1000 - 86400),
                referrerClickTimestamp = obj.optLong("referrer_click_timestamp_seconds", System.currentTimeMillis() / 1000 - 86500),
                installBeginTimestampServer = obj.optLong("install_begin_timestamp_server_seconds", System.currentTimeMillis() / 1000 - 86400),
                referrerClickTimestampServer = obj.optLong("referrer_click_timestamp_server_seconds", System.currentTimeMillis() / 1000 - 86500),
                installVersion = obj.optString("install_version", ""),
                googlePlayInstant = obj.optBoolean("google_play_instant", false),
            )
        } catch (e: Exception) {
            logError("parseInstallReferrerJson: Failed to parse JSON", e)
            null
        }
    }

    // ========================================================================
    // Logging
    // ========================================================================

    private fun log(message: String) {
        XposedBridge.log("[$TAG] $message")
    }

    private fun logError(message: String, e: Throwable) {
        XposedBridge.log("[$TAG] ERROR: $message: ${e.message}")
    }
}
