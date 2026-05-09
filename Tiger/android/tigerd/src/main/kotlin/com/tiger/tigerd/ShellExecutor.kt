package com.tiger.tigerd

import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * Utility for executing shell commands with root privileges.
 * All commands run as the current process user (root, since tigerd is launched via su/app_process).
 */
object ShellExecutor {

    private const val DEFAULT_TIMEOUT_MS = 30_000L

    data class Result(
        val exitCode: Int,
        val stdout: String,
        val stderr: String
    ) {
        val success: Boolean get() = exitCode == 0
    }

    /**
     * Execute a shell command and wait for completion.
     */
    fun exec(
        command: String,
        timeoutMs: Long = DEFAULT_TIMEOUT_MS,
        workingDir: String? = null
    ): Result {
        return try {
            val pb = ProcessBuilder("sh", "-c", command)
            pb.redirectErrorStream(false)
            workingDir?.let { pb.directory(java.io.File(it)) }

            val process = pb.start()
            val stdout = process.inputStream.bufferedReader().readText()
            val stderr = process.errorStream.bufferedReader().readText()

            val exited = process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
            if (!exited) {
                process.destroyForcibly()
                return Result(-1, stdout, "Command timed out after ${timeoutMs}ms")
            }

            Result(process.exitValue(), stdout.trim(), stderr.trim())
        } catch (e: IOException) {
            Result(-1, "", "IOException: ${e.message}")
        } catch (e: InterruptedException) {
            Result(-1, "", "Interrupted: ${e.message}")
        }
    }

    /**
     * Execute a command and return only success/failure.
     */
    fun execQuiet(command: String, timeoutMs: Long = DEFAULT_TIMEOUT_MS): Boolean {
        return exec(command, timeoutMs).success
    }

    /**
     * Execute iptables command. Automatically selects iptables or ip6tables.
     */
    fun iptables(args: String, ipv6: Boolean = false): Result {
        val binary = if (ipv6) "ip6tables" else "iptables"
        return exec("$binary $args")
    }

    /**
     * Execute multiple commands sequentially, stopping on first failure.
     * Returns the result of the last executed command.
     */
    fun execAll(commands: List<String>, timeoutMs: Long = DEFAULT_TIMEOUT_MS): Result {
        var lastResult = Result(0, "", "")
        for (cmd in commands) {
            lastResult = exec(cmd, timeoutMs)
            if (!lastResult.success) return lastResult
        }
        return lastResult
    }

    /**
     * Check if a binary exists in PATH.
     */
    fun binaryExists(name: String): Boolean {
        return exec("which $name").success
    }
}
