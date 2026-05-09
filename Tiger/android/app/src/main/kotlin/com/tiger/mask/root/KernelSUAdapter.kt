package com.tiger.mask.root

import java.io.File

/**
 * Root framework adapter for KernelSU.
 *
 * Communicates with ksud and manages KSU modules.
 * Supports module installation via the KSU module API.
 */
class KernelSUAdapter : RootFrameworkAdapter {

    companion object {
        private const val KSU_DATA_DIR = "/data/adb/ksu"
        private const val KSU_MODULES_DIR = "/data/adb/modules"
        private val SU_PATHS = listOf(
            "/data/adb/ksu/bin/su",
            "/system/bin/su",
            "/system/xbin/su"
        )
    }

    override val frameworkType: FrameworkType = FrameworkType.KERNELSU

    override val version: String
        get() = readKsuVersion()

    override val capabilities: Set<Capability>
        get() = buildSet {
            add(Capability.MODULE_INSTALL)
            add(Capability.MODULE_UNINSTALL)
            add(Capability.SU_GRANT)
            add(Capability.OVERLAY_FS)
            if (detectZygisk()) add(Capability.ZYGISK)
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
        val output = executeCommand("ksud module install $modulePath")
        return output.fold(
            onSuccess = { cmdOutput ->
                if (cmdOutput.isSuccess) Result.success(Unit)
                else Result.failure(RuntimeException("Module install failed: ${cmdOutput.stderr}"))
            },
            onFailure = { Result.failure(it) }
        )
    }

    override suspend fun uninstallModule(moduleId: String): Result<Unit> {
        val output = executeCommand("ksud module uninstall $moduleId")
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
            val modulesDir = File(KSU_MODULES_DIR)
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
        return "/data/adb/ksu/bin/su"
    }

    // ========================================================================
    // Internal Helpers
    // ========================================================================

    private fun readKsuVersion(): String {
        return try {
            val process = Runtime.getRuntime().exec(arrayOf("su", "-c", "ksud --version"))
            val output = process.inputStream.bufferedReader().readText().trim()
            process.waitFor()
            if (output.isNotEmpty()) output else "unknown"
        } catch (_: Exception) {
            "unknown"
        }
    }

    private fun detectZygisk(): Boolean {
        return File("$KSU_MODULES_DIR/zygisksu").exists() ||
            File("$KSU_MODULES_DIR/zygisk").exists()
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
