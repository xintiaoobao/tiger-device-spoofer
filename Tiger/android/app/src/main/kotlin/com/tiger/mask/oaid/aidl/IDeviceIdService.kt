package com.tiger.mask.oaid.aidl

import android.os.Binder
import android.os.IBinder
import android.os.IInterface
import android.os.Parcel

/**
 * Samsung Device ID AIDL interface stub.
 *
 * Mirrors Samsung's `com.samsung.android.deviceidservice.IDeviceIdService` interface
 * used for retrieving OAID and TIFA (Tracking Identifier For Advertising) on Samsung devices.
 *
 * Transaction codes reverse-engineered from Samsung Advertising ID SDK:
 * - TRANSACTION_getOAID = 1 (IBinder.FIRST_CALL_TRANSACTION + 0)
 * - TRANSACTION_getTIFA = 2 (IBinder.FIRST_CALL_TRANSACTION + 1)
 *
 * Requirements: 1.5
 */
abstract class IDeviceIdService : Binder(), IInterface {

    companion object {
        private const val DESCRIPTOR = "com.samsung.android.deviceidservice.IDeviceIdService"
        private const val TRANSACTION_GET_OAID = IBinder.FIRST_CALL_TRANSACTION + 0
        private const val TRANSACTION_GET_TIFA = IBinder.FIRST_CALL_TRANSACTION + 1
    }

    init {
        attachInterface(this, DESCRIPTOR)
    }

    override fun asBinder(): IBinder = this

    /**
     * Returns the spoofed OAID for Samsung devices.
     */
    abstract fun getOAID(): String

    /**
     * Returns the spoofed TIFA (Tracking Identifier For Advertising) for Samsung devices.
     * TIFA is Samsung's equivalent of Google Advertising ID.
     */
    abstract fun getTIFA(): String

    override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
        when (code) {
            TRANSACTION_GET_OAID -> {
                data.enforceInterface(DESCRIPTOR)
                val result = getOAID()
                reply?.apply {
                    writeNoException()
                    writeString(result)
                }
                return true
            }
            TRANSACTION_GET_TIFA -> {
                data.enforceInterface(DESCRIPTOR)
                val result = getTIFA()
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
