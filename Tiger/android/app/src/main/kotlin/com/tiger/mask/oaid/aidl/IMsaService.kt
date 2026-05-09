package com.tiger.mask.oaid.aidl

import android.os.Binder
import android.os.IBinder
import android.os.IInterface
import android.os.Parcel

/**
 * MSA (Mobile Security Alliance) OAID AIDL interface stub.
 *
 * Mirrors the MSA `com.bun.lib.MsaIdInterface` interface used by the
 * Mobile Security Alliance SDK (commonly used by Chinese OEMs like Xiaomi, Vivo, etc.)
 * for retrieving the unified OAID on devices without manufacturer-specific SDKs.
 *
 * Transaction codes reverse-engineered from MSA SDK:
 * - TRANSACTION_getOAID = 1 (IBinder.FIRST_CALL_TRANSACTION + 0)
 *
 * Requirements: 1.4
 */
abstract class IMsaService : Binder(), IInterface {

    companion object {
        private const val DESCRIPTOR = "com.bun.lib.MsaIdInterface"
        private const val TRANSACTION_GET_OAID = IBinder.FIRST_CALL_TRANSACTION + 0
    }

    init {
        attachInterface(this, DESCRIPTOR)
    }

    override fun asBinder(): IBinder = this

    /**
     * Returns the spoofed OAID for MSA-compatible devices.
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
