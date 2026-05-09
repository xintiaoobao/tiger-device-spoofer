package com.tiger.tigerd

import android.net.LocalServerSocket
import android.net.LocalSocket
import android.net.Credentials
import com.tiger.tigerd.handlers.*
import com.tiger.tigerd.proto.*
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * tigerd — Root daemon entry point.
 *
 * Launched via `app_process` with root privileges. Listens on an abstract-namespace
 * Unix domain socket ("tigerd") for commands from the Tiger app process.
 *
 * Protocol: length-prefixed Protobuf (4-byte big-endian length + serialized TigerdCommand).
 * Response: 4-byte big-endian length + serialized TigerdResponse.
 */
object TigerdMain {

    private const val TAG = "tigerd"
    private const val SOCKET_NAME = "tigerd"

    /** UID of the Tiger app — set during first verified connection or via arg. */
    @Volatile
    private var allowedUid: Int = -1

    private val running = AtomicBoolean(true)

    private val threadPool = Executors.newFixedThreadPool(
        Runtime.getRuntime().availableProcessors().coerceAtLeast(4)
    )

    @JvmStatic
    fun main(args: Array<String>) {
        log("tigerd starting, pid=${android.os.Process.myPid()}, uid=${android.os.Process.myUid()}")

        // Parse optional --uid argument to restrict connections
        parseArgs(args)

        val serverSocket: LocalServerSocket
        try {
            serverSocket = LocalServerSocket(SOCKET_NAME)
        } catch (e: IOException) {
            logError("Failed to create server socket: ${e.message}")
            return
        }

        log("Listening on abstract socket @$SOCKET_NAME")

        // Main accept loop
        while (running.get()) {
            try {
                val client = serverSocket.accept()
                threadPool.submit { handleClient(client) }
            } catch (e: IOException) {
                if (running.get()) {
                    logError("Accept failed: ${e.message}")
                }
            }
        }

        serverSocket.close()
        threadPool.shutdownNow()
        log("tigerd shutdown complete")
    }

    private fun parseArgs(args: Array<String>) {
        val uidIdx = args.indexOf("--uid")
        if (uidIdx != -1 && uidIdx + 1 < args.size) {
            allowedUid = args[uidIdx + 1].toIntOrNull() ?: -1
            log("Restricting connections to UID=$allowedUid")
        }
    }

    private fun handleClient(client: LocalSocket) {
        try {
            // Verify peer credentials
            val creds: Credentials = client.peerCredentials
            if (!verifyPeer(creds)) {
                logError("Rejected connection from UID=${creds.uid}, PID=${creds.pid}")
                client.close()
                return
            }

            val input = DataInputStream(client.inputStream)
            val output = DataOutputStream(client.outputStream)

            // Read length-prefixed protobuf command
            val length = input.readInt()
            if (length <= 0 || length > 10 * 1024 * 1024) { // Max 10MB
                sendError(output, "Invalid message length: $length")
                client.close()
                return
            }

            val buffer = ByteArray(length)
            input.readFully(buffer)

            val command = TigerdCommand.parseFrom(buffer)
            val response = dispatchCommand(command)

            // Write length-prefixed protobuf response
            val responseBytes = response.toByteArray()
            output.writeInt(responseBytes.size)
            output.write(responseBytes)
            output.flush()
        } catch (e: Exception) {
            logError("Error handling client: ${e.message}")
        } finally {
            try { client.close() } catch (_: IOException) {}
        }
    }

    private fun verifyPeer(creds: Credentials): Boolean {
        // Root (UID 0) is always allowed (self-check)
        if (creds.uid == 0) return true
        // Shell (UID 2000) allowed for debugging
        if (creds.uid == 2000) return true
        // If allowedUid is set, only that UID is permitted
        if (allowedUid > 0) return creds.uid == allowedUid
        // Otherwise accept any connection (first-run mode)
        return true
    }

    private fun dispatchCommand(command: TigerdCommand): TigerdResponse {
        return try {
            when (command.type) {
                CmdType.IPTABLES_ADD -> IptablesHandler.add(command.iptablesAdd)
                CmdType.IPTABLES_DEL -> IptablesHandler.delete(command.iptablesDel)
                CmdType.EBPF_LOAD -> EbpfHandler.load(command.ebpfLoad)
                CmdType.EBPF_UNLOAD -> EbpfHandler.unload(command.ebpfUnload)
                CmdType.EBPF_GET_STATS -> EbpfHandler.getStats(command.ebpfGetStats)
                CmdType.FS_COPY -> FsHandler.copy(command.fsCopy)
                CmdType.FS_DELETE -> FsHandler.delete(command.fsDelete)
                CmdType.FS_BIND_MOUNT -> FsHandler.bindMount(command.fsBindMount)
                CmdType.WM_SIZE -> WmHandler.setSize(command.wmSize)
                CmdType.WM_DENSITY -> WmHandler.setDensity(command.wmDensity)
                CmdType.WM_RESET -> WmHandler.reset(command.wmReset)
                CmdType.VPN_START -> VpnHandler.start(command.vpnStart)
                CmdType.VPN_STOP -> VpnHandler.stop(command.vpnStop)
                CmdType.MOCK_CLEAN_CONTACTS,
                CmdType.MOCK_CLEAN_SMS,
                CmdType.MOCK_CLEAN_CALLS -> MockCleanerHandler.clean(command.mockClean)
                CmdType.MOCK_BACKUP -> MockCleanerHandler.backup(command.mockBackup)
                CmdType.EXEC_SU -> execSu(command.execSu)
                CmdType.RECORD_START -> RecordingHandler.startRecording(command.recordStart)
                CmdType.RECORD_STOP -> RecordingHandler.stopRecording(command.recordStop)
                CmdType.RECORD_STATUS -> RecordingHandler.getStatus(command.recordStatus)
                // Tiger 2.0: New command types
                CmdType.PROCESS_CMD -> ProcessHandler.handle(command.processCmd)
                CmdType.PROXY_STATUS -> ProxyStatusHandler.check(command.proxyStatus)
                CmdType.CERT_CMD_V2 -> CertHandlerV2.handle(command.certCmdV2)
                else -> errorResponse("Unknown command type: ${command.type}")
            }
        } catch (e: Exception) {
            errorResponse("Handler exception: ${e.message}")
        }
    }

    private fun execSu(request: ExecSuRequest): TigerdResponse {
        return try {
            val pb = ProcessBuilder("sh", "-c", request.command)
            if (request.workingDir.isNotEmpty()) {
                pb.directory(java.io.File(request.workingDir))
            }
            request.envMap.forEach { (k, v) -> pb.environment()[k] = v }

            val process = pb.start()
            val stdout = process.inputStream.bufferedReader().readText()
            val stderr = process.errorStream.bufferedReader().readText()

            val timeout = if (request.timeoutMs > 0) request.timeoutMs.toLong() else 30_000L
            val exited = process.waitFor(timeout, java.util.concurrent.TimeUnit.MILLISECONDS)
            if (!exited) {
                process.destroyForcibly()
                return errorResponse("Command timed out after ${timeout}ms")
            }

            TigerdResponse.newBuilder()
                .setSuccess(process.exitValue() == 0)
                .setExecSuResult(
                    ExecSuResult.newBuilder()
                        .setExitCode(process.exitValue())
                        .setStdout(stdout)
                        .setStderr(stderr)
                        .build()
                )
                .build()
        } catch (e: Exception) {
            errorResponse("exec_su failed: ${e.message}")
        }
    }

    private fun sendError(output: DataOutputStream, message: String) {
        try {
            val response = errorResponse(message).toByteArray()
            output.writeInt(response.size)
            output.write(response)
            output.flush()
        } catch (_: IOException) {}
    }

    fun shutdown() {
        running.set(false)
    }

    // ========================================================================
    // Logging utilities
    // ========================================================================

    internal fun log(msg: String) {
        System.out.println("[$TAG] $msg")
    }

    internal fun logError(msg: String) {
        System.err.println("[$TAG] ERROR: $msg")
    }

    // ========================================================================
    // Response builders
    // ========================================================================

    internal fun successResponse(msg: String = ""): TigerdResponse {
        return TigerdResponse.newBuilder()
            .setSuccess(true)
            .setErrorMsg(msg)
            .build()
    }

    internal fun errorResponse(msg: String): TigerdResponse {
        return TigerdResponse.newBuilder()
            .setSuccess(false)
            .setErrorMsg(msg)
            .build()
    }
}
