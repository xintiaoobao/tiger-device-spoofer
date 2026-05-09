package com.tiger.mask.root

import java.io.File

/**
 * Root framework adapter for KernelPatch.
 *
 * Uses the kpatch CLI and KPM (KernelPatch Module) format for module management.
 * Supports kernel-level module loading via kpm_man API.
 *
 * KernelPatch-specific capabilities include KERNEL_MODULE for loading .kpm files
 * directly into the kernel, which is unique among the supported frameworks.
 */
class KernelPatchAdapter : RootFrameworkAdapter {

    companion object {
        private const val KPATCH_DATA_DIR = "/data/adb/kpatch"
        private const val KPM_MODULES_DIR = "/data/adb/kpmodules"
        private val SU_PATHS = listOf(
            "/data/adb/kpatch/su",
            "/system/bin/su",
            "/system/xbin/su"
        )
    }

    override val frameworkType: FrameworkType = FrameworkType.KERNELPATCH

    override val version: String
        get() = readKPatchVersion()

    override val capabilities: Set<Capability> = setOf(
        Capability.MODULE_INSTALL,
        Capability.MODULE_UNINSTALL,
        Capability.KERNEL_MODULE,
        Capability.SU_GRANT
    )

    override suspend fun installModule(modulePath: String, verifyHash: String?): Result<Unit> {
        // Verify SHA-256 hash before loading
        if (verifyHash != null) {
            val actualHash = HashUtils.computeSha256(File(modulePath))
            if (!actualHash.equals(verifyHash, ignoreCase = true)) {
                return Result.failure(
                    IntegrityException("Hash mismatch: expected=$verifyHash actual=$actualHash")
                )
            }
        }
        // Use kpatch module load command (kpm_man equivalent API)
        return executeCommand("kpatch module load $modulePath").fold(
            onSuccess = { cmdOutput ->
                if (cmdOutput.isSuccess) Result.success(Unit)
                else Result.failure(RuntimeException("KPM load failed: ${cmdOutput.stderr}"))
            },
            onFailure = { Result.failure(it) }
        )
    }

    override suspend fun uninstallModule(moduleId: String): Result<Unit> {
        return executeCommand("kpatch module unload $moduleId").fold(
            onSuccess = { cmdOutput ->
                if (cmdOutput.isSuccess) Result.success(Unit)
                else Result.failure(RuntimeException("KPM unload failed: ${cmdOutput.stderr}"))
            },
            onFailure = { Result.failure(it) }
        )
    }

    override suspend fun listModules(): Result<List<ModuleInfo>> {
        return executeCommand("kpatch module list").fold(
            onSuccess = { cmdOutput ->
                if (cmdOutput.isSuccess) {
                    val modules = parseKpmList(cmdOutput.stdout)
                    Result.success(modules)
                } else {
                    Result.success(emptyList())
                }
            },
            onFailure = { Result.failure(it) }
        )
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
        return "/system/bin/su"
    }

    // ========================================================================
    // Internal Helpers
    // ========================================================================

    private fun readKPatchVersion(): String {
        return try {
            val process = Runtime.getRuntime().exec(arrayOf("su", "-c", "kpatch version"))
            val output = process.inputStream.bufferedReader().readText().trim()
            process.waitFor()
            if (output.isNotEmpty()) output else "unknown"
        } catch (_: Exception) {
            "unknown"
        }
    }

    /**
     * Parse the output of `kpatch module list` into ModuleInfo objects.
     * Output format varies but typically one module per line.
     */
    private fun parseKpmList(output: String): List<ModuleInfo> {
        if (output.isBlank() || output.contains("no modules loaded")) {
            return emptyList()
        }

        return output.lines()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("(") }
            .map { line ->
                // KPM list format: "module_name [version]" or just "module_name"
                val parts = line.split(Regex("\\s+"), limit = 2)
                ModuleInfo(
                    id = parts[0],
                    name = parts[0],
                    version = parts.getOrNull(1)?.removeSurrounding("[", "]") ?: "unknown",
                    author = "unknown",
                    description = "",
                    enabled = true,
                    needsReboot = false
                )
            }
    }
}
