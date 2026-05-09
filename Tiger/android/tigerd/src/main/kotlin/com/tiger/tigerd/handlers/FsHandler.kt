package com.tiger.tigerd.handlers

import com.tiger.tigerd.ShellExecutor
import com.tiger.tigerd.TigerdMain
import com.tiger.tigerd.proto.*

/**
 * FsHandler — File system operations requiring root privileges.
 *
 * Handles:
 * - File copy with permission/ownership/SELinux context setting
 * - File/directory deletion (recursive)
 * - Bind mounts (for Android 14+ APEX cacerts)
 *
 * Requirements: 23.2, 23.5
 */
object FsHandler {

    private const val TAG = "FsHandler"

    /**
     * Copy a file with specified permissions, ownership, and SELinux context.
     * Used primarily for certificate installation to system paths.
     */
    fun copy(request: FsCopyRequest): TigerdResponse {
        val source = request.source
        val destination = request.destination

        if (source.isEmpty() || destination.isEmpty()) {
            return TigerdMain.errorResponse("Source and destination paths are required")
        }

        // Validate source exists
        val checkResult = ShellExecutor.exec("test -e '$source'")
        if (!checkResult.success) {
            return TigerdMain.errorResponse("Source file does not exist: $source")
        }

        TigerdMain.log("$TAG: Copying $source → $destination")

        // Ensure destination directory exists
        val destDir = destination.substringBeforeLast('/')
        val mkdirResult = ShellExecutor.exec("mkdir -p '$destDir'")
        if (!mkdirResult.success) {
            return TigerdMain.errorResponse("Failed to create directory $destDir: ${mkdirResult.stderr}")
        }

        // Copy the file
        val cpResult = ShellExecutor.exec("cp -f '$source' '$destination'")
        if (!cpResult.success) {
            return TigerdMain.errorResponse("Copy failed: ${cpResult.stderr}")
        }

        // Set permissions (e.g., "644")
        if (request.permissions.isNotEmpty()) {
            val chmodResult = ShellExecutor.exec("chmod ${request.permissions} '$destination'")
            if (!chmodResult.success) {
                TigerdMain.logError("$TAG: chmod failed: ${chmodResult.stderr}")
            }
        }

        // Set ownership (e.g., "root:root")
        if (request.owner.isNotEmpty()) {
            val ownerGroup = if (request.group.isNotEmpty()) {
                "${request.owner}:${request.group}"
            } else {
                request.owner
            }
            val chownResult = ShellExecutor.exec("chown $ownerGroup '$destination'")
            if (!chownResult.success) {
                TigerdMain.logError("$TAG: chown failed: ${chownResult.stderr}")
            }
        }

        // Set SELinux context if specified
        if (request.selinuxContext.isNotEmpty()) {
            val chconResult = ShellExecutor.exec("chcon '${request.selinuxContext}' '$destination'")
            if (!chconResult.success) {
                TigerdMain.logError("$TAG: chcon failed: ${chconResult.stderr}")
            }
        }

        TigerdMain.log("$TAG: Copy complete: $destination")
        return TigerdMain.successResponse()
    }

    /**
     * Delete a file or directory.
     */
    fun delete(request: FsDeleteRequest): TigerdResponse {
        val path = request.path

        if (path.isEmpty()) {
            return TigerdMain.errorResponse("Path is required")
        }

        // Safety check: prevent deletion of critical system paths
        val forbiddenPaths = listOf("/system", "/data", "/vendor", "/", "/proc", "/sys", "/dev")
        if (path in forbiddenPaths) {
            return TigerdMain.errorResponse("Refusing to delete critical system path: $path")
        }

        TigerdMain.log("$TAG: Deleting $path (recursive=${request.recursive})")

        val cmd = if (request.recursive) {
            "rm -rf '$path'"
        } else {
            "rm -f '$path'"
        }

        val result = ShellExecutor.exec(cmd)
        return if (result.success) {
            TigerdMain.successResponse()
        } else {
            TigerdMain.errorResponse("Delete failed: ${result.stderr}")
        }
    }

    /**
     * Create a bind mount.
     * Used for Android 14+ APEX cacerts directory overlay.
     *
     * Example: bind mount a custom cacerts directory over /apex/com.android.conscrypt/cacerts/
     */
    fun bindMount(request: FsBindMountRequest): TigerdResponse {
        val source = request.source
        val target = request.target

        if (source.isEmpty() || target.isEmpty()) {
            return TigerdMain.errorResponse("Source and target paths are required for bind mount")
        }

        // Verify source exists
        val checkSource = ShellExecutor.exec("test -e '$source'")
        if (!checkSource.success) {
            return TigerdMain.errorResponse("Bind mount source does not exist: $source")
        }

        // Verify target exists (mount point must exist)
        val checkTarget = ShellExecutor.exec("test -e '$target'")
        if (!checkTarget.success) {
            return TigerdMain.errorResponse("Bind mount target does not exist: $target")
        }

        TigerdMain.log("$TAG: Bind mounting $source → $target (readOnly=${request.readOnly})")

        // Perform bind mount
        val mountCmd = buildString {
            append("mount --bind")
            append(" '$source' '$target'")
        }

        val mountResult = ShellExecutor.exec(mountCmd)
        if (!mountResult.success) {
            return TigerdMain.errorResponse("Bind mount failed: ${mountResult.stderr}")
        }

        // If read-only requested, remount with ro flag
        if (request.readOnly) {
            val remountResult = ShellExecutor.exec("mount -o remount,ro,bind '$target'")
            if (!remountResult.success) {
                TigerdMain.logError("$TAG: Read-only remount failed: ${remountResult.stderr}")
                // Non-fatal: mount succeeded but isn't read-only
            }
        }

        TigerdMain.log("$TAG: Bind mount complete: $source → $target")
        return TigerdMain.successResponse()
    }
}
