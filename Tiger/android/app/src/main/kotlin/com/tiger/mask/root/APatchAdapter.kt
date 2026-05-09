package com.tiger.mask.root

import java.io.File

/**
 * Root framework adapter for APatch.
 *
 * Communicates with apd (APatch daemon) and manages APatch modules.
 * Supports OverlayFS for system partition modifications.
 */
class APatchAdapter : RootFrameworkAdapter {

    companion object {
        private const val APATCH_DATA_DIR = "/data/adb/apatch"
        private const val APATCH_MODULES_DIR = "/data/adb/modules"
        private val SU_PATHS = listOf(
            "/data/adb/ap/bin/su",
            "/system/bin/su",
            "/system/xbin/su"
        )
    }

    override val frameworkType: FrameworkType = FrameworkType.APATCH

    override val version: String
        get() = readAPatchVersion()

    override val capabilities: Set<Capability> = setOf(
        Capability.MODULE_INSTALL,
        Capability.MODULE_UNINSTALL,
        Capability.SU_GRANT,
        Capability.OVERLAY_FS
    )

    override suspend fun installModule(modulePath: String, verifyHash: String?): Result<Unit> {
        // Verify SHA-256 hash before installation
        if (verifyHash != null) {
            val actualHash = HashUtils.computeSha256(File(modulePath))
            if (!actualHash.equals(verifyHash, ignoreCase = true)) {
                return Result.failure(
                    IntegrityException("Hash mismatch: expected=$verifyHash actual=$actualHash")
                )
            }
        }
        // APatch module installation via apd
        return executeCommand("apd module install $modulePath").fold(
            onSuccess = { cmdOutput ->
                if (cmdOutput.isSuccess) Result.success(Unit)
                else Result.failure(RuntimeException("APatch module install failed: ${cmdOutput.stderr}"))
            },
            onFailure = { Result.failure(it) }
        )
    }

    override suspend fun uninstallModule(moduleId: String): Result<Unit> {
        return executeCommand("apd module uninstall $moduleId").fold(
            onSuccess = { cmdOutput ->
                if (cmdOutput.isSuccess) Result.success(Unit)
                else Result.failure(RuntimeException("APatch module uninstall failed: ${cmdOutput.stderr}"))
            },
            onFailure = { Result.failure(it) }
        )
    }

    override suspend fun listModules(): Result<List<ModuleInfo>> {
        return try {
            val modulesDir = File(APATCH_MODULES_DIR)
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
        return "/data/adb/ap/bin/su"
    }

    // ========================================================================
    // Internal Helpers
    // ========================================================================

    private fun readAPatchVersion(): String {
        return try {
            val process = Runtime.getRuntime().exec(arrayOf("su", "-c", "apd --version"))
            val output = process.inputStream.bufferedReader().readText().trim()
            process.waitFor()
            if (output.isNotEmpty()) output else "unknown"
        } catch (_: Exception) {
            "unknown"
        }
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
