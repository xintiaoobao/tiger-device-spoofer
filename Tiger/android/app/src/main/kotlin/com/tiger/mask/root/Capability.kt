package com.tiger.mask.root

/**
 * Capabilities that a root framework adapter may support.
 *
 * Not all frameworks support all capabilities. Use [RootFrameworkAdapter.capabilities]
 * to query what the active framework can do before invoking operations.
 */
enum class Capability {
    /** Can install modules (Magisk modules, KSU modules, KPM, APatch modules) */
    MODULE_INSTALL,

    /** Can uninstall/remove modules */
    MODULE_UNINSTALL,

    /** Zygisk injection support (Magisk 24+, Zygisk Next for KSU/APatch) */
    ZYGISK,

    /** Shamiko (MagiskHide successor) process hiding */
    SHAMIKO,

    /** Denylist / hide list management */
    DENYLIST,

    /** Su binary grant/revoke per-app root access */
    SU_GRANT,

    /** OverlayFS support for system partition modifications */
    OVERLAY_FS,

    /** Kernel module loading support (KernelPatch KPM) */
    KERNEL_MODULE
}
