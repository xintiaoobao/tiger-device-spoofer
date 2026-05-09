package com.tiger.tigerd.handlers

import com.tiger.tigerd.ShellExecutor
import com.tiger.tigerd.TigerdMain
import com.tiger.tigerd.proto.*

/**
 * WmHandler — Display resolution and density control via `wm` commands.
 *
 * Executes system-level display modifications:
 * - `wm size WxH` — Set physical display resolution
 * - `wm density DPI` — Set display density
 * - `wm size reset` / `wm density reset` — Restore defaults
 *
 * Requirements: 3.4, 3.5
 */
object WmHandler {

    private const val TAG = "WmHandler"

    /**
     * Set display resolution via `wm size WxH`.
     */
    fun setSize(request: WmSizeRequest): TigerdResponse {
        val width = request.width
        val height = request.height

        if (width <= 0 || height <= 0) {
            return TigerdMain.errorResponse("Invalid dimensions: ${width}x${height}")
        }

        if (width > 7680 || height > 7680) {
            return TigerdMain.errorResponse("Resolution too large: ${width}x${height} (max 7680)")
        }

        TigerdMain.log("$TAG: Setting display size to ${width}x${height}")

        val result = ShellExecutor.exec("wm size ${width}x${height}")
        return if (result.success) {
            TigerdMain.successResponse()
        } else {
            TigerdMain.errorResponse("wm size failed: ${result.stderr}")
        }
    }

    /**
     * Set display density via `wm density DPI`.
     */
    fun setDensity(request: WmDensityRequest): TigerdResponse {
        val dpi = request.dpi

        if (dpi <= 0) {
            return TigerdMain.errorResponse("Invalid DPI: $dpi")
        }

        if (dpi < 72 || dpi > 960) {
            return TigerdMain.errorResponse("DPI out of range: $dpi (valid: 72-960)")
        }

        TigerdMain.log("$TAG: Setting display density to $dpi")

        val result = ShellExecutor.exec("wm density $dpi")
        return if (result.success) {
            TigerdMain.successResponse()
        } else {
            TigerdMain.errorResponse("wm density failed: ${result.stderr}")
        }
    }

    /**
     * Reset display size and/or density to device defaults.
     */
    fun reset(request: WmResetRequest): TigerdResponse {
        TigerdMain.log("$TAG: Resetting display (size=${request.resetSize}, density=${request.resetDensity})")

        val errors = mutableListOf<String>()

        if (request.resetSize) {
            val sizeResult = ShellExecutor.exec("wm size reset")
            if (!sizeResult.success) {
                errors.add("wm size reset failed: ${sizeResult.stderr}")
            }
        }

        if (request.resetDensity) {
            val densityResult = ShellExecutor.exec("wm density reset")
            if (!densityResult.success) {
                errors.add("wm density reset failed: ${densityResult.stderr}")
            }
        }

        // If neither flag is set, reset both (convenience)
        if (!request.resetSize && !request.resetDensity) {
            val sizeResult = ShellExecutor.exec("wm size reset")
            val densityResult = ShellExecutor.exec("wm density reset")
            if (!sizeResult.success) errors.add("wm size reset: ${sizeResult.stderr}")
            if (!densityResult.success) errors.add("wm density reset: ${densityResult.stderr}")
        }

        return if (errors.isEmpty()) {
            TigerdMain.successResponse()
        } else {
            TigerdMain.errorResponse(errors.joinToString("; "))
        }
    }
}
