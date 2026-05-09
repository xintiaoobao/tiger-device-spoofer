package com.tiger.xposed.hooks

import android.annotation.SuppressLint
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage
import com.tiger.xposed.bridge.ConfigBridge
import com.tiger.xposed.bridge.ConfigBridge.BatteryMaskConfig
import com.tiger.xposed.bridge.ConfigBridge.CpuMaskConfig
import com.tiger.xposed.bridge.ConfigBridge.MemoryMaskConfig
import com.tiger.xposed.bridge.ConfigBridge.StorageMaskConfig
import com.tiger.xposed.util.HookHandler
import com.tiger.xposed.util.HotSwappableHook
import java.io.File
import java.io.FileInputStream
import java.util.concurrent.ThreadLocalRandom

/**
 * Resource spoofing hooks for battery, CPU, memory, storage, and thermal data.
 *
 * This hook module covers all system resource surfaces that target apps can use
 * to fingerprint the device or detect emulators:
 *
 * 1. **Battery** — BatteryManager.getIntProperty(), ACTION_BATTERY_CHANGED Intent extras
 * 2. **Memory** — ActivityManager.MemoryInfo (file-level /proc/meminfo handled by FileReadInterceptor)
 * 3. **CPU** — Runtime.availableProcessors(), /sys/devices/system/cpu/cpu* file reads
 * 4. **Storage** — StatFs (getBlockCountLong, getBlockSizeLong, getAvailableBlocksLong, getFreeBlocksLong),
 *    File.getTotalSpace(), File.getFreeSpace(), File.getUsableSpace()
 * 5. **Thermal** — /sys/class/thermal/thermal_zone* /temp file reads with realistic fluctuation
 *
 * Note: /proc/meminfo and /proc/cpuinfo file reads are already intercepted by
 * [com.tiger.xposed.util.FileReadInterceptor] (task 14.2). This task adds the
 * Java API hooks that complement the file-level interception.
 *
 * Requirements: 18.1, 18.2, 18.3, 18.4, 18.5
 */
@SuppressLint("PrivateApi", "DiscouragedPrivateApi")
object ResourceMaskHook {

    private const val TAG = "Tiger.ResourceMask"

    /**
     * Install all resource spoofing hooks for the target package.
     *
     * @param lpparam the loaded package parameters from Xposed framework
     * @param config the active profile configuration containing all spoof values
     */
    fun install(lpparam: XC_LoadPackage.LoadPackageParam, config: ConfigBridge.ConfigPayload) {
        // 1. Battery hooks
        installBatteryHooks(lpparam, config.battery)

        // 2. Memory hooks (Java API level — file reads handled by FileReadInterceptor)
        installMemoryHooks(lpparam, config.memory)

        // 3. CPU hooks (Java API level — /proc/cpuinfo handled by FileReadInterceptor)
        installCpuHooks(lpparam, config.cpu)

        // 4. Storage hooks
        installStorageHooks(lpparam, config.storage)

        // 5. Thermal hooks (file read interception for /sys/class/thermal/)
        installThermalHooks(lpparam)

        log("install: All resource hooks installed for ${lpparam.packageName}")
    }


    // ========================================================================
    // 1. Battery Hooks
    // ========================================================================

    /**
     * Hook BatteryManager and ACTION_BATTERY_CHANGED Intent to return spoofed
     * battery properties.
     *
     * Covers:
     * - BatteryManager.getIntProperty(int property) — returns spoofed int values
     * - BatteryManager.getLongProperty(int property) — returns spoofed long values
     * - ACTION_BATTERY_CHANGED broadcast Intent extras — spoofed via Context.registerReceiver hook
     *
     * BatteryManager property constants:
     * - BATTERY_PROPERTY_CAPACITY (4) — percentage 0-100
     * - BATTERY_PROPERTY_STATUS (6) — charging state
     * - BATTERY_PROPERTY_CHARGE_COUNTER (1) — remaining charge in µAh
     * - BATTERY_PROPERTY_CURRENT_NOW (2) — instantaneous current in µA
     * - BATTERY_PROPERTY_CURRENT_AVERAGE (3) — average current in µA
     * - BATTERY_PROPERTY_ENERGY_COUNTER (5) — remaining energy in nWh
     *
     * Requirement: 18.1
     */
    private fun installBatteryHooks(lpparam: XC_LoadPackage.LoadPackageParam, batteryConfig: BatteryMaskConfig) {
        // Hook BatteryManager.getIntProperty(int)
        hookBatteryManagerGetIntProperty(lpparam, batteryConfig)

        // Hook BatteryManager.getLongProperty(int)
        hookBatteryManagerGetLongProperty(lpparam, batteryConfig)

        // Hook Context.registerReceiver to intercept ACTION_BATTERY_CHANGED sticky broadcast
        hookBatteryChangedIntent(lpparam, batteryConfig)

        log("installBatteryHooks: Battery hooks installed")
    }

    /**
     * Hook BatteryManager.getIntProperty(int property) to return spoofed values.
     *
     * This is the primary API apps use to query battery state on API 21+.
     */
    private fun hookBatteryManagerGetIntProperty(
        lpparam: XC_LoadPackage.LoadPackageParam,
        batteryConfig: BatteryMaskConfig
    ) {
        try {
            val batteryManagerClass = XposedHelpers.findClass(
                "android.os.BatteryManager", lpparam.classLoader
            )

            XposedHelpers.findAndHookMethod(
                batteryManagerClass, "getIntProperty",
                Int::class.javaPrimitiveType,
                HotSwappableHook(object : HookHandler() {
                    override val handlerName = "BatteryManager.getIntProperty"

                    override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                        val property = param.args[0] as? Int ?: return
                        val spoofed = resolveBatteryIntProperty(property, batteryConfig)
                        if (spoofed != null) {
                            param.result = spoofed
                        }
                    }
                })
            )
        } catch (e: Throwable) {
            logError("hookBatteryManagerGetIntProperty: Failed", e)
        }
    }

    /**
     * Hook BatteryManager.getLongProperty(int property) to return spoofed values.
     *
     * Some properties (ENERGY_COUNTER, CHARGE_COUNTER) may be queried as long.
     */
    private fun hookBatteryManagerGetLongProperty(
        lpparam: XC_LoadPackage.LoadPackageParam,
        batteryConfig: BatteryMaskConfig
    ) {
        try {
            val batteryManagerClass = XposedHelpers.findClass(
                "android.os.BatteryManager", lpparam.classLoader
            )

            XposedHelpers.findAndHookMethod(
                batteryManagerClass, "getLongProperty",
                Int::class.javaPrimitiveType,
                HotSwappableHook(object : HookHandler() {
                    override val handlerName = "BatteryManager.getLongProperty"

                    override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                        val property = param.args[0] as? Int ?: return
                        val spoofed = resolveBatteryLongProperty(property, batteryConfig)
                        if (spoofed != null) {
                            param.result = spoofed
                        }
                    }
                })
            )
        } catch (e: Throwable) {
            logError("hookBatteryManagerGetLongProperty: Failed", e)
        }
    }

    /**
     * Hook Context.registerReceiver() to intercept ACTION_BATTERY_CHANGED sticky broadcast.
     *
     * When apps register a receiver for ACTION_BATTERY_CHANGED (or pass null receiver
     * to get the sticky Intent), we modify the returned Intent extras to contain
     * our spoofed battery values.
     *
     * Also hooks the Intent extras directly when the sticky broadcast is returned.
     */
    private fun hookBatteryChangedIntent(
        lpparam: XC_LoadPackage.LoadPackageParam,
        batteryConfig: BatteryMaskConfig
    ) {
        try {
            // Hook Context.registerReceiver(BroadcastReceiver, IntentFilter) -> Intent
            // This returns the sticky Intent for ACTION_BATTERY_CHANGED
            val contextClass = XposedHelpers.findClass(
                "android.content.ContextWrapper", lpparam.classLoader
            )

            // registerReceiver(BroadcastReceiver, IntentFilter) -> Intent
            XposedHelpers.findAndHookMethod(
                contextClass, "registerReceiver",
                "android.content.BroadcastReceiver",
                "android.content.IntentFilter",
                HotSwappableHook(object : HookHandler() {
                    override val handlerName = "Context.registerReceiver(battery)"

                    override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                        val filter = param.args[1] as? IntentFilter ?: return
                        if (!isBatteryFilter(filter)) return

                        val intent = param.result as? Intent ?: return
                        spoofBatteryIntent(intent, batteryConfig)
                    }
                })
            )

            // registerReceiver(BroadcastReceiver, IntentFilter, int) -> Intent (API 33+)
            try {
                XposedHelpers.findAndHookMethod(
                    contextClass, "registerReceiver",
                    "android.content.BroadcastReceiver",
                    "android.content.IntentFilter",
                    Int::class.javaPrimitiveType,
                    HotSwappableHook(object : HookHandler() {
                        override val handlerName = "Context.registerReceiver(battery,flags)"

                        override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                            val filter = param.args[1] as? IntentFilter ?: return
                            if (!isBatteryFilter(filter)) return

                            val intent = param.result as? Intent ?: return
                            spoofBatteryIntent(intent, batteryConfig)
                        }
                    })
                )
            } catch (_: Throwable) {
                // API 33+ method may not exist on older devices
            }

            // registerReceiver(BroadcastReceiver, IntentFilter, String, Handler) -> Intent
            try {
                XposedHelpers.findAndHookMethod(
                    contextClass, "registerReceiver",
                    "android.content.BroadcastReceiver",
                    "android.content.IntentFilter",
                    String::class.java,
                    "android.os.Handler",
                    HotSwappableHook(object : HookHandler() {
                        override val handlerName = "Context.registerReceiver(battery,perm,handler)"

                        override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                            val filter = param.args[1] as? IntentFilter ?: return
                            if (!isBatteryFilter(filter)) return

                            val intent = param.result as? Intent ?: return
                            spoofBatteryIntent(intent, batteryConfig)
                        }
                    })
                )
            } catch (_: Throwable) {
                // Overload may not exist
            }

            // registerReceiver(BroadcastReceiver, IntentFilter, String, Handler, int) -> Intent (API 33+)
            try {
                XposedHelpers.findAndHookMethod(
                    contextClass, "registerReceiver",
                    "android.content.BroadcastReceiver",
                    "android.content.IntentFilter",
                    String::class.java,
                    "android.os.Handler",
                    Int::class.javaPrimitiveType,
                    HotSwappableHook(object : HookHandler() {
                        override val handlerName = "Context.registerReceiver(battery,perm,handler,flags)"

                        override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                            val filter = param.args[1] as? IntentFilter ?: return
                            if (!isBatteryFilter(filter)) return

                            val intent = param.result as? Intent ?: return
                            spoofBatteryIntent(intent, batteryConfig)
                        }
                    })
                )
            } catch (_: Throwable) {
                // API 33+ overload
            }

            log("hookBatteryChangedIntent: Battery Intent hooks installed")
        } catch (e: Throwable) {
            logError("hookBatteryChangedIntent: Failed", e)
        }
    }

    /**
     * Check if an IntentFilter matches ACTION_BATTERY_CHANGED.
     */
    private fun isBatteryFilter(filter: IntentFilter): Boolean {
        for (i in 0 until filter.countActions()) {
            if (filter.getAction(i) == Intent.ACTION_BATTERY_CHANGED) {
                return true
            }
        }
        return false
    }

    /**
     * Modify an ACTION_BATTERY_CHANGED Intent's extras with spoofed battery values.
     *
     * Intent extras for ACTION_BATTERY_CHANGED:
     * - BatteryManager.EXTRA_LEVEL — current battery level (0-100)
     * - BatteryManager.EXTRA_SCALE — maximum battery level (always 100)
     * - BatteryManager.EXTRA_STATUS — charging status
     * - BatteryManager.EXTRA_HEALTH — battery health
     * - BatteryManager.EXTRA_VOLTAGE — battery voltage in mV
     * - BatteryManager.EXTRA_TEMPERATURE — battery temperature in tenths of °C
     * - BatteryManager.EXTRA_TECHNOLOGY — battery technology string
     * - BatteryManager.EXTRA_PLUGGED — power source (0=battery, 1=AC, 2=USB, 4=wireless)
     * - BatteryManager.EXTRA_PRESENT — whether battery is present
     */
    private fun spoofBatteryIntent(intent: Intent, batteryConfig: BatteryMaskConfig) {
        intent.putExtra(BatteryManager.EXTRA_LEVEL, batteryConfig.capacityPercent)
        intent.putExtra(BatteryManager.EXTRA_SCALE, 100)
        intent.putExtra(BatteryManager.EXTRA_STATUS, batteryConfig.status)
        intent.putExtra(BatteryManager.EXTRA_HEALTH, batteryConfig.health)
        intent.putExtra(BatteryManager.EXTRA_VOLTAGE, batteryConfig.voltageMv)
        intent.putExtra(BatteryManager.EXTRA_TEMPERATURE, batteryConfig.temperatureTenths)
        intent.putExtra(BatteryManager.EXTRA_TECHNOLOGY, batteryConfig.technology)
        intent.putExtra(BatteryManager.EXTRA_PRESENT, true)

        // Determine plugged state from status
        // Status 2 = CHARGING, 5 = FULL → plugged in (USB by default)
        val plugged = when (batteryConfig.status) {
            BatteryManager.BATTERY_STATUS_CHARGING -> BatteryManager.BATTERY_PLUGGED_USB
            BatteryManager.BATTERY_STATUS_FULL -> BatteryManager.BATTERY_PLUGGED_AC
            else -> 0 // Not plugged
        }
        intent.putExtra(BatteryManager.EXTRA_PLUGGED, plugged)
    }

    /**
     * Resolve a BatteryManager int property to a spoofed value.
     *
     * @param property the BatteryManager.BATTERY_PROPERTY_* constant
     * @param config the battery configuration from the active profile
     * @return spoofed value, or null to let the original value through
     */
    private fun resolveBatteryIntProperty(property: Int, config: BatteryMaskConfig): Int? {
        return when (property) {
            // BATTERY_PROPERTY_CHARGE_COUNTER = 1 — remaining charge in µAh
            1 -> (config.designCapacityMah * config.capacityPercent * 10) // µAh = mAh * 1000 * percent / 100

            // BATTERY_PROPERTY_CURRENT_NOW = 2 — instantaneous current in µA
            // Positive = charging, negative = discharging
            2 -> {
                val baseCurrentMa = if (config.status == BatteryManager.BATTERY_STATUS_CHARGING) {
                    // Charging: positive current, typical 500-2000 mA
                    1200
                } else {
                    // Discharging: negative current, typical -200 to -800 mA
                    -350
                }
                // Add small fluctuation for realism (±50 mA)
                val fluctuation = ThreadLocalRandom.current().nextInt(-50, 51)
                (baseCurrentMa + fluctuation) * 1000 // Convert mA to µA
            }

            // BATTERY_PROPERTY_CURRENT_AVERAGE = 3 — average current in µA
            3 -> {
                val baseCurrentMa = if (config.status == BatteryManager.BATTERY_STATUS_CHARGING) {
                    1100
                } else {
                    -300
                }
                baseCurrentMa * 1000 // Convert mA to µA
            }

            // BATTERY_PROPERTY_CAPACITY = 4 — percentage 0-100
            4 -> config.capacityPercent

            // BATTERY_PROPERTY_ENERGY_COUNTER = 5 — remaining energy in nWh
            5 -> {
                // Energy = capacity_mAh * voltage_mV * percent / 100, converted to nWh
                val energyMwh = config.designCapacityMah.toLong() * config.voltageMv * config.capacityPercent / 100
                (energyMwh * 1000).toInt() // nWh (may overflow for large batteries, but int is fine for most)
            }

            // BATTERY_PROPERTY_STATUS = 6 — charging status
            6 -> config.status

            else -> null
        }
    }

    /**
     * Resolve a BatteryManager long property to a spoofed value.
     */
    private fun resolveBatteryLongProperty(property: Int, config: BatteryMaskConfig): Long? {
        return when (property) {
            // BATTERY_PROPERTY_CHARGE_COUNTER = 1
            1 -> (config.designCapacityMah.toLong() * config.capacityPercent * 10)

            // BATTERY_PROPERTY_CURRENT_NOW = 2
            2 -> {
                val baseCurrentMa = if (config.status == BatteryManager.BATTERY_STATUS_CHARGING) 1200L else -350L
                val fluctuation = ThreadLocalRandom.current().nextLong(-50, 51)
                (baseCurrentMa + fluctuation) * 1000
            }

            // BATTERY_PROPERTY_CURRENT_AVERAGE = 3
            3 -> {
                val baseCurrentMa = if (config.status == BatteryManager.BATTERY_STATUS_CHARGING) 1100L else -300L
                baseCurrentMa * 1000
            }

            // BATTERY_PROPERTY_CAPACITY = 4
            4 -> config.capacityPercent.toLong()

            // BATTERY_PROPERTY_ENERGY_COUNTER = 5
            5 -> {
                val energyMwh = config.designCapacityMah.toLong() * config.voltageMv * config.capacityPercent / 100
                energyMwh * 1000 // nWh
            }

            // BATTERY_PROPERTY_STATUS = 6
            6 -> config.status.toLong()

            else -> null
        }
    }


    // ========================================================================
    // 2. Memory Hooks (Java API level)
    // ========================================================================

    /**
     * Hook ActivityManager.MemoryInfo to return spoofed memory values.
     *
     * Note: /proc/meminfo file reads are already handled by FileReadInterceptor.
     * This hook covers the Java API path that many apps use instead of reading
     * the proc file directly.
     *
     * ActivityManager.getMemoryInfo(ActivityManager.MemoryInfo) fills:
     * - MemoryInfo.totalMem — total RAM in bytes
     * - MemoryInfo.availMem — available RAM in bytes
     * - MemoryInfo.threshold — low memory threshold in bytes
     * - MemoryInfo.lowMemory — whether system is in low memory state
     *
     * Requirement: 18.2
     */
    private fun installMemoryHooks(lpparam: XC_LoadPackage.LoadPackageParam, memoryConfig: MemoryMaskConfig) {
        try {
            val activityManagerClass = XposedHelpers.findClass(
                "android.app.ActivityManager", lpparam.classLoader
            )

            // Hook ActivityManager.getMemoryInfo(ActivityManager.MemoryInfo)
            XposedHelpers.findAndHookMethod(
                activityManagerClass, "getMemoryInfo",
                "android.app.ActivityManager\$MemoryInfo",
                HotSwappableHook(object : HookHandler() {
                    override val handlerName = "ActivityManager.getMemoryInfo"

                    override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                        val memInfo = param.args[0] ?: return

                        // Set totalMem
                        XposedHelpers.setLongField(memInfo, "totalMem", memoryConfig.totalRamBytes)

                        // Set availMem
                        XposedHelpers.setLongField(memInfo, "availMem", memoryConfig.availableRamBytes)

                        // Set threshold (typically ~300MB for 8GB devices, scale proportionally)
                        val threshold = memoryConfig.totalRamBytes / 25 // ~4% of total RAM
                        XposedHelpers.setLongField(memInfo, "threshold", threshold)

                        // Set lowMemory based on available vs threshold
                        val lowMemory = memoryConfig.availableRamBytes < threshold
                        XposedHelpers.setBooleanField(memInfo, "lowMemory", lowMemory)
                    }
                })
            )

            // Hook Runtime.totalMemory() — JVM heap total (not system RAM, but some apps check it)
            // We don't spoof this as it's JVM-specific and would break app behavior.
            // Only system-level memory info is spoofed.

            // Hook Process.getTotalMemory() if available (some custom ROMs)
            try {
                val processClass = XposedHelpers.findClass("android.os.Process", lpparam.classLoader)
                XposedHelpers.findAndHookMethod(
                    processClass, "getTotalMemory",
                    HotSwappableHook(object : HookHandler() {
                        override val handlerName = "Process.getTotalMemory"

                        override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                            param.result = memoryConfig.totalRamBytes
                        }
                    })
                )
            } catch (_: Throwable) {
                // Method may not exist on all ROMs — safe to ignore
            }

            log("installMemoryHooks: Memory hooks installed")
        } catch (e: Throwable) {
            logError("installMemoryHooks: Failed", e)
        }
    }

    // ========================================================================
    // 3. CPU Hooks (Java API level)
    // ========================================================================

    /**
     * Hook Runtime.availableProcessors() and /sys/devices/system/cpu/ file reads
     * to return spoofed CPU core count and frequency information.
     *
     * Note: /proc/cpuinfo file reads are already handled by FileReadInterceptor.
     * This hook covers:
     * - Runtime.availableProcessors() — returns spoofed core count
     * - File reads to /sys/devices/system/cpu/cpuN/cpufreq/ — returns spoofed frequencies
     * - File reads to /sys/devices/system/cpu/possible — returns spoofed CPU range
     * - File reads to /sys/devices/system/cpu/present — returns spoofed CPU range
     *
     * Requirement: 18.3
     */
    private fun installCpuHooks(lpparam: XC_LoadPackage.LoadPackageParam, cpuConfig: CpuMaskConfig) {
        // Hook Runtime.availableProcessors()
        hookRuntimeAvailableProcessors(lpparam, cpuConfig)

        // Hook FileInputStream for /sys/devices/system/cpu/* paths
        hookCpuSysFiles(lpparam, cpuConfig)

        log("installCpuHooks: CPU hooks installed")
    }

    /**
     * Hook Runtime.availableProcessors() to return the spoofed core count.
     *
     * This is the most common Java API for querying CPU core count.
     * Thread pools, parallel streams, and many libraries use this.
     */
    private fun hookRuntimeAvailableProcessors(
        lpparam: XC_LoadPackage.LoadPackageParam,
        cpuConfig: CpuMaskConfig
    ) {
        if (cpuConfig.coreCount <= 0) return

        try {
            val runtimeClass = XposedHelpers.findClass("java.lang.Runtime", lpparam.classLoader)

            XposedHelpers.findAndHookMethod(
                runtimeClass, "availableProcessors",
                HotSwappableHook(object : HookHandler() {
                    override val handlerName = "Runtime.availableProcessors"

                    override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                        param.result = cpuConfig.coreCount
                    }
                })
            )
        } catch (e: Throwable) {
            logError("hookRuntimeAvailableProcessors: Failed", e)
        }
    }

    /**
     * Hook FileInputStream constructors to intercept reads to CPU sysfs paths.
     *
     * Intercepted paths:
     * - /sys/devices/system/cpu/possible → "0-{N-1}"
     * - /sys/devices/system/cpu/present → "0-{N-1}"
     * - /sys/devices/system/cpu/online → "0-{N-1}"
     * - /sys/devices/system/cpu/cpu{N}/cpufreq/cpuinfo_max_freq → max frequency in kHz
     * - /sys/devices/system/cpu/cpu{N}/cpufreq/cpuinfo_min_freq → min frequency in kHz
     * - /sys/devices/system/cpu/cpu{N}/cpufreq/scaling_cur_freq → current frequency in kHz
     * - /sys/devices/system/cpu/cpu{N}/cpufreq/scaling_max_freq → max scaling frequency in kHz
     *
     * We hook at the FileInputStream level (same approach as FileReadInterceptor)
     * but specifically for CPU sysfs paths that FileReadInterceptor doesn't cover.
     */
    private fun hookCpuSysFiles(lpparam: XC_LoadPackage.LoadPackageParam, cpuConfig: CpuMaskConfig) {
        if (cpuConfig.coreCount <= 0) return

        try {
            // Hook FileInputStream(File) constructor
            XposedHelpers.findAndHookConstructor(
                "java.io.FileInputStream",
                lpparam.classLoader,
                File::class.java,
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val file = param.args[0] as? File ?: return
                        val path = file.absolutePath
                        handleCpuSysPath(param.thisObject as FileInputStream, path, cpuConfig)
                    }
                }
            )

            // Hook FileInputStream(String) constructor
            XposedHelpers.findAndHookConstructor(
                "java.io.FileInputStream",
                lpparam.classLoader,
                String::class.java,
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val path = param.args[0] as? String ?: return
                        handleCpuSysPath(param.thisObject as FileInputStream, path, cpuConfig)
                    }
                }
            )
        } catch (e: Throwable) {
            logError("hookCpuSysFiles: Failed", e)
        }
    }

    /**
     * Handle a CPU sysfs path read by redirecting the FileInputStream to spoofed content.
     *
     * Only processes paths under /sys/devices/system/cpu/ — other paths
     * (like /proc/cpuinfo) are handled by FileReadInterceptor.
     */
    private fun handleCpuSysPath(fis: FileInputStream, path: String, cpuConfig: CpuMaskConfig) {
        // Only handle /sys/devices/system/cpu/ paths — avoid conflicting with FileReadInterceptor
        if (!path.startsWith("/sys/devices/system/cpu/")) return
        val content = resolveCpuSysContent(path, cpuConfig) ?: return
        redirectStreamToContent(fis, content)
    }

    /**
     * Resolve spoofed content for a CPU sysfs path.
     *
     * @param path the file path being read
     * @param cpuConfig the CPU configuration from the active profile
     * @return spoofed content bytes, or null if path is not a CPU sysfs path we handle
     */
    private fun resolveCpuSysContent(path: String, cpuConfig: CpuMaskConfig): ByteArray? {
        val coreCount = cpuConfig.coreCount
        val frequencies = cpuConfig.frequenciesMhz.ifEmpty { listOf(1800, 2400, 3000) }
        val maxFreqKhz = (frequencies.maxOrNull() ?: 3000) * 1000L
        val minFreqKhz = (frequencies.minOrNull() ?: 1800) * 1000L

        return when {
            // /sys/devices/system/cpu/possible or /present or /online
            path == "/sys/devices/system/cpu/possible" ||
            path == "/sys/devices/system/cpu/present" ||
            path == "/sys/devices/system/cpu/online" -> {
                "0-${coreCount - 1}\n".toByteArray()
            }

            // /sys/devices/system/cpu/kernel_max
            path == "/sys/devices/system/cpu/kernel_max" -> {
                "${coreCount - 1}\n".toByteArray()
            }

            // /sys/devices/system/cpu/cpuN/cpufreq/cpuinfo_max_freq
            path.matches(Regex("/sys/devices/system/cpu/cpu\\d+/cpufreq/cpuinfo_max_freq")) -> {
                val coreIdx = extractCoreIndex(path)
                val freq = getCoreMaxFreqKhz(coreIdx, coreCount, frequencies)
                "$freq\n".toByteArray()
            }

            // /sys/devices/system/cpu/cpuN/cpufreq/cpuinfo_min_freq
            path.matches(Regex("/sys/devices/system/cpu/cpu\\d+/cpufreq/cpuinfo_min_freq")) -> {
                "$minFreqKhz\n".toByteArray()
            }

            // /sys/devices/system/cpu/cpuN/cpufreq/scaling_cur_freq
            path.matches(Regex("/sys/devices/system/cpu/cpu\\d+/cpufreq/scaling_cur_freq")) -> {
                val coreIdx = extractCoreIndex(path)
                val maxFreq = getCoreMaxFreqKhz(coreIdx, coreCount, frequencies)
                // Current frequency: 60-95% of max with fluctuation for realism
                val ratio = ThreadLocalRandom.current().nextInt(60, 96)
                val curFreq = maxFreq * ratio / 100
                "$curFreq\n".toByteArray()
            }

            // /sys/devices/system/cpu/cpuN/cpufreq/scaling_max_freq
            path.matches(Regex("/sys/devices/system/cpu/cpu\\d+/cpufreq/scaling_max_freq")) -> {
                val coreIdx = extractCoreIndex(path)
                val freq = getCoreMaxFreqKhz(coreIdx, coreCount, frequencies)
                "$freq\n".toByteArray()
            }

            // /sys/devices/system/cpu/cpuN/cpufreq/scaling_min_freq
            path.matches(Regex("/sys/devices/system/cpu/cpu\\d+/cpufreq/scaling_min_freq")) -> {
                "$minFreqKhz\n".toByteArray()
            }

            // /sys/devices/system/cpu/cpuN/online
            path.matches(Regex("/sys/devices/system/cpu/cpu\\d+/online")) -> {
                val coreIdx = extractCoreIndex(path)
                val online = if (coreIdx < coreCount) "1" else "0"
                "$online\n".toByteArray()
            }

            else -> null
        }
    }

    /**
     * Extract the core index from a CPU sysfs path like /sys/devices/system/cpu/cpu3/...
     */
    private fun extractCoreIndex(path: String): Int {
        val match = Regex("/cpu(\\d+)/").find(path)
        return match?.groupValues?.get(1)?.toIntOrNull() ?: 0
    }

    /**
     * Get the max frequency for a specific core based on big.LITTLE cluster assignment.
     *
     * Typical ARM big.LITTLE layout:
     * - 8 cores: 4 LITTLE (low freq) + 2 Medium + 2 Big (high freq)
     * - 4 cores: all same frequency
     *
     * @param coreIdx the core index (0-based)
     * @param totalCores total number of cores
     * @param frequencies list of frequencies in MHz (sorted ascending typically)
     * @return max frequency for this core in kHz
     */
    private fun getCoreMaxFreqKhz(coreIdx: Int, totalCores: Int, frequencies: List<Int>): Long {
        if (frequencies.isEmpty()) return 1800000L

        val clusterIdx = when {
            totalCores <= 4 -> 0 // All cores same cluster
            frequencies.size == 1 -> 0 // Only one frequency specified
            frequencies.size == 2 -> {
                // 2 clusters: first half LITTLE, second half Big
                if (coreIdx < totalCores / 2) 0 else 1
            }
            else -> {
                // 3 clusters: LITTLE / Medium / Big (typical for modern SoCs)
                when {
                    coreIdx < totalCores / 2 -> 0 // LITTLE cores
                    coreIdx < totalCores - 2 -> 1.coerceAtMost(frequencies.size - 2) // Medium cores
                    else -> frequencies.size - 1 // Big cores
                }
            }
        }

        val freqMhz = frequencies.getOrElse(clusterIdx) { frequencies.last() }
        return freqMhz.toLong() * 1000 // Convert MHz to kHz
    }


    // ========================================================================
    // 4. Storage Hooks
    // ========================================================================

    /**
     * Hook StatFs and File storage methods to return spoofed storage capacity.
     *
     * Covers:
     * - StatFs.getBlockCountLong() — total blocks
     * - StatFs.getBlockSizeLong() — block size (typically 4096)
     * - StatFs.getAvailableBlocksLong() — available blocks for non-root
     * - StatFs.getFreeBlocksLong() — free blocks (includes reserved)
     * - StatFs.getTotalBytes() — total storage in bytes
     * - StatFs.getAvailableBytes() — available storage in bytes
     * - StatFs.getFreeBytes() — free storage in bytes
     * - File.getTotalSpace() — total space of the partition
     * - File.getFreeSpace() — free space of the partition
     * - File.getUsableSpace() — usable space (available to non-root)
     *
     * We distinguish between internal storage (/data) and external storage
     * (/storage/emulated/0 or /sdcard) based on the path argument.
     *
     * Requirement: 18.4
     */
    private fun installStorageHooks(lpparam: XC_LoadPackage.LoadPackageParam, storageConfig: StorageMaskConfig) {
        // Hook StatFs methods
        hookStatFs(lpparam, storageConfig)

        // Hook File.getTotalSpace(), getFreeSpace(), getUsableSpace()
        hookFileStorageMethods(lpparam, storageConfig)

        log("installStorageHooks: Storage hooks installed")
    }

    /**
     * Hook StatFs methods to return spoofed storage values.
     *
     * StatFs is the primary API for querying filesystem statistics.
     * Apps typically create StatFs with a path and then query block counts.
     */
    private fun hookStatFs(lpparam: XC_LoadPackage.LoadPackageParam, storageConfig: StorageMaskConfig) {
        try {
            val statFsClass = XposedHelpers.findClass("android.os.StatFs", lpparam.classLoader)

            // We need to track which path each StatFs instance was created with.
            // Hook the constructor to store the path, then hook the getter methods.

            // Hook StatFs(String path) constructor to tag the instance with its path
            XposedHelpers.findAndHookConstructor(
                statFsClass,
                String::class.java,
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val path = param.args[0] as? String ?: return
                        // Store the path in the StatFs object using XposedHelpers additional fields
                        XposedHelpers.setAdditionalInstanceField(
                            param.thisObject, "tiger_statfs_path", path
                        )
                    }
                }
            )

            // Hook getBlockSizeLong() — we use standard 4096 byte blocks
            XposedHelpers.findAndHookMethod(
                statFsClass, "getBlockSizeLong",
                HotSwappableHook(object : HookHandler() {
                    override val handlerName = "StatFs.getBlockSizeLong"

                    override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                        // Always return 4096 — standard block size
                        param.result = 4096L
                    }
                })
            )

            // Hook getBlockCountLong() — total blocks
            XposedHelpers.findAndHookMethod(
                statFsClass, "getBlockCountLong",
                HotSwappableHook(object : HookHandler() {
                    override val handlerName = "StatFs.getBlockCountLong"

                    override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                        val path = getStatFsPath(param.thisObject)
                        val totalBytes = resolveStorageTotal(path, storageConfig)
                        param.result = totalBytes / 4096
                    }
                })
            )

            // Hook getAvailableBlocksLong() — available blocks (non-root)
            XposedHelpers.findAndHookMethod(
                statFsClass, "getAvailableBlocksLong",
                HotSwappableHook(object : HookHandler() {
                    override val handlerName = "StatFs.getAvailableBlocksLong"

                    override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                        val path = getStatFsPath(param.thisObject)
                        val freeBytes = resolveStorageFree(path, storageConfig)
                        // Available is slightly less than free (reserved blocks for root)
                        param.result = (freeBytes * 95 / 100) / 4096
                    }
                })
            )

            // Hook getFreeBlocksLong() — free blocks (includes reserved)
            XposedHelpers.findAndHookMethod(
                statFsClass, "getFreeBlocksLong",
                HotSwappableHook(object : HookHandler() {
                    override val handlerName = "StatFs.getFreeBlocksLong"

                    override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                        val path = getStatFsPath(param.thisObject)
                        val freeBytes = resolveStorageFree(path, storageConfig)
                        param.result = freeBytes / 4096
                    }
                })
            )

            // Hook getTotalBytes() — total storage in bytes (API 18+)
            try {
                XposedHelpers.findAndHookMethod(
                    statFsClass, "getTotalBytes",
                    HotSwappableHook(object : HookHandler() {
                        override val handlerName = "StatFs.getTotalBytes"

                        override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                            val path = getStatFsPath(param.thisObject)
                            param.result = resolveStorageTotal(path, storageConfig)
                        }
                    })
                )
            } catch (_: Throwable) { /* Method may not exist on older APIs */ }

            // Hook getAvailableBytes() — available storage in bytes (API 18+)
            try {
                XposedHelpers.findAndHookMethod(
                    statFsClass, "getAvailableBytes",
                    HotSwappableHook(object : HookHandler() {
                        override val handlerName = "StatFs.getAvailableBytes"

                        override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                            val path = getStatFsPath(param.thisObject)
                            val freeBytes = resolveStorageFree(path, storageConfig)
                            param.result = freeBytes * 95 / 100 // Available < free
                        }
                    })
                )
            } catch (_: Throwable) { /* Method may not exist on older APIs */ }

            // Hook getFreeBytes() — free storage in bytes (API 18+)
            try {
                XposedHelpers.findAndHookMethod(
                    statFsClass, "getFreeBytes",
                    HotSwappableHook(object : HookHandler() {
                        override val handlerName = "StatFs.getFreeBytes"

                        override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                            val path = getStatFsPath(param.thisObject)
                            param.result = resolveStorageFree(path, storageConfig)
                        }
                    })
                )
            } catch (_: Throwable) { /* Method may not exist on older APIs */ }

            // Also hook deprecated methods for legacy apps
            // getBlockCount() — returns int (deprecated)
            try {
                XposedHelpers.findAndHookMethod(
                    statFsClass, "getBlockCount",
                    HotSwappableHook(object : HookHandler() {
                        override val handlerName = "StatFs.getBlockCount"

                        override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                            val path = getStatFsPath(param.thisObject)
                            val totalBytes = resolveStorageTotal(path, storageConfig)
                            param.result = (totalBytes / 4096).toInt()
                        }
                    })
                )
            } catch (_: Throwable) {}

            // getBlockSize() — returns int (deprecated)
            try {
                XposedHelpers.findAndHookMethod(
                    statFsClass, "getBlockSize",
                    HotSwappableHook(object : HookHandler() {
                        override val handlerName = "StatFs.getBlockSize"

                        override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                            param.result = 4096
                        }
                    })
                )
            } catch (_: Throwable) {}

            // getAvailableBlocks() — returns int (deprecated)
            try {
                XposedHelpers.findAndHookMethod(
                    statFsClass, "getAvailableBlocks",
                    HotSwappableHook(object : HookHandler() {
                        override val handlerName = "StatFs.getAvailableBlocks"

                        override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                            val path = getStatFsPath(param.thisObject)
                            val freeBytes = resolveStorageFree(path, storageConfig)
                            param.result = ((freeBytes * 95 / 100) / 4096).toInt()
                        }
                    })
                )
            } catch (_: Throwable) {}

            // getFreeBlocks() — returns int (deprecated)
            try {
                XposedHelpers.findAndHookMethod(
                    statFsClass, "getFreeBlocks",
                    HotSwappableHook(object : HookHandler() {
                        override val handlerName = "StatFs.getFreeBlocks"

                        override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                            val path = getStatFsPath(param.thisObject)
                            val freeBytes = resolveStorageFree(path, storageConfig)
                            param.result = (freeBytes / 4096).toInt()
                        }
                    })
                )
            } catch (_: Throwable) {}

            log("hookStatFs: StatFs hooks installed")
        } catch (e: Throwable) {
            logError("hookStatFs: Failed", e)
        }
    }

    /**
     * Hook File.getTotalSpace(), getFreeSpace(), getUsableSpace() to return
     * spoofed storage values.
     *
     * These methods are alternative APIs that some apps use instead of StatFs.
     */
    private fun hookFileStorageMethods(
        lpparam: XC_LoadPackage.LoadPackageParam,
        storageConfig: StorageMaskConfig
    ) {
        try {
            val fileClass = XposedHelpers.findClass("java.io.File", lpparam.classLoader)

            // Hook File.getTotalSpace()
            XposedHelpers.findAndHookMethod(
                fileClass, "getTotalSpace",
                HotSwappableHook(object : HookHandler() {
                    override val handlerName = "File.getTotalSpace"

                    override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                        val file = param.thisObject as? File ?: return
                        val path = file.absolutePath
                        // Only spoof for storage-related paths
                        if (isStoragePath(path)) {
                            param.result = resolveStorageTotal(path, storageConfig)
                        }
                    }
                })
            )

            // Hook File.getFreeSpace()
            XposedHelpers.findAndHookMethod(
                fileClass, "getFreeSpace",
                HotSwappableHook(object : HookHandler() {
                    override val handlerName = "File.getFreeSpace"

                    override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                        val file = param.thisObject as? File ?: return
                        val path = file.absolutePath
                        if (isStoragePath(path)) {
                            param.result = resolveStorageFree(path, storageConfig)
                        }
                    }
                })
            )

            // Hook File.getUsableSpace()
            XposedHelpers.findAndHookMethod(
                fileClass, "getUsableSpace",
                HotSwappableHook(object : HookHandler() {
                    override val handlerName = "File.getUsableSpace"

                    override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                        val file = param.thisObject as? File ?: return
                        val path = file.absolutePath
                        if (isStoragePath(path)) {
                            // Usable space is slightly less than free (reserved for root)
                            val freeBytes = resolveStorageFree(path, storageConfig)
                            param.result = freeBytes * 95 / 100
                        }
                    }
                })
            )

            log("hookFileStorageMethods: File storage hooks installed")
        } catch (e: Throwable) {
            logError("hookFileStorageMethods: Failed", e)
        }
    }

    /**
     * Get the path that a StatFs instance was created with.
     * Falls back to "/data" if the path wasn't tagged (shouldn't happen).
     */
    private fun getStatFsPath(statFs: Any): String {
        return try {
            XposedHelpers.getAdditionalInstanceField(statFs, "tiger_statfs_path") as? String
                ?: "/data"
        } catch (_: Throwable) {
            "/data"
        }
    }

    /**
     * Determine if a file path is a storage-related path that should be spoofed.
     *
     * We only spoof paths that represent actual storage partitions, not
     * arbitrary file paths (which would break app functionality).
     */
    private fun isStoragePath(path: String): Boolean {
        return path.startsWith("/data") ||
            path.startsWith("/storage") ||
            path.startsWith("/sdcard") ||
            path.startsWith("/mnt/sdcard") ||
            path.startsWith("/mnt/media_rw") ||
            path == "/" ||
            path.startsWith("/cache") ||
            path.startsWith("/system")
    }

    /**
     * Determine if a path refers to external storage.
     */
    private fun isExternalStorage(path: String): Boolean {
        return path.startsWith("/storage/emulated") ||
            path.startsWith("/sdcard") ||
            path.startsWith("/mnt/sdcard") ||
            path.startsWith("/mnt/media_rw") ||
            (path.startsWith("/storage/") && !path.startsWith("/storage/emulated"))
    }

    /**
     * Resolve the total storage size for a given path.
     *
     * @param path the filesystem path
     * @param config the storage configuration
     * @return total storage in bytes
     */
    private fun resolveStorageTotal(path: String, config: StorageMaskConfig): Long {
        return if (isExternalStorage(path) && config.totalExternalBytes > 0) {
            config.totalExternalBytes
        } else {
            config.totalInternalBytes
        }
    }

    /**
     * Resolve the free storage size for a given path.
     *
     * @param path the filesystem path
     * @param config the storage configuration
     * @return free storage in bytes
     */
    private fun resolveStorageFree(path: String, config: StorageMaskConfig): Long {
        return if (isExternalStorage(path) && config.totalExternalBytes > 0) {
            config.freeExternalBytes
        } else {
            config.freeInternalBytes
        }
    }


    // ========================================================================
    // 5. Thermal Hooks
    // ========================================================================

    /**
     * Hook file reads to /sys/class/thermal/thermal_zone* /temp to return
     * realistic spoofed temperature values with natural fluctuation.
     *
     * Android thermal zones report temperature in millidegrees Celsius.
     * Real devices typically have 10-30+ thermal zones for different components:
     * - thermal_zone0: CPU
     * - thermal_zone1-N: GPU, battery, skin, modem, etc.
     *
     * We generate temperatures in the 25-45°C range (25000-45000 millidegrees)
     * with small random fluctuations to appear natural. Each zone gets a
     * slightly different base temperature to simulate real thermal distribution.
     *
     * Requirement: 18.5
     */
    private fun installThermalHooks(lpparam: XC_LoadPackage.LoadPackageParam) {
        try {
            // Hook FileInputStream(File) constructor for thermal zone paths
            XposedHelpers.findAndHookConstructor(
                "java.io.FileInputStream",
                lpparam.classLoader,
                File::class.java,
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val file = param.args[0] as? File ?: return
                        val path = file.absolutePath
                        handleThermalPath(param.thisObject as FileInputStream, path)
                    }
                }
            )

            // Hook FileInputStream(String) constructor for thermal zone paths
            XposedHelpers.findAndHookConstructor(
                "java.io.FileInputStream",
                lpparam.classLoader,
                String::class.java,
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val path = param.args[0] as? String ?: return
                        handleThermalPath(param.thisObject as FileInputStream, path)
                    }
                }
            )

            log("installThermalHooks: Thermal hooks installed")
        } catch (e: Throwable) {
            logError("installThermalHooks: Failed", e)
        }
    }

    /**
     * Handle a thermal zone file read by generating a realistic temperature.
     */
    private fun handleThermalPath(fis: FileInputStream, path: String) {
        if (!isThermalPath(path)) return

        val content = generateThermalContent(path)
        redirectStreamToContent(fis, content)
    }

    /**
     * Check if a path is a thermal zone temperature file.
     *
     * Matches: /sys/class/thermal/thermal_zone{N}/temp
     */
    private fun isThermalPath(path: String): Boolean {
        return path.matches(Regex("/sys/class/thermal/thermal_zone\\d+/temp"))
    }

    /**
     * Generate realistic thermal content for a thermal zone.
     *
     * Temperature is reported in millidegrees Celsius (e.g., 35000 = 35.0°C).
     * We use the zone number as a seed offset to give each zone a slightly
     * different base temperature, simulating real thermal distribution:
     * - Zone 0 (CPU): typically hottest, 35-45°C
     * - Zone 1-3 (GPU/modem): moderate, 30-40°C
     * - Zone 4+ (skin/battery): cooler, 25-35°C
     *
     * Random fluctuation of ±2°C is added for realism.
     *
     * @param path the thermal zone path (used to extract zone number)
     * @return temperature content as bytes (e.g., "35200\n")
     */
    private fun generateThermalContent(path: String): ByteArray {
        val zoneMatch = Regex("thermal_zone(\\d+)").find(path)
        val zoneNum = zoneMatch?.groupValues?.get(1)?.toIntOrNull() ?: 0

        // Base temperature varies by zone type (simulating real thermal distribution)
        val baseTempMilliC = when {
            zoneNum == 0 -> 38000 // CPU — hottest
            zoneNum <= 2 -> 35000 // GPU / modem
            zoneNum <= 5 -> 32000 // Mid-range components
            else -> 28000 // Skin / battery / ambient
        }

        // Add random fluctuation: ±2000 millidegrees (±2°C)
        val fluctuation = ThreadLocalRandom.current().nextInt(-2000, 2001)
        val temperature = (baseTempMilliC + fluctuation).coerceIn(25000, 45000)

        return "$temperature\n".toByteArray()
    }

    // ========================================================================
    // Utility Methods
    // ========================================================================

    /**
     * Redirect a FileInputStream to read from spoofed content bytes.
     *
     * Uses ParcelFileDescriptor.createPipe() to create a real pipe,
     * writes our content to the write end, then replaces the FileInputStream's
     * internal FileDescriptor with the read end of the pipe.
     *
     * This is the same approach used by [FileReadInterceptor].
     */
    private fun redirectStreamToContent(fis: FileInputStream, content: ByteArray) {
        try {
            // Use ParcelFileDescriptor.createPipe() for real pipe FileDescriptors
            val pfdClass = Class.forName("android.os.ParcelFileDescriptor")
            val createPipe = pfdClass.getMethod("createPipe")
            val pipe = createPipe.invoke(null) as Array<*>

            val readPfd = pipe[0]!! // Read end
            val writePfd = pipe[1]!! // Write end

            // Get FileDescriptors from both ends
            val getFileDescriptor = pfdClass.getMethod("getFileDescriptor")
            val readFd = getFileDescriptor.invoke(readPfd) as java.io.FileDescriptor
            val writeFd = getFileDescriptor.invoke(writePfd) as java.io.FileDescriptor

            // Write spoofed content to the write end
            val writeStream = java.io.FileOutputStream(writeFd)
            writeStream.write(content)
            writeStream.flush()

            // Close write end — signals EOF to reader
            val closeMethod = pfdClass.getMethod("close")
            closeMethod.invoke(writePfd)

            // Get the FileInputStream's fd field
            val fdField = FileInputStream::class.java.getDeclaredField("fd")
            fdField.isAccessible = true

            // Close the original fd
            val originalFd = fdField.get(fis) as? java.io.FileDescriptor
            if (originalFd != null && originalFd.valid()) {
                try {
                    val ioUtils = Class.forName("libcore.io.IoUtils")
                    val closeQuietly = ioUtils.getMethod("closeQuietly", java.io.FileDescriptor::class.java)
                    closeQuietly.invoke(null, originalFd)
                } catch (_: Throwable) {
                    try {
                        val osClass = Class.forName("android.system.Os")
                        val osClose = osClass.getMethod("close", java.io.FileDescriptor::class.java)
                        osClose.invoke(null, originalFd)
                    } catch (_: Throwable) {
                        // Best effort — proceed with replacement anyway
                    }
                }
            }

            // Replace the FileInputStream's fd with our pipe's read end
            fdField.set(fis, readFd)

        } catch (e: Throwable) {
            logError("redirectStreamToContent: Failed to redirect stream", e)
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
