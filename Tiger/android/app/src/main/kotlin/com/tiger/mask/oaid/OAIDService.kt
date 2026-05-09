package com.tiger.mask.oaid

import android.app.Service
import android.content.Intent
import android.os.IBinder
import android.util.Log
import com.tiger.mask.config.MmkvConfigStore
import com.tiger.mask.oaid.aidl.IDeviceIdService
import com.tiger.mask.oaid.aidl.IHonorIdService
import com.tiger.mask.oaid.aidl.IMsaService
import com.tiger.mask.oaid.aidl.IOpenDeviceIdentifierService
import com.tiger.mask.oaid.aidl.IOpenID

/**
 * OAID Spoofing Service — runs in the `:boot` process.
 *
 * This service impersonates all major manufacturer OAID provider services by exposing
 * multiple AIDL binder stubs. When a target app binds to one of the known OAID intent
 * actions, the Xposed hook module redirects the binding to this service, which returns
 * a deterministic spoofed OAID derived from the active Profile seed.
 *
 * Supported manufacturers and their intent actions:
 * - Huawei HMS: "com.uodis.opendevice.OPENIDS_SERVICE"
 * - OPPO/OnePlus/Realme: "com.heytap.openid.OPEN_ID_SERVICE", "action.com.heytap.openid.OPEN_ID_SERVICE"
 * - Oplus: "action.com.oplus.stdid.ID_SERVICE"
 * - MSA (Mobile Security Alliance): "com.bun.msa.action.bindto.service", "com.bun.msa.action.start.service"
 * - Samsung: "com.samsung.android.deviceidservice.DEVICEID_SERVICE"
 * - Honor: "com.hihonor.id.service"
 *
 * Each binder derives its OAID from `OaidDerivation.deriveOaid(seed, manufacturer)` using
 * the seed from `MmkvConfigStore.getActiveProfileSeed()`, ensuring deterministic output
 * that remains consistent for the same Profile across all service restarts.
 *
 * **Process**: Declared with `android:process=":boot"` in AndroidManifest.xml
 *
 * Requirements: 1.1, 1.2, 1.3, 1.4, 1.5, 1.6, 1.7, 1.8, 1.9
 */
class OAIDService : Service() {

    companion object {
        private const val TAG = "Tiger.OAIDService"

        // Intent action constants for routing
        const val ACTION_HUAWEI = "com.uodis.opendevice.OPENIDS_SERVICE"
        const val ACTION_OPPO = "com.heytap.openid.OPEN_ID_SERVICE"
        const val ACTION_OPPO_ALT = "action.com.heytap.openid.OPEN_ID_SERVICE"
        const val ACTION_OPLUS = "action.com.oplus.stdid.ID_SERVICE"
        const val ACTION_MSA_BIND = "com.bun.msa.action.bindto.service"
        const val ACTION_MSA_START = "com.bun.msa.action.start.service"
        const val ACTION_SAMSUNG = "com.samsung.android.deviceidservice.DEVICEID_SERVICE"
        const val ACTION_HONOR = "com.hihonor.id.service"
    }

    // ========================================================================
    // Huawei OAID Binder (IOpenDeviceIdentifierService)
    // ========================================================================

    /**
     * Huawei HMS OAID binder stub.
     * Responds to `com.uodis.opendevice.OPENIDS_SERVICE` intent action.
     * Returns OAID derived with manufacturer="huawei".
     */
    private val huaweiBinder = object : IOpenDeviceIdentifierService() {
        override fun getOaid(): String {
            return deriveOaidSafe("huawei")
        }

        override fun isOaidTrackLimited(): Boolean {
            // Return false to indicate tracking is allowed (normal device behavior)
            return false
        }
    }

    // ========================================================================
    // OPPO/OnePlus/Realme Binder (IOpenID)
    // ========================================================================

    /**
     * OPPO/OnePlus/Realme OAID binder stub.
     * Responds to `com.heytap.openid.OPEN_ID_SERVICE` and
     * `action.com.heytap.openid.OPEN_ID_SERVICE` intent actions.
     * Returns OAID derived with manufacturer="oppo".
     */
    private val oppoBinder = object : IOpenID() {
        override fun getSerID(pkgName: String?, sign: String?, type: Int): String {
            // type 0 = OAID, type 1 = VAID, type 2 = AAID
            // For all types we return the same derived OAID (consistent with real SDK behavior)
            return deriveOaidSafe("oppo")
        }
    }

    // ========================================================================
    // Oplus Standard ID Binder (IOpenID)
    // ========================================================================

    /**
     * Oplus standard ID binder stub.
     * Responds to `action.com.oplus.stdid.ID_SERVICE` intent action.
     * Returns OAID derived with manufacturer="oplus".
     *
     * Uses the same IOpenID interface as OPPO but derives with a different
     * manufacturer string to produce a distinct OAID per the design spec.
     */
    private val oplusBinder = object : IOpenID() {
        override fun getSerID(pkgName: String?, sign: String?, type: Int): String {
            return deriveOaidSafe("oplus")
        }
    }

    // ========================================================================
    // MSA (Mobile Security Alliance) Binder (IMsaService)
    // ========================================================================

    /**
     * MSA OAID binder stub.
     * Responds to `com.bun.msa.action.bindto.service` and
     * `com.bun.msa.action.start.service` intent actions.
     * Returns OAID derived with manufacturer="msa".
     */
    private val msaBinder = object : IMsaService() {
        override fun getOAID(): String {
            return deriveOaidSafe("msa")
        }
    }

    // ========================================================================
    // Samsung Device ID Binder (IDeviceIdService)
    // ========================================================================

    /**
     * Samsung Device ID binder stub.
     * Responds to `com.samsung.android.deviceidservice.DEVICEID_SERVICE` intent action.
     * Returns OAID and TIFA derived with manufacturer="samsung".
     */
    private val samsungBinder = object : IDeviceIdService() {
        override fun getOAID(): String {
            return deriveOaidSafe("samsung")
        }

        override fun getTIFA(): String {
            // TIFA (Tracking Identifier For Advertising) uses the same derivation
            // as OAID on Samsung — they are functionally equivalent identifiers
            return deriveOaidSafe("samsung")
        }
    }

    // ========================================================================
    // Honor ID Binder (IHonorIdService)
    // ========================================================================

    /**
     * Honor OAID binder stub.
     * Responds to `com.hihonor.id.service` intent action.
     * Returns OAID derived with manufacturer="honor".
     */
    private val honorBinder = object : IHonorIdService() {
        override fun getOAID(): String {
            return deriveOaidSafe("honor")
        }
    }

    // ========================================================================
    // Service Lifecycle
    // ========================================================================

    override fun onCreate() {
        super.onCreate()
        Log.i(TAG, "OAIDService created in process: ${android.os.Process.myPid()}")
    }

    /**
     * Routes incoming bind requests to the appropriate manufacturer binder
     * based on the intent action.
     *
     * @param intent The binding intent containing the action that identifies
     *               which manufacturer's OAID SDK is requesting the service.
     * @return The appropriate IBinder for the manufacturer, or null if the
     *         action is unrecognized.
     */
    override fun onBind(intent: Intent?): IBinder? {
        val action = intent?.action
        Log.d(TAG, "onBind: action=$action")

        return when (action) {
            // Huawei HMS OAID
            ACTION_HUAWEI -> {
                Log.d(TAG, "Binding Huawei OAID binder")
                huaweiBinder
            }

            // OPPO/OnePlus/Realme
            ACTION_OPPO, ACTION_OPPO_ALT -> {
                Log.d(TAG, "Binding OPPO OAID binder")
                oppoBinder
            }

            // Oplus standard ID
            ACTION_OPLUS -> {
                Log.d(TAG, "Binding Oplus OAID binder")
                oplusBinder
            }

            // MSA (Mobile Security Alliance)
            ACTION_MSA_BIND, ACTION_MSA_START -> {
                Log.d(TAG, "Binding MSA OAID binder")
                msaBinder
            }

            // Samsung
            ACTION_SAMSUNG -> {
                Log.d(TAG, "Binding Samsung OAID binder")
                samsungBinder
            }

            // Honor
            ACTION_HONOR -> {
                Log.d(TAG, "Binding Honor OAID binder")
                honorBinder
            }

            else -> {
                Log.w(TAG, "Unknown OAID bind action: $action — returning null")
                null
            }
        }
    }

    override fun onUnbind(intent: Intent?): Boolean {
        Log.d(TAG, "onUnbind: action=${intent?.action}")
        // Return true to allow rebinding via onRebind()
        return true
    }

    override fun onRebind(intent: Intent?) {
        Log.d(TAG, "onRebind: action=${intent?.action}")
    }

    override fun onDestroy() {
        Log.i(TAG, "OAIDService destroyed")
        super.onDestroy()
    }

    // ========================================================================
    // OAID Derivation Helper
    // ========================================================================

    /**
     * Safely derives an OAID for the given manufacturer.
     *
     * Reads the active profile seed from MmkvConfigStore and delegates to
     * [OaidDerivation.deriveOaid]. If the seed is empty (no active profile),
     * returns a zeroed UUID to avoid crashes in target apps.
     *
     * @param manufacturer one of the supported manufacturer strings
     * @return UUID-formatted OAID string
     */
    private fun deriveOaidSafe(manufacturer: String): String {
        return try {
            val seed = MmkvConfigStore.getActiveProfileSeed()
            if (seed.isEmpty()) {
                Log.w(TAG, "No active profile seed, returning zeroed OAID for $manufacturer")
                return ZEROED_OAID
            }
            val oaid = OaidDerivation.deriveOaid(seed, manufacturer)
            Log.d(TAG, "Derived OAID for $manufacturer: $oaid")
            oaid
        } catch (e: Exception) {
            Log.e(TAG, "Failed to derive OAID for $manufacturer", e)
            ZEROED_OAID
        }
    }
}

/**
 * Fallback OAID value used when no active profile is configured or derivation fails.
 * A zeroed UUID is a valid format that won't crash target apps but clearly indicates
 * no real identifier is available.
 */
private const val ZEROED_OAID = "00000000-0000-0000-0000-000000000000"
