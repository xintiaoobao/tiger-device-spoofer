package com.tiger.xposed.bridge

import kotlinx.serialization.Serializable

/**
 * Immutable, read-only snapshot of the SIM-related subset of a [ConfigBridge.ConfigPayload]
 * for a single target package.
 *
 * This type is the **shared data contract** (design.md §3.1 / §4.3) between:
 * - `SimMaskHook`           — existing client-side `TelephonyManager` / `SubscriptionManager` hooks.
 * - `SubscriptionTripleHook` — new system_server / com.android.phone side (Req 3).
 * - `NtnPhoneHook`           — new satellite phone hooks (Req 10).
 *
 * The contract is intentionally **data-only** (a peer of [ConfigBridge] rather than a member
 * of `SimMaskHook`) to preserve module-level isolation: any module that needs SIM spoofing
 * data constructs its own snapshot via [SimConfigSnapshotFactory.from] instead of reaching
 * into another hook's internal state.
 *
 * "Same snapshot" guarantee (Req 10 AC 3):
 * - Each module calls [SimConfigSnapshotFactory.from] **once** in its `install()` entry and
 *   closes over the returned instance in every registered `XC_MethodHook`.
 * - Within a single invocation chain (e.g. `getImei(slot)` followed by `getDeviceId(slot)`),
 *   both hook handlers read the exact same immutable [slots] / [imeiBySlot] map, so they
 *   resolve to the same [ConfigBridge.SimMaskConfig] instance.
 * - Config hot-swap is handled by `HotSwappableHook`, which replaces the handler as a whole —
 *   no mid-call snapshot change is possible.
 *
 * Immutability note:
 * - [slots] and [imeiBySlot] are produced by Kotlin collection builders that return
 *   structurally-immutable `Map` views; no consumer is given a mutable reference. We rely on
 *   "read-only by convention" rather than `Collections.unmodifiableMap(...)` wrappers, matching
 *   the style of [ConfigBridge.ConfigPayload] (see design.md §4.3).
 *
 * @property slots             `slotIndex (0, 1, ...) -> SimMaskConfig`. Single-SIM profiles only
 *                             contain key 0. Missing slots in the input config are absent here.
 * @property primarySlot       Fallback slot used by [forSlot] when the caller-requested slot is
 *                             absent. Equals `slots.keys.min()`, or `0` for an empty config.
 * @property packageName       The target app package this snapshot was built for. Debug/log use
 *                             only; it does not affect semantics.
 * @property snapshotVersion   Monotonically increasing counter assigned by
 *                             [SimConfigSnapshotFactory.from]. Two snapshots with the same
 *                             `snapshotVersion` are the same instance — useful for log
 *                             correlation and the "same snapshot" assertion.
 * @property imeiBySlot        `slotIndex -> IMEI` derived from
 *                             [ConfigBridge.DeviceMaskConfig.imei] (slot 0) and
 *                             [ConfigBridge.DeviceMaskConfig.imei2] (slot 1). Empty strings are
 *                             **not** stored, so `imeiBySlot[slot] == null` means "no IMEI
 *                             configured for that slot" (not "configured as empty").
 */
@Serializable
data class SimConfigSnapshot(
    val slots: Map<Int, ConfigBridge.SimMaskConfig>,
    val primarySlot: Int,
    val packageName: String,
    val snapshotVersion: Long,
    val imeiBySlot: Map<Int, String>,
) {
    /**
     * Return the [ConfigBridge.SimMaskConfig] for [slot], falling back to [primarySlot] when
     * the requested slot is absent. Returns `null` only when neither the requested slot nor
     * [primarySlot] has a config (i.e. [slots] is empty).
     */
    fun forSlot(slot: Int): ConfigBridge.SimMaskConfig? = slots[slot] ?: slots[primarySlot]

    /**
     * Return the IMEI for [slot], falling back to [primarySlot] and finally to an empty string
     * (never `null`) so callers can safely assign it to Android APIs that treat `null` as
     * "no value" (which would defeat the spoof).
     */
    fun deviceImeiForSlot(slot: Int): String =
        imeiBySlot[slot] ?: imeiBySlot[primarySlot] ?: ""
}

/**
 * Factory for constructing [SimConfigSnapshot] from a live [ConfigBridge.ConfigPayload].
 *
 * Each call to [from] produces a new snapshot with a fresh, monotonically-increasing
 * [SimConfigSnapshot.snapshotVersion]. Two snapshots sharing the same version are therefore
 * guaranteed to be the same instance — this is the primitive the "same snapshot" invariant
 * (Req 10 AC 3) is built on.
 */
object SimConfigSnapshotFactory {

    /**
     * Global counter for [SimConfigSnapshot.snapshotVersion] assignment.
     *
     * `@Volatile` provides publication visibility across threads; the pre-increment
     * `++versionCounter` is strictly monotonic within a single thread. In practice each
     * Target_App process has at most one `handleLoadPackage` thread issuing `from()` calls,
     * so racing producers are not expected — the counter exists to correlate log lines,
     * not to drive correctness.
     */
    @Volatile
    private var versionCounter: Long = 0

    /**
     * Build a snapshot from the given [config] for [packageName].
     *
     * Slot aggregation rules (design.md §4.3):
     * - `slots = config.sim.associateBy { it.slot }`. If the input contains duplicate slots,
     *   `associateBy` keeps the last occurrence — we accept this since a well-formed profile
     *   has at most one `SimMaskConfig` per slot.
     * - `primarySlot = slots.keys.minOrNull() ?: 0`. An empty `config.sim` yields `primarySlot = 0`
     *   and an empty [SimConfigSnapshot.slots], so [SimConfigSnapshot.forSlot] returns `null`
     *   for every slot — correct "no spoof configured" semantics.
     * - `imeiBySlot` takes slot 0 from [ConfigBridge.DeviceMaskConfig.imei] and slot 1 from
     *   `imei2`. Empty strings are skipped, so the map only contains slots with real IMEIs
     *   (an empty IMEI means "no spoof" and must not shadow the primary-slot fallback).
     */
    fun from(config: ConfigBridge.ConfigPayload, packageName: String): SimConfigSnapshot {
        val slotMap = config.sim.associateBy { it.slot }
        val primary = slotMap.keys.minOrNull() ?: 0
        val imeiMap = buildMap {
            if (config.device.imei.isNotEmpty()) put(0, config.device.imei)
            if (config.device.imei2.isNotEmpty()) put(1, config.device.imei2)
        }
        val version = ++versionCounter
        return SimConfigSnapshot(
            slots = slotMap,
            primarySlot = primary,
            packageName = packageName,
            snapshotVersion = version,
            imeiBySlot = imeiMap,
        )
    }
}
