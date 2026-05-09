package com.tiger.mask.oaid.aidl

import android.os.Binder
import android.os.IBinder
import android.os.IInterface
import android.os.Parcel

/**
 * Honor OAID AIDL interface stub.
 *
 * Mirrors Honor's `com.hihonor.id.IHonorIdService` interface used for retrieving
 * the OAID on Honor devices (post-Huawei split, Honor uses its own SDK).
 *
 * Transaction codes reverse-engineered from Honor ID SDK:
 * - TRANSACTION_getOAID = 1 (IBinder.FIRST_CALL_TRANSACTION + 0)
 *
 * Requirements: 1.8
 */
abstract class IHonorIdService : Binder(), IInterface {

    companion object {
        private const val DESCRIPTOR = "com.hihonor.id.IHonorIdService"
        private const val TRANSACTION_GET_OAID = IBinder.FIRST_CALL_TRANSACTION + 0
    }

    init {
        attachInterface(this, DESCRIPTOR)
    }

    override fun asBinder(): IBinder = this

    /**
     * Returns the spoofed OAID for Honor devices.
     */
    abstract fun getOAID(): String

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
            else -> return super.onTransact(code, data, reply, flags)
        }
    }
}
