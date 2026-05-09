package com.tiger.mask.oaid.aidl

import android.os.Binder
import android.os.IBinder
import android.os.IInterface
import android.os.Parcel

/**
 * Huawei OAID AIDL interface stub.
 *
 * Mirrors the Huawei HMS `com.uodis.opendevice.aidl.OpenDeviceIdentifierService` interface.
 * Since we don't have the real AIDL-generated code, this provides a manual Binder stub
 * implementation that responds to the same transaction codes the Huawei OAID SDK expects.
 *
 * Transaction codes reverse-engineered from Huawei HMS OAID SDK:
 * - TRANSACTION_getOaid = 1 (IBinder.FIRST_CALL_TRANSACTION + 0)
 * - TRANSACTION_isOaidTrackLimited = 2 (IBinder.FIRST_CALL_TRANSACTION + 1)
 *
 * Requirements: 1.1, 1.7
 */
abstract class IOpenDeviceIdentifierService : Binder(), IInterface {

    companion object {
        private const val DESCRIPTOR = "com.uodis.opendevice.aidl.OpenDeviceIdentifierService"
        private const val TRANSACTION_GET_OAID = IBinder.FIRST_CALL_TRANSACTION + 0
        private const val TRANSACTION_IS_OAID_TRACK_LIMITED = IBinder.FIRST_CALL_TRANSACTION + 1
    }

    init {
        attachInterface(this, DESCRIPTOR)
    }

    override fun asBinder(): IBinder = this

    /**
     * Returns the spoofed OAID for Huawei devices.
     * Called by Huawei HMS OAID SDK via `AdvertisingIdClient.getAdvertisingIdInfo()`.
     */
    abstract fun getOaid(): String

    /**
     * Returns whether OAID tracking is limited (ad personalization opt-out).
     * We always return false to indicate tracking is allowed, matching normal device behavior.
     */
    abstract fun isOaidTrackLimited(): Boolean

    override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
        when (code) {
            TRANSACTION_GET_OAID -> {
                data.enforceInterface(DESCRIPTOR)
                val result = getOaid()
                reply?.apply {
                    writeNoException()
                    writeString(result)
                }
                return true
            }
            TRANSACTION_IS_OAID_TRACK_LIMITED -> {
                data.enforceInterface(DESCRIPTOR)
                val result = isOaidTrackLimited()
                reply?.apply {
                    writeNoException()
                    writeInt(if (result) 1 else 0)
                }
                return true
            }
            else -> return super.onTransact(code, data, reply, flags)
        }
    }
}
