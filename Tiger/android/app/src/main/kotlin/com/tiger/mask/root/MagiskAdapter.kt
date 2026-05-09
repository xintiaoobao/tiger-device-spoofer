package com.tiger.mask.root

import java.io.File

/**
 * Root framework adapter for Magisk.
 *
 * Communicates with magiskd via socket and manages Magisk modules.
 * Supports Zygisk, Shamiko, and denylist capabilities when available.
 */
class MagiskAdapter : RootFrameworkAdapter {

    companion object {
        private const val MAGISK_DATA_DIR = "/data/adb/magisk"
        private const val MAGISK_MODULES_DIR = "/data/adb/modules"
        private val SU_PATHS = listOf(
            "/data/adb/magisk/su",
            "/sbin/su",
            "/system/xbin/su",
            "/system/bin/su"
        )
    }

    override val frameworkType: FrameworkType = FrameworkType.MAGISK

    override val version: String
        get() = readMagiskVersion()

    override val capabilities: Set<Capability>
        get() = buildSet {
            add(Capability.MODULE_INSTALL)
            add(Capability.MODULE_UNINSTALL)
            add(Capability.SU_GRANT)
            add(Capability.DENYLIST)
            if (detectZygisk()) add(Capability.ZYGISK)
            if (detectShamiko()) add(Capability.SHAMIKO)
            if (detectOverlayFs()) add(Capability.OVERLAY_FS)
        }

    override suspend fun installModule(modulePath: String, verifyHash: String?): Result<Unit> {
        if (verifyHash != null) {
            val actualHash = HashUtils.computeSha256(File(modulePath))
            if (!actualHash.equals(verifyHash, ignoreCase = true)) {
                return Result.failure(
                    IntegrityException("Hash mismatch: expected=$verifyHash actual=$actualHash")
                )
            }
        }
        val output = executeCommand("magisk --install-module $modulePath")
        return output.fold(
            onSuccess = { cmdOutput ->
                if (cmdOutput.isSuccess) Result.success(Unit)
                else Result.failure(RuntimeException("Module install failed: ${cmdOutput.stderr}"))
            },
            onFailure = { Result.failure(it) }
        )
    }

    override suspend fun uninstallModule(moduleId: String): Result<Unit> {
        val modulePath = "$MAGISK_MODULES_DIR/$moduleId"
        // Magisk marks modules for removal by creating a "remove" file
        val output = executeCommand("touch $modulePath/remove")
        return output.fold(
            onSuccess = { cmdOutput ->
                if (cmdOutput.isSuccess) Result.success(Unit)
                else Result.failure(RuntimeException("Module uninstall failed: ${cmdOutput.stderr}"))
            },
            onFailure = { Result.failure(it) }
        )
    }

    override suspend fun listModules(): Result<List<ModuleInfo>> {
        return try {
            val modulesDir = File(MAGISK_MODULES_DIR)
            if (!modulesDir.exists()) return Result.success(emptyList())

            val modules = modulesDir.listFiles()
                ?.filter { it.isDirectory }
                ?.mapNotNull { dir -> parseModuleProp(dir) }
                ?: emptyList()

            Result.success(modules)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    override suspend fun executeCommand(command: String): Result<CommandOutput> {
        return try {
            val process = Runtime.getRuntime().exec(arrayOf("su", "-c", command))
            val stdout = process.inputStream.bufferedReader().readText()
            val stderr = process.errorStream.bufferedReader().readText()
            val exitCode = process.waitFor()
            Result.success(CommandOutput(exitCode, stdout, stderr))
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    override fun getSuBinaryPath(): String {
        for (path in SU_PATHS) {
            if (File(path).exists()) return path
        }
        return "/sbin/su"
    }

    // ========================================================================
    // Internal Helpers
    // ========================================================================

    private fun readMagiskVersion(): String {
        return try {
            val process = Runtime.getRuntime().exec(arrayOf("su", "-c", "magisk -V"))
            val output = process.inputStream.bufferedReader().readText().trim()
            process.waitFor()
            if (output.isNotEmpty()) output else "unknown"
        } catch (_: Exception) {
            "unknown"
        }
    }

    private fun detectZygisk(): Boolean {
        return File("/data/adb/magisk/zygisk").exists() ||
            File("$MAGISK_MODULES_DIR/zygisksu").exists()
    }

    private fun detectShamiko(): Boolean {
        return File("$MAGISK_MODULES_DIR/shamiko").exists()
    }

    private fun detectOverlayFs(): Boolean {
        return File("$MAGISK_MODULES_DIR/overlayfs").exists()
    }

    private fun parseModuleProp(moduleDir: File): ModuleInfo? {
        val propFile = File(moduleDir, "module.prop")
        if (!propFile.exists()) return null

        val props = mutableMapOf<String, String>()
        try {
            propFile.readLines().forEach { line ->
                val idx = line.indexOf('=')
                if (idx > 0) {
                    props[line.substring(0, idx).trim()] = line.substring(idx + 1).trim()
                }
            }
        } catch (_: Exception) {
            return null
        }

        val id = props["id"] ?: moduleDir.name
        return ModuleInfo(
            id = id,
            name = props["name"] ?: id,
            version = props["version"] ?: "unknown",
            author = props["author"] ?: "unknown",
            description = props["description"] ?: "",
            enabled = !File(moduleDir, "disable").exists(),
            needsReboot = File(moduleDir, "update").exists()
        )
    }
}
