package com.tiger.xposed.util

import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage
import com.tiger.xposed.bridge.ConfigBridge
import java.io.File
import java.io.FileDescriptor
import java.io.FileInputStream
import java.lang.reflect.Field

/**
 * Intercepts Java-level file reads to sensitive proc/sys paths and returns
 * spoofed content based on the active profile configuration.
 *
 * This complements [com.tiger.xposed.bridge.NativeHookBridge] which handles
 * native-level (libc open/read/openat) interception. Some apps use Java's
 * [FileInputStream] to read these files, so we need both layers.
 *
 * ## Intercepted Paths
 *
 * | Path | Action |
 * |------|--------|
 * | `/proc/self/maps` | Read real content, filter xposed/magisk/tiger lines |
 * | `/proc/self/smaps` | Read real content, filter xposed/magisk/tiger lines |
 * | `/sys/class/net/wlan0/address` | Return spoofed WiFi MAC |
 * | `/sys/class/net/eth0/address` | Return spoofed Ethernet MAC |
 * | `/proc/meminfo` | Return spoofed memory info |
 * | `/proc/cpuinfo` | Return spoofed CPU info |
 *
 * ## Implementation Strategy
 *
 * Hooks the `FileInputStream(File)` and `FileInputStream(String)` constructors.
 * When a target path is detected, we replace the underlying FileDescriptor with
 * one pointing to a pipe containing our spoofed content. This way, subsequent
 * read() calls on the stream naturally return our data without needing to hook
 * every read method variant.
 *
 * ## Thread Safety
 *
 * All config reads are from immutable data classes. The pipe creation is
 * per-invocation (no shared mutable state). Thread-safe by construction.
 *
 * @see NativeHookBridge for native-level complementary filtering
 *
 * Requirements: 2.8, 14.3, 18.2, 18.3
 */
object FileReadInterceptor {

    private const val TAG = "Tiger.FileReadInterceptor"

    // Paths we intercept
    private const val PROC_SELF_MAPS = "/proc/self/maps"
    private const val PROC_SELF_SMAPS = "/proc/self/smaps"
    private const val SYS_NET_WLAN0_ADDRESS = "/sys/class/net/wlan0/address"
    private const val SYS_NET_ETH0_ADDRESS = "/sys/class/net/eth0/address"
    private const val PROC_MEMINFO = "/proc/meminfo"
    private const val PROC_CPUINFO = "/proc/cpuinfo"

    // Keywords to filter from /proc/self/maps and /proc/self/smaps
    private val MAPS_FILTER_KEYWORDS = listOf(
        "xposed",
        "magisk",
        "lsposed",
        "lspd",
        "kernelsu",
        "apatch",
        "tiger",
        "edxposed",
        "riru",
        "zygisk",
        "shamiko",
        "libmemtrack_real",
    )

    /** Cached reference to FileInputStream.fd field for pipe redirection */
    private var fdField: Field? = null

    /** Config reference — set during install() */
    @Volatile
    private var config: ConfigBridge.ConfigPayload? = null

    // ========================================================================
    // Public API
    // ========================================================================

    /**
     * Install FileInputStream constructor hooks for proc/sys file interception.
     *
     * @param lpparam the loaded package parameters
     * @param profileConfig the active profile configuration
     */
    fun install(lpparam: XC_LoadPackage.LoadPackageParam, profileConfig: ConfigBridge.ConfigPayload) {
        config = profileConfig

        // Cache the FileInputStream.fd field for later use
        try {
            fdField = FileInputStream::class.java.getDeclaredField("fd").apply {
                isAccessible = true
            }
        } catch (e: Throwable) {
            logError("Failed to access FileInputStream.fd field", e)
            return
        }

        // Hook FileInputStream(File) constructor
        hookFileInputStreamFile(lpparam)

        // Hook FileInputStream(String) constructor
        hookFileInputStreamString(lpparam)

        log("FileReadInterceptor installed for ${lpparam.packageName}")
    }

    // ========================================================================
    // Hook Installation
    // ========================================================================

    /**
     * Hook `FileInputStream(File file)` constructor.
     * Intercepts when target app creates a FileInputStream with a File object
     * pointing to one of our monitored paths.
     */
    private fun hookFileInputStreamFile(lpparam: XC_LoadPackage.LoadPackageParam) {
        try {
            XposedHelpers.findAndHookConstructor(
                "java.io.FileInputStream",
                lpparam.classLoader,
                File::class.java,
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val file = param.args[0] as? File ?: return
                        val path = file.absolutePath
                        handleInterceptedPath(param.thisObject as FileInputStream, path)
                    }
                }
            )
        } catch (e: Throwable) {
            logError("Failed to hook FileInputStream(File)", e)
        }
    }

    /**
     * Hook `FileInputStream(String name)` constructor.
     * Intercepts when target app creates a FileInputStream with a path string.
     */
    private fun hookFileInputStreamString(lpparam: XC_LoadPackage.LoadPackageParam) {
        try {
            XposedHelpers.findAndHookConstructor(
                "java.io.FileInputStream",
                lpparam.classLoader,
                String::class.java,
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val path = param.args[0] as? String ?: return
                        handleInterceptedPath(param.thisObject as FileInputStream, path)
                    }
                }
            )
        } catch (e: Throwable) {
            logError("Failed to hook FileInputStream(String)", e)
        }
    }

    // ========================================================================
    // Path Interception Logic
    // ========================================================================

    /**
     * Check if the opened path is one we need to intercept, and if so,
     * redirect the FileInputStream to read from our spoofed content.
     *
     * @param fis the FileInputStream instance being constructed
     * @param path the file path being opened
     */
    private fun handleInterceptedPath(fis: FileInputStream, path: String) {
        val spoofedContent = when {
            path == PROC_SELF_MAPS || path == PROC_SELF_SMAPS -> {
                generateFilteredMaps(path)
            }
            path == SYS_NET_WLAN0_ADDRESS -> {
                generateSpoofedMac(isWlan = true)
            }
            path == SYS_NET_ETH0_ADDRESS -> {
                generateSpoofedMac(isWlan = false)
            }
            path.startsWith("/sys/class/net/") && path.endsWith("/address") -> {
                // Catch any other network interface address reads
                generateSpoofedMac(isWlan = path.contains("wlan"))
            }
            path == PROC_MEMINFO -> {
                generateSpoofedMeminfo()
            }
            path == PROC_CPUINFO -> {
                generateSpoofedCpuinfo()
            }
            else -> null
        } ?: return

        // Redirect the FileInputStream to read from our spoofed content
        redirectToSpoofedContent(fis, spoofedContent)
    }

    /**
     * Redirect a FileInputStream to read from spoofed content by replacing
     * its underlying FileDescriptor with a pipe containing our data.
     *
     * We use a PipedInputStream/PipedOutputStream pair: write our spoofed
     * content to the output side, then swap the FileInputStream's internal
     * fd field to point to the pipe's input side.
     *
     * Since Android's FileInputStream ultimately reads from the fd, and we
     * can't easily create a FileDescriptor from a pipe in pure Java, we use
     * a different approach: close the original fd and replace the stream's
     * internal state with a wrapper that returns our content.
     *
     * Actually, the cleanest approach for Xposed is to use reflection to
     * replace the FileInputStream's internal `in` (InputStream) or use
     * ParcelFileDescriptor.createPipe() which gives us real FileDescriptors.
     */
    private fun redirectToSpoofedContent(fis: FileInputStream, content: ByteArray) {
        try {
            // Use ParcelFileDescriptor.createPipe() to get a real pipe with FileDescriptors
            val pfdClass = Class.forName("android.os.ParcelFileDescriptor")
            val createPipe = pfdClass.getMethod("createPipe")
            val pipe = createPipe.invoke(null) as Array<*>

            val readPfd = pipe[0]!! // ParcelFileDescriptor for reading
            val writePfd = pipe[1]!! // ParcelFileDescriptor for writing

            // Get the FileDescriptor from the read side
            val getFileDescriptor = pfdClass.getMethod("getFileDescriptor")
            val readFd = getFileDescriptor.invoke(readPfd) as FileDescriptor

            // Write our spoofed content to the write side
            val getWriteFd = pfdClass.getMethod("getFileDescriptor")
            val writeFd = getWriteFd.invoke(writePfd) as FileDescriptor
            val writeStream = java.io.FileOutputStream(writeFd)
            writeStream.write(content)
            writeStream.flush()

            // Close the write side — signals EOF to the reader
            val closeMethod = pfdClass.getMethod("close")
            closeMethod.invoke(writePfd)

            // Close the original fd in the FileInputStream
            val originalFd = fdField?.get(fis) as? FileDescriptor
            if (originalFd != null && originalFd.valid()) {
                try {
                    // Close via the stream's own close mechanism won't work here
                    // since we're in the constructor. Instead, close the fd directly.
                    val closeDescriptor = Class.forName("libcore.io.IoUtils")
                        .getMethod("closeQuietly", FileDescriptor::class.java)
                    closeDescriptor.invoke(null, originalFd)
                } catch (e: Throwable) {
                    // Fallback: try Os.close
                    try {
                        val osClass = Class.forName("android.system.Os")
                        val closeOsMethod = osClass.getMethod("close", FileDescriptor::class.java)
                        closeOsMethod.invoke(null, originalFd)
                    } catch (_: Throwable) {
                        // Last resort — just proceed with replacement
                    }
                }
            }

            // Replace the FileInputStream's fd with our pipe's read fd
            fdField?.set(fis, readFd)

        } catch (e: Throwable) {
            logError("redirectToSpoofedContent: Failed to redirect stream", e)
        }
    }

    // ========================================================================
    // Content Generators
    // ========================================================================

    /**
     * Read the real /proc/self/maps (or smaps) content and filter out lines
     * containing Xposed/Magisk/Tiger-related paths.
     *
     * This is the Java-level complement to NativeHookBridge's native filtering.
     * Some apps read maps via FileInputStream rather than direct syscalls.
     *
     * @param path either /proc/self/maps or /proc/self/smaps
     * @return filtered content as bytes
     */
    private fun generateFilteredMaps(path: String): ByteArray {
        return try {
            val realContent = File(path).readText()
            val filteredLines = realContent.lines().filter { line ->
                val lowerLine = line.lowercase()
                MAPS_FILTER_KEYWORDS.none { keyword -> lowerLine.contains(keyword) }
            }
            filteredLines.joinToString("\n").toByteArray(Charsets.UTF_8)
        } catch (e: Throwable) {
            logError("generateFilteredMaps: Failed to read/filter $path", e)
            // Return empty content rather than letting the original through
            ByteArray(0)
        }
    }

    /**
     * Generate spoofed MAC address content for `/sys/class/net/{iface}/address` files.
     *
     * The kernel file format is simply the MAC address followed by a newline:
     * `aa:bb:cc:dd:ee:ff\n`
     *
     * @param isWlan true for WiFi interface, false for Ethernet
     * @return MAC address bytes in kernel file format
     */
    private fun generateSpoofedMac(isWlan: Boolean): ByteArray? {
        val cfg = config?.device ?: return null
        val mac = if (isWlan) cfg.macWifi else cfg.macEth

        // If no MAC configured, use WiFi MAC as fallback for any interface
        val effectiveMac = mac.ifEmpty { cfg.macWifi }
        if (effectiveMac.isEmpty()) return null

        // Kernel format: lowercase MAC with newline
        return "${effectiveMac.lowercase()}\n".toByteArray(Charsets.UTF_8)
    }

    /**
     * Generate spoofed /proc/meminfo content matching the profile's memory config.
     *
     * The format mimics the real kernel output with key fields replaced:
     * - MemTotal: total RAM from profile
     * - MemFree: calculated from available
     * - MemAvailable: available RAM from profile
     * - Other fields are derived proportionally
     *
     * @return spoofed meminfo content as bytes
     */
    private fun generateSpoofedMeminfo(): ByteArray? {
        val memConfig = config?.memory ?: return null
        val totalKb = memConfig.totalRamBytes / 1024
        val availableKb = memConfig.availableRamBytes / 1024
        val freeKb = availableKb * 60 / 100 // Free is typically ~60% of available
        val buffersKb = totalKb * 2 / 100 // ~2% for buffers
        val cachedKb = availableKb - freeKb - buffersKb // Rest is cached
        val swapTotalKb = totalKb / 2 // Typical swap = half of RAM
        val swapFreeKb = swapTotalKb * 90 / 100 // 90% swap free is normal
        val activeKb = (totalKb - availableKb) * 70 / 100
        val inactiveKb = (totalKb - availableKb) * 30 / 100
        val shmemKb = totalKb * 1 / 100
        val slabKb = totalKb * 3 / 100
        val sreclaimableKb = slabKb * 60 / 100
        val sunreclaimKb = slabKb - sreclaimableKb
        val kernelStackKb = 16384L // Typical
        val pageTables = totalKb * 1 / 200
        val vmallocTotalKb = 262144L * 1024 // 256GB virtual
        val vmallocUsedKb = totalKb * 5 / 100

        val content = buildString {
            appendLine("MemTotal:       ${formatMemValue(totalKb)} kB")
            appendLine("MemFree:        ${formatMemValue(freeKb)} kB")
            appendLine("MemAvailable:   ${formatMemValue(availableKb)} kB")
            appendLine("Buffers:        ${formatMemValue(buffersKb)} kB")
            appendLine("Cached:         ${formatMemValue(cachedKb)} kB")
            appendLine("SwapCached:            0 kB")
            appendLine("Active:         ${formatMemValue(activeKb)} kB")
            appendLine("Inactive:       ${formatMemValue(inactiveKb)} kB")
            appendLine("Active(anon):   ${formatMemValue(activeKb * 60 / 100)} kB")
            appendLine("Inactive(anon): ${formatMemValue(inactiveKb * 40 / 100)} kB")
            appendLine("Active(file):   ${formatMemValue(activeKb * 40 / 100)} kB")
            appendLine("Inactive(file): ${formatMemValue(inactiveKb * 60 / 100)} kB")
            appendLine("Unevictable:           0 kB")
            appendLine("Mlocked:               0 kB")
            appendLine("SwapTotal:      ${formatMemValue(swapTotalKb)} kB")
            appendLine("SwapFree:       ${formatMemValue(swapFreeKb)} kB")
            appendLine("Dirty:              ${formatMemValue(totalKb / 500)} kB")
            appendLine("Writeback:             0 kB")
            appendLine("AnonPages:      ${formatMemValue((totalKb - availableKb) * 50 / 100)} kB")
            appendLine("Mapped:         ${formatMemValue(totalKb * 8 / 100)} kB")
            appendLine("Shmem:          ${formatMemValue(shmemKb)} kB")
            appendLine("KReclaimable:   ${formatMemValue(sreclaimableKb)} kB")
            appendLine("Slab:           ${formatMemValue(slabKb)} kB")
            appendLine("SReclaimable:   ${formatMemValue(sreclaimableKb)} kB")
            appendLine("SUnreclaim:     ${formatMemValue(sunreclaimKb)} kB")
            appendLine("KernelStack:    ${formatMemValue(kernelStackKb)} kB")
            appendLine("PageTables:     ${formatMemValue(pageTables)} kB")
            appendLine("NFS_Unstable:          0 kB")
            appendLine("Bounce:                0 kB")
            appendLine("WritebackTmp:          0 kB")
            appendLine("CommitLimit:    ${formatMemValue(swapTotalKb + totalKb / 2)} kB")
            appendLine("Committed_AS:   ${formatMemValue(totalKb * 80 / 100)} kB")
            appendLine("VmallocTotal:   ${formatMemValue(vmallocTotalKb)} kB")
            appendLine("VmallocUsed:    ${formatMemValue(vmallocUsedKb)} kB")
            appendLine("VmallocChunk:          0 kB")
            appendLine("CmaTotal:       ${formatMemValue(totalKb * 3 / 100)} kB")
            appendLine("CmaFree:        ${formatMemValue(totalKb * 2 / 100)} kB")
        }

        return content.toByteArray(Charsets.UTF_8)
    }

    /**
     * Generate spoofed /proc/cpuinfo content matching the profile's CPU config.
     *
     * Generates per-core entries with the configured model, frequency, and
     * architecture information. Mimics real ARM64 kernel output format.
     *
     * @return spoofed cpuinfo content as bytes
     */
    private fun generateSpoofedCpuinfo(): ByteArray? {
        val cpuConfig = config?.cpu ?: return null
        val deviceConfig = config?.device ?: return null

        val coreCount = cpuConfig.coreCount
        val model = cpuConfig.cpuModel.ifEmpty { "ARMv8 Processor rev 1 (v8l)" }
        val architecture = cpuConfig.architecture.ifEmpty { "arm64-v8a" }
        val frequencies = cpuConfig.frequenciesMhz.ifEmpty { listOf(1800, 2400, 3000) }

        // Determine hardware name from device config
        val hardware = deviceConfig.hardware.ifEmpty { "Qualcomm Technologies, Inc" }

        val content = buildString {
            for (core in 0 until coreCount) {
                // Assign frequency based on core cluster (big.LITTLE)
                val freqIdx = when {
                    coreCount <= 4 -> 0
                    core < coreCount / 2 -> 0 // LITTLE cores
                    core < coreCount - 2 -> frequencies.size.coerceAtMost(2) - 1 // Medium cores
                    else -> frequencies.size - 1 // Big cores
                }
                val bogoMips = (frequencies.getOrElse(freqIdx) { 1800 } * 2.0)

                appendLine("processor\t: $core")
                appendLine("BogoMIPS\t: ${"%.2f".format(bogoMips)}")
                appendLine("Features\t: fp asimd evtstrm aes pmull sha1 sha2 crc32 atomics fphp asimdhp cpuid asimdrdm jscvt fcma lrcpc dcpop sha3 sm3 sm4 asimddp sha512 sve asimdfhm dit uscat ilrcpc flagm ssbs paca pacg dcpodp svei8mm svebf16 i8mm bf16 dgh rng")
                appendLine("CPU implementer\t: 0x41")
                appendLine("CPU architecture: 8")
                appendLine("CPU variant\t: 0x1")
                appendLine("CPU part\t: 0xd46")
                appendLine("CPU revision\t: 1")
                appendLine()
            }

            appendLine("Hardware\t: $hardware")
            appendLine("Revision\t: 0000")
            appendLine("Serial\t\t: ${deviceConfig.serial.ifEmpty { "0000000000000000" }}")
        }

        return content.toByteArray(Charsets.UTF_8)
    }

    // ========================================================================
    // Utility
    // ========================================================================

    /**
     * Format a memory value with right-alignment (8 chars) to match kernel output.
     */
    private fun formatMemValue(kb: Long): String {
        return "%8d".format(kb)
    }

    private fun log(message: String) {
        XposedBridge.log("[$TAG] $message")
    }

    private fun logError(message: String, throwable: Throwable) {
        XposedBridge.log("[$TAG] ERROR: $message: ${throwable.message}")
    }
}
