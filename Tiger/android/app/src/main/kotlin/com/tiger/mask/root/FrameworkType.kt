package com.tiger.mask.root

/**
 * Supported root framework types.
 *
 * Detection priority order: MAGISK → KERNELSU → KERNELPATCH → APATCH → NONE
 */
enum class FrameworkType {
    /** Magisk root framework (magiskd socket, /data/adb/magisk) */
    MAGISK,

    /** KernelSU root framework (/data/adb/ksu) */
    KERNELSU,

    /** KernelPatch root framework (/data/adb/kpatch) */
    KERNELPATCH,

    /** APatch root framework (/data/adb/apatch) */
    APATCH,

    /** No root framework detected */
    NONE
}
