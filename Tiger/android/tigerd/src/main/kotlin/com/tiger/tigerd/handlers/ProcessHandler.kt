package com.tiger.tigerd.handlers

import com.tiger.tigerd.TigerdMain
import com.tiger.tigerd.proto.*
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * ProcessHandler — Manages lifecycle of child processes spawned by tigerd.
 *
 * Provides dedicated START/STOP/STATUS operations for long-running managed
 * processes like ipt2socks, replacing ad-hoc EXEC_SU usage. Each managed
 * process is tracked by a unique process_name identifier.
 *
 * Features:
 * - Start processes with specified binary, args, UID, working directory, and env
 * - Stop processes gracefully (SIGTERM) with fallback to SIGKILL
 * - Query process status including PID, uptime, and memory usage
 * - Track multiple concurrent managed processes
 *
 * Requirements: 13.4
 */
object ProcessHandler {

    private const val TAG = "ProcessHandler"

    /** Grace period for SIGTERM before escalating to SIGKILL */
    private const val SIGTERM_GRACE_MS = 2000L

    /** Tracked managed processes: process_name → ManagedProcess */
    private val managedProcesses = ConcurrentHashMap<String, ManagedProcess>()

    /**
     * Internal state for a managed process.
     */
    private data class ManagedProcess(
        val processName: String,
        val binaryPath: String,
        val process: Process,
        val pid: Int,
        val startTimeMs: Long
    )

    /**
     * Dispatch a ProcessCmdRequest to the appropriate action.
     */
    fun handle(request: ProcessCmdRequest): TigerdResponse {
        return when (request.action) {
            ProcessCmdRequest.Action.START -> startProcess(request)
            ProcessCmdRequest.Action.STOP -> stopProcess(request)
            ProcessCmdRequest.Action.STATUS -> getStatus(request)
            else -> TigerdMain.errorResponse("Unknown process action: ${request.action}")
        }
    }

    /**
     * Start a managed process.
     *
     * If a process with the same process_name is already running, it will be
     * stopped first before starting the new one.
     */
    private fun startProcess(request: ProcessCmdRequest): TigerdResponse {
        val processName = request.processName.ifEmpty {
            // Derive process name from binary path if not specified
            File(request.binaryPath).name
        }

        TigerdMain.log("$TAG: Starting process '$processName' → ${request.binaryPath}")

        // Validate binary exists and is executable
        val binaryFile = File(request.binaryPath)
        if (!binaryFile.exists()) {
            return TigerdMain.errorResponse("Binary not found: ${request.binaryPath}")
        }
        if (!binaryFile.canExecute()) {
            return TigerdMain.errorResponse("Binary not executable: ${request.binaryPath}")
        }

        // Stop existing process with same name if running
        val existing = managedProcesses[processName]
        if (existing != null && isProcessAlive(existing.process)) {
            TigerdMain.log("$TAG: Stopping existing process '$processName' (PID=${existing.pid})")
            destroyProcess(existing)
        }

        // Build command: binary_path + args
        val command = mutableListOf(request.binaryPath)
        command.addAll(request.argsList)

        val processBuilder = ProcessBuilder(command)
            .redirectErrorStream(true)

        // Set working directory if specified
        if (request.workingDir.isNotEmpty()) {
            val workDir = File(request.workingDir)
            if (workDir.isDirectory) {
                processBuilder.directory(workDir)
            }
        }

        // Set environment variables if specified
        if (request.envMap.isNotEmpty()) {
            processBuilder.environment().putAll(request.envMap)
        }

        // Start the process
        val process = try {
            processBuilder.start()
        } catch (e: Exception) {
            return TigerdMain.errorResponse("Failed to start process '$processName': ${e.message}")
        }

        // Get PID (best effort — Java Process doesn't expose PID directly on all versions)
        val pid = getProcessPid(process)

        // Wait briefly to check if process started successfully (didn't exit immediately)
        Thread.sleep(100)
        if (!isProcessAlive(process)) {
            val exitCode = try { process.exitValue() } catch (_: Exception) { -1 }
            return TigerdMain.errorResponse(
                "Process '$processName' exited immediately with code $exitCode"
            )
        }

        // Track the managed process
        val managed = ManagedProcess(
            processName = processName,
            binaryPath = request.binaryPath,
            process = process,
            pid = pid,
            startTimeMs = System.currentTimeMillis()
        )
        managedProcesses[processName] = managed

        TigerdMain.log("$TAG: Process '$processName' started (PID=$pid)")
        return TigerdMain.successResponse("Process '$processName' started, PID=$pid")
    }

    /**
     * Stop a managed process.
     *
     * Sends SIGTERM first, waits up to 2 seconds, then escalates to SIGKILL.
     */
    private fun stopProcess(request: ProcessCmdRequest): TigerdResponse {
        val processName = request.processName.ifEmpty {
            File(request.binaryPath).name
        }

        TigerdMain.log("$TAG: Stopping process '$processName'")

        val managed = managedProcesses[processName]
            ?: return TigerdMain.errorResponse("No managed process found with name '$processName'")

        if (!isProcessAlive(managed.process)) {
            managedProcesses.remove(processName)
            return TigerdMain.successResponse("Process '$processName' already stopped")
        }

        destroyProcess(managed)
        managedProcesses.remove(processName)

        TigerdMain.log("$TAG: Process '$processName' stopped")
        return TigerdMain.successResponse("Process '$processName' stopped")
    }

    /**
     * Get the status of a managed process.
     */
    private fun getStatus(request: ProcessCmdRequest): TigerdResponse {
        val processName = request.processName.ifEmpty {
            File(request.binaryPath).name
        }

        val managed = managedProcesses[processName]

        if (managed == null || !isProcessAlive(managed.process)) {
            // Process not tracked or not running
            managedProcesses.remove(processName)
            val statusResult = ProcessStatusResult.newBuilder()
                .setRunning(false)
                .setPid(0)
                .setUptimeSeconds(0)
                .setProcessName(processName)
                .setMemoryBytes(0)
                .build()

            return TigerdResponse.newBuilder()
                .setSuccess(true)
                .setProcessStatusResult(statusResult)
                .build()
        }

        val uptimeSeconds = (System.currentTimeMillis() - managed.startTimeMs) / 1000
        val memoryBytes = getProcessMemory(managed.pid)

        val statusResult = ProcessStatusResult.newBuilder()
            .setRunning(true)
            .setPid(managed.pid)
            .setUptimeSeconds(uptimeSeconds)
            .setProcessName(processName)
            .setMemoryBytes(memoryBytes)
            .build()

        return TigerdResponse.newBuilder()
            .setSuccess(true)
            .setProcessStatusResult(statusResult)
            .build()
    }

    // ========================================================================
    // Internal Utilities
    // ========================================================================

    /**
     * Gracefully destroy a process: SIGTERM → wait → SIGKILL.
     */
    private fun destroyProcess(managed: ManagedProcess) {
        try {
            managed.process.destroy() // SIGTERM
            val exited = managed.process.waitFor(SIGTERM_GRACE_MS, TimeUnit.MILLISECONDS)
            if (!exited) {
                managed.process.destroyForcibly() // SIGKILL
                managed.process.waitFor(1000, TimeUnit.MILLISECONDS)
            }
        } catch (e: Exception) {
            TigerdMain.logError("$TAG: Error destroying process '${managed.processName}': ${e.message}")
            // Fallback: kill by PID via shell
            try {
                Runtime.getRuntime().exec(arrayOf("kill", "-9", managed.pid.toString()))
            } catch (_: Exception) {}
        }
    }

    /**
     * Check if a process is still alive.
     */
    private fun isProcessAlive(process: Process): Boolean {
        return try {
            process.exitValue()
            false // If exitValue() doesn't throw, process has exited
        } catch (_: IllegalThreadStateException) {
            true // Process is still running
        }
    }

    /**
     * Get the PID of a Process object.
     * Uses reflection for Java 8 compatibility, direct API for Java 9+.
     */
    private fun getProcessPid(process: Process): Int {
        return try {
            // Java 9+ has Process.pid()
            val pidMethod = process.javaClass.getMethod("pid")
            (pidMethod.invoke(process) as Long).toInt()
        } catch (_: Exception) {
            try {
                // Fallback: reflection on Unix process implementation
                val pidField = process.javaClass.getDeclaredField("pid")
                pidField.isAccessible = true
                pidField.getInt(process)
            } catch (_: Exception) {
                -1
            }
        }
    }

    /**
     * Get memory usage (RSS) for a process by PID.
     * Reads from /proc/[pid]/statm.
     */
    private fun getProcessMemory(pid: Int): Long {
        if (pid <= 0) return 0
        return try {
            val statm = File("/proc/$pid/statm").readText().trim()
            val parts = statm.split(" ")
            if (parts.size >= 2) {
                // Second field is RSS in pages, page size is typically 4096
                parts[1].toLong() * 4096
            } else {
                0
            }
        } catch (_: Exception) {
            0
        }
    }

    /**
     * Get all currently managed processes (for diagnostics).
     */
    fun getAllProcesses(): Map<String, Boolean> {
        return managedProcesses.mapValues { (_, managed) ->
            isProcessAlive(managed.process)
        }
    }
}
