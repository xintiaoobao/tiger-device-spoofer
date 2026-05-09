package com.tiger.mask.oaid.aidl

import android.os.Binder
import android.os.IBinder
import android.os.IInterface
import android.os.Parcel

/**
 * OPPO/OnePlus/Realme/Oplus OAID AIDL interface stub.
 *
 * Mirrors the Heytap `com.heytap.openid.IOpenID` interface used by OPPO, OnePlus,
 * Realme, and Oplus devices for advertising identifier retrieval.
 *
 * Transaction codes reverse-engineered from Heytap OpenID SDK:
 * - TRANSACTION_getSerID = 1 (IBinder.FIRST_CALL_TRANSACTION + 0)
 *
 * The `getSerID` method accepts:
 * - pkgName: calling app's package name
 * - sign: calling app's signing certificate hash
 * - type: identifier type (0 = OAID, 1 = VAID, 2 = AAID)
 *
 * Requirements: 1.2, 1.3
 */
abstract class IOpenID : Binder(), IInterface {

    companion object {
        private const val DESCRIPTOR = "com.heytap.openid.IOpenID"
        private const val TRANSACTION_GET_SER_ID = IBinder.FIRST_CALL_TRANSACTION + 0
    }

    init {
        attachInterface(this, DESCRIPTOR)
    }

    override fun asBinder(): IBinder = this

    /**
     * Returns the spoofed serial ID (OAID) for OPPO/OnePlus/Realme/Oplus devices.
     *
     * @param pkgName the calling app's package name
     * @param sign the calling app's signing certificate hash (SHA-256)
     * @param type identifier type: 0=OAID, 1=VAID, 2=AAID
     * @return UUID-formatted OAID string
     */
    abstract fun getSerID(pkgName: String?, sign: String?, type: Int): String

    override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
        when (code) {
            TRANSACTION_GET_SER_ID -> {
                data.enforceInterface(DESCRIPTOR)
                val pkgName = data.readString()
                val sign = data.readString()
                val type = data.readInt()
                val result = getSerID(pkgName, sign, type)
                reply?.apply {
                    writeNoException()
                    writeString(result)
                }
                return true
            }
            else -> return super.onTransact(code, data, reply, flags)
        }
    }
}
