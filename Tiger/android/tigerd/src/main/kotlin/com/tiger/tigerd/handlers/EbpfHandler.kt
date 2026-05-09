package com.tiger.tigerd.handlers

import com.tiger.tigerd.ShellExecutor
import com.tiger.tigerd.TigerdMain
import com.tiger.tigerd.proto.*

/**
 * EbpfHandler — Manages eBPF program loading/unloading for per-UID traffic monitoring.
 *
 * Uses bpftool to:
 * - Load eBPF programs to /sys/fs/bpf/tiger_traffic_{uid}
 * - Attach programs to cgroup for egress/ingress monitoring
 * - Read traffic statistics from BPF maps
 *
 * Requirements: 7.7
 */
object EbpfHandler {

    private const val TAG = "EbpfHandler"
    private const val BPF_FS_PATH = "/sys/fs/bpf"
    private const val DEFAULT_PROGRAM = "/data/adb/tiger/ebpf/traffic_monitor.o"
    private const val CGROUP_PATH = "/sys/fs/cgroup"

    // Map pin paths follow pattern: /sys/fs/bpf/tiger_stats_{uid}
    private fun mapPinPath(uid: Int) = "$BPF_FS_PATH/tiger_stats_$uid"
    private fun progPinPath(uid: Int) = "$BPF_FS_PATH/tiger_traffic_$uid"
    private fun egressPinPath(uid: Int) = "$BPF_FS_PATH/tiger_egress_$uid"
    private fun ingressPinPath(uid: Int) = "$BPF_FS_PATH/tiger_ingress_$uid"

    /**
     * Load eBPF program and attach to cgroup for traffic monitoring.
     */
    fun load(request: EbpfLoadRequest): TigerdResponse {
        val uid = request.uid
        if (uid <= 0) {
            return TigerdMain.errorResponse("Invalid UID: $uid")
        }

        val programPath = if (request.programPath.isNotEmpty()) {
            request.programPath
        } else {
            DEFAULT_PROGRAM
        }

        // Verify program file exists
        if (!java.io.File(programPath).exists()) {
            return TigerdMain.errorResponse("eBPF program not found: $programPath")
        }

        TigerdMain.log("$TAG: Loading eBPF program for UID=$uid from $programPath")

        // Step 1: Load the eBPF program object and pin it
        val loadResult = ShellExecutor.exec(
            "bpftool prog load $programPath ${progPinPath(uid)} " +
            "map name tiger_stats_map pinmaps ${mapPinPath(uid)}"
        )
        if (!loadResult.success) {
            return TigerdMain.errorResponse("bpftool prog load failed: ${loadResult.stderr}")
        }

        // Step 2: Attach to cgroup egress
        val egressResult = ShellExecutor.exec(
            "bpftool cgroup attach $CGROUP_PATH egress pinned ${progPinPath(uid)}"
        )
        if (!egressResult.success) {
            // Cleanup on failure
            cleanup(uid)
            return TigerdMain.errorResponse("cgroup egress attach failed: ${egressResult.stderr}")
        }

        // Step 3: Attach to cgroup ingress
        val ingressResult = ShellExecutor.exec(
            "bpftool cgroup attach $CGROUP_PATH ingress pinned ${progPinPath(uid)}"
        )
        if (!ingressResult.success) {
            // Cleanup on failure
            cleanup(uid)
            return TigerdMain.errorResponse("cgroup ingress attach failed: ${ingressResult.stderr}")
        }

        // Step 4: Write target UID to the BPF map so the program filters by UID
        val uidMapPath = "${mapPinPath(uid)}/tiger_uid_map"
        ShellExecutor.exec(
            "bpftool map update pinned $uidMapPath key 0 0 0 0 value " +
            "${uid and 0xFF} ${(uid shr 8) and 0xFF} ${(uid shr 16) and 0xFF} ${(uid shr 24) and 0xFF}"
        )

        TigerdMain.log("$TAG: eBPF program loaded and attached for UID=$uid")
        return TigerdMain.successResponse()
    }

    /**
     * Unload eBPF program and detach from cgroup.
     */
    fun unload(request: EbpfUnloadRequest): TigerdResponse {
        val uid = request.uid
        if (uid <= 0) {
            return TigerdMain.errorResponse("Invalid UID: $uid")
        }

        TigerdMain.log("$TAG: Unloading eBPF program for UID=$uid")
        cleanup(uid)
        return TigerdMain.successResponse()
    }

    private fun cleanup(uid: Int) {
        // Detach from cgroup
        ShellExecutor.exec("bpftool cgroup detach $CGROUP_PATH egress pinned ${progPinPath(uid)} 2>/dev/null")
        ShellExecutor.exec("bpftool cgroup detach $CGROUP_PATH ingress pinned ${progPinPath(uid)} 2>/dev/null")
        // Remove pinned program and maps
        ShellExecutor.exec("rm -f ${progPinPath(uid)} 2>/dev/null")
        ShellExecutor.exec("rm -rf ${mapPinPath(uid)} 2>/dev/null")
        ShellExecutor.exec("rm -f ${egressPinPath(uid)} 2>/dev/null")
        ShellExecutor.exec("rm -f ${ingressPinPath(uid)} 2>/dev/null")
    }

    /**
     * Read traffic statistics from BPF maps for a specific UID.
     */
    fun getStats(request: EbpfGetStatsRequest): TigerdResponse {
        val uid = request.uid
        if (uid <= 0) {
            return TigerdMain.errorResponse("Invalid UID: $uid")
        }

        val statsMapPath = "${mapPinPath(uid)}/tiger_stats_map"

        // Check if map exists
        if (!java.io.File(statsMapPath).exists()) {
            return TigerdMain.errorResponse("No eBPF stats map found for UID=$uid. Is monitoring active?")
        }

        // Read stats from BPF map using bpftool
        val dumpResult = ShellExecutor.exec("bpftool map dump pinned $statsMapPath -j")
        if (!dumpResult.success) {
            return TigerdMain.errorResponse("Failed to read BPF map: ${dumpResult.stderr}")
        }

        // Parse the JSON output from bpftool map dump
        val stats = parseBpfStats(dumpResult.stdout)

        TigerdMain.log("$TAG: Stats for UID=$uid: tx=${stats.bytesTx}, rx=${stats.bytesRx}")

        return TigerdResponse.newBuilder()
            .setSuccess(true)
            .setEbpfStats(stats)
            .build()
    }

    /**
     * Parse bpftool map dump JSON output into EbpfStatsResult.
     *
     * Expected map structure:
     * - Key 0: bytes_tx (u64)
     * - Key 1: bytes_rx (u64)
     * - Key 2: packets_tx (u64)
     * - Key 3: packets_rx (u64)
     * - Key 4: connections (u64)
     * - Key 5+: destination stats (packed struct)
     */
    private fun parseBpfStats(json: String): EbpfStatsResult {
        val builder = EbpfStatsResult.newBuilder()

        try {
            // Simple parsing of bpftool JSON output
            // Format: [{"key":["0x00","0x00"...],"value":["0x01","0x02"...]}, ...]
            val entries = parseMapEntries(json)

            if (entries.size >= 5) {
                builder.bytesTx = entries.getOrDefault(0, 0L)
                builder.bytesRx = entries.getOrDefault(1, 0L)
                builder.packetsTx = entries.getOrDefault(2, 0L)
                builder.packetsRx = entries.getOrDefault(3, 0L)
                builder.connections = entries.getOrDefault(4, 0L)
            }

            // Parse destination stats (entries with key >= 5)
            // Each destination entry is packed as: ip(4B) + port(2B) + bytes(8B) + conns(4B)
            for (i in 5 until entries.size.coerceAtMost(105)) {
                // Simplified: in production, parse packed struct from value bytes
                // For now, we report what we can extract
            }
        } catch (e: Exception) {
            TigerdMain.logError("$TAG: Failed to parse BPF stats: ${e.message}")
        }

        return builder.build()
    }

    /**
     * Parse bpftool map dump output into key-value pairs.
     */
    private fun parseMapEntries(json: String): Map<Int, Long> {
        val result = mutableMapOf<Int, Long>()
        try {
            // Regex to extract key-value pairs from bpftool JSON
            val entryPattern = Regex(""""key":\s*(\d+).*?"value":\s*\[([^\]]+)\]""")
            for (match in entryPattern.findAll(json)) {
                val key = match.groupValues[1].toIntOrNull() ?: continue
                val valueBytes = match.groupValues[2]
                    .split(",")
                    .mapNotNull { it.trim().removePrefix("\"").removeSuffix("\"").trim().toLongOrNull(16) }
                // Reconstruct u64 from little-endian bytes
                var value = 0L
                for ((idx, byte) in valueBytes.take(8).withIndex()) {
                    value = value or (byte shl (idx * 8))
                }
                result[key] = value
            }
        } catch (e: Exception) {
            TigerdMain.logError("$TAG: parseMapEntries error: ${e.message}")
        }
        return result
    }
}
