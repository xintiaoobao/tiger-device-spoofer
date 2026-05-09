package com.tiger.mask.onekey

import android.content.Context
import android.os.Environment
import android.util.Log
import java.io.File
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Generates a Tasker .prj.xml project file containing pre-configured tasks
 * for all OneKey operations.
 *
 * Each task uses Tasker's "Run Shell" action (code 123) to invoke Tiger's
 * OneKeyProvider via `content call --uri content://com.tiger.mask.onekey`.
 *
 * The exported project includes tasks for:
 * - switch_profile: Switch to a named profile
 * - execute: Execute a named Tiger operation
 * - s5_start: Start SOCKS5 proxy
 * - s5_stop: Stop SOCKS5 proxy
 * - randomize_location: Randomize spoofed GPS location
 * - clean_mock: Clean mock user data
 * - generate_mock: Generate fake user data
 *
 * Export location: /sdcard/Tasker/projects/Tiger_OneKey.prj.xml
 *
 * Requirements: 24.6
 */
class TaskerExporter(private val context: Context) {

    companion object {
        private const val TAG = "Tiger.TaskerExporter"

        /** Tasker version string for XML compatibility */
        private const val TASKER_VERSION = "6.2.9"

        /** Project name in Tasker */
        private const val PROJECT_NAME = "Tiger OneKey"

        /** Default export directory */
        private const val EXPORT_DIR = "Tasker/projects"

        /** Export filename */
        private const val EXPORT_FILENAME = "Tiger_OneKey.prj.xml"

        /** ContentProvider authority for OneKey API */
        private const val ONEKEY_AUTHORITY = OneKeyProvider.AUTHORITY

        /** Tasker XML action code for Run Shell */
        private const val ACTION_CODE_RUN_SHELL = 123

        /** Tasker XML action code for Flash (toast message) */
        private const val ACTION_CODE_FLASH = 548

        /** Tasker XML action code for Variable Set */
        private const val ACTION_CODE_VARIABLE_SET = 547

        /** Tasker XML action code for If */
        private const val ACTION_CODE_IF = 37

        /** Tasker XML action code for End If */
        private const val ACTION_CODE_END_IF = 38
    }

    /**
     * Represents a single OneKey operation to be exported as a Tasker task.
     */
    data class OneKeyOperation(
        val method: String,
        val displayName: String,
        val description: String,
        val taskId: Int,
        val extraArgs: String = "",
        val requiresArg: Boolean = false,
        val argDescription: String = "",
    )

    /** All OneKey operations to include in the Tasker project */
    private val operations = listOf(
        OneKeyOperation(
            method = "switch_profile",
            displayName = "Tiger: Switch Profile",
            description = "Switch to a named Tiger profile",
            taskId = 100,
            requiresArg = true,
            argDescription = "Profile name to switch to",
        ),
        OneKeyOperation(
            method = "execute",
            displayName = "Tiger: Execute Operation",
            description = "Execute a named Tiger operation",
            taskId = 101,
            requiresArg = true,
            argDescription = "Operation name to execute",
        ),
        OneKeyOperation(
            method = "s5_start",
            displayName = "Tiger: Start SOCKS5",
            description = "Start SOCKS5 proxy for target app",
            taskId = 102,
            extraArgs = " --es host 127.0.0.1 --ei port 1080 --ei uid 0",
            requiresArg = false,
        ),
        OneKeyOperation(
            method = "s5_stop",
            displayName = "Tiger: Stop SOCKS5",
            description = "Stop SOCKS5 proxy for target app",
            taskId = 103,
            extraArgs = " --ei uid 0",
            requiresArg = false,
        ),
        OneKeyOperation(
            method = "randomize_location",
            displayName = "Tiger: Randomize Location",
            description = "Randomize spoofed GPS location within radius",
            taskId = 104,
            extraArgs = " --ei radius 500",
            requiresArg = false,
        ),
        OneKeyOperation(
            method = "clean_mock",
            displayName = "Tiger: Clean Mock Data",
            description = "Clean all mock user data (contacts/SMS/call log)",
            taskId = 105,
            requiresArg = false,
        ),
        OneKeyOperation(
            method = "generate_mock",
            displayName = "Tiger: Generate Mock Data",
            description = "Generate fake user data (contacts/SMS/call log)",
            taskId = 106,
            requiresArg = false,
        ),
    )

    /**
     * Export the Tasker project XML to the default location.
     *
     * @return The absolute path of the exported file, or null on failure.
     */
    fun export(): String? {
        return exportTo(getDefaultExportPath())
    }

    /**
     * Export the Tasker project XML to a specified path.
     *
     * @param outputPath The absolute file path to write the .prj.xml file.
     * @return The absolute path of the exported file, or null on failure.
     */
    fun exportTo(outputPath: String): String? {
        return try {
            val file = File(outputPath)
            file.parentFile?.mkdirs()

            val xml = generateProjectXml()
            file.writeText(xml, Charsets.UTF_8)

            Log.i(TAG, "Tasker project exported to: ${file.absolutePath}")
            file.absolutePath
        } catch (e: IOException) {
            Log.e(TAG, "Failed to export Tasker project", e)
            null
        } catch (e: SecurityException) {
            Log.e(TAG, "Permission denied writing Tasker project", e)
            null
        }
    }

    /**
     * Get the default export path for the Tasker project file.
     */
    fun getDefaultExportPath(): String {
        val sdcard = Environment.getExternalStorageDirectory().absolutePath
        return "$sdcard/$EXPORT_DIR/$EXPORT_FILENAME"
    }

    /**
     * Generate the complete Tasker project XML string.
     *
     * Structure:
     * ```xml
     * <TaskerData sr="" dvi="1" tv="6.2.9">
     *   <Project sr="proj0" ve="2">
     *     ...project metadata...
     *     <tids>100,101,102,...</tids>
     *   </Project>
     *   <Task sr="task100">...</Task>
     *   <Task sr="task101">...</Task>
     *   ...
     * </TaskerData>
     * ```
     */
    fun generateProjectXml(): String {
        val sb = StringBuilder()
        sb.appendLine("""<?xml version="1.0" encoding="UTF-8"?>""")
        sb.appendLine("""<TaskerData sr="" dvi="1" tv="$TASKER_VERSION">""")
        sb.appendLine()

        // Project element
        sb.append(generateProjectElement())
        sb.appendLine()

        // Task elements for each operation
        for (op in operations) {
            sb.append(generateTaskElement(op))
            sb.appendLine()
        }

        // Add a "Get Status" utility task
        sb.append(generateGetStatusTask())
        sb.appendLine()

        sb.appendLine("</TaskerData>")
        return sb.toString()
    }

    /**
     * Generate the <Project> element containing metadata and task ID references.
     */
    private fun generateProjectElement(): String {
        val now = System.currentTimeMillis()
        val taskIds = operations.joinToString(",") { it.taskId.toString() } + ",107"

        return buildString {
            appendLine("""  <Project sr="proj0" ve="2">""")
            appendLine("    <cdate>$now</cdate>")
            appendLine("    <mdate>$now</mdate>")
            appendLine("    <name>$PROJECT_NAME</name>")
            appendLine("    <tids>$taskIds</tids>")
            appendLine("    <Img sr=\"icon\" ve=\"2\">")
            appendLine("      <nme>mw_action_settings_remote</nme>")
            appendLine("    </Img>")
            appendLine("  </Project>")
        }
    }

    /**
     * Generate a <Task> element for a given OneKey operation.
     *
     * Each task consists of:
     * 1. (Optional) Variable Set for the argument if requiresArg
     * 2. Run Shell action executing `content call` to invoke OneKeyProvider
     * 3. Flash action showing the result
     */
    private fun generateTaskElement(op: OneKeyOperation): String {
        val now = System.currentTimeMillis()
        var actionIndex = 0

        return buildString {
            appendLine("""  <Task sr="task${op.taskId}">""")
            appendLine("    <cdate>$now</cdate>")
            appendLine("    <edate>$now</edate>")
            appendLine("    <id>${op.taskId}</id>")
            appendLine("    <nme>${escapeXml(op.displayName)}</nme>")
            appendLine("    <pri>100</pri>")

            // If the operation requires an argument, add a Variable Set action
            // so users can customize it in Tasker
            if (op.requiresArg) {
                appendLine(generateVariableSetAction(actionIndex, "%tiger_arg", op.argDescription))
                actionIndex++
            }

            // Main action: Run Shell with content call command
            val shellCmd = buildContentCallCommand(op)
            appendLine(generateRunShellAction(actionIndex, shellCmd))
            actionIndex++

            // Flash result notification
            appendLine(generateFlashAction(actionIndex, "${op.displayName}: Done (%stdout)"))
            actionIndex++

            appendLine("  </Task>")
        }
    }

    /**
     * Generate the "Get Status" utility task (task ID 107).
     */
    private fun generateGetStatusTask(): String {
        val now = System.currentTimeMillis()
        val cmd = "content call --uri content://$ONEKEY_AUTHORITY --method get_status"

        return buildString {
            appendLine("""  <Task sr="task107">""")
            appendLine("    <cdate>$now</cdate>")
            appendLine("    <edate>$now</edate>")
            appendLine("    <id>107</id>")
            appendLine("    <nme>Tiger: Get Status</nme>")
            appendLine("    <pri>100</pri>")
            appendLine(generateRunShellAction(0, cmd))
            appendLine(generateFlashAction(1, "Tiger Status: %stdout"))
            appendLine("  </Task>")
        }
    }

    /**
     * Build the `content call` shell command for a given operation.
     *
     * Format:
     * ```
     * content call --uri content://com.tiger.mask.onekey --method <method> [--arg <arg>] [--extra ...]
     * ```
     */
    private fun buildContentCallCommand(op: OneKeyOperation): String {
        val sb = StringBuilder()
        sb.append("content call --uri content://$ONEKEY_AUTHORITY")
        sb.append(" --method ${op.method}")

        if (op.requiresArg) {
            // Use Tasker variable %tiger_arg as the argument
            sb.append(" --arg %tiger_arg")
        }

        if (op.extraArgs.isNotEmpty()) {
            sb.append(op.extraArgs)
        }

        return sb.toString()
    }

    /**
     * Generate a "Run Shell" action XML element (Tasker action code 123).
     *
     * Run Shell args:
     * - arg0 (Str): Command
     * - arg1 (Int): Use Root (0=no, 1=yes)
     * - arg2 (Int): Timeout (seconds)
     * - arg3 (Str): Store output in variable
     */
    private fun generateRunShellAction(index: Int, command: String): String {
        return buildString {
            appendLine("""    <Action sr="act$index" ve="7">""")
            appendLine("      <code>$ACTION_CODE_RUN_SHELL</code>")
            appendLine("""      <Str sr="arg0" ve="3">${escapeXml(command)}</Str>""")
            appendLine("""      <Int sr="arg1" val="0"/>""")  // Use Root: No (Tasker runs as shell UID 2000)
            appendLine("""      <Int sr="arg2" val="30"/>""") // Timeout: 30 seconds
            appendLine("""      <Str sr="arg3" ve="3">%stdout</Str>""") // Store output
            appendLine("    </Action>")
        }
    }

    /**
     * Generate a "Flash" action XML element (Tasker action code 548).
     *
     * Flash args:
     * - arg0 (Str): Text to display
     * - arg1 (Int): Long toast (0=short, 1=long)
     */
    private fun generateFlashAction(index: Int, message: String): String {
        return buildString {
            appendLine("""    <Action sr="act$index" ve="7">""")
            appendLine("      <code>$ACTION_CODE_FLASH</code>")
            appendLine("""      <Str sr="arg0" ve="3">${escapeXml(message)}</Str>""")
            appendLine("""      <Int sr="arg1" val="1"/>""") // Long toast
            appendLine("    </Action>")
        }
    }

    /**
     * Generate a "Variable Set" action XML element (Tasker action code 547).
     *
     * Variable Set args:
     * - arg0 (Str): Variable name
     * - arg1 (Str): Value (default placeholder)
     */
    private fun generateVariableSetAction(index: Int, varName: String, defaultValue: String): String {
        return buildString {
            appendLine("""    <Action sr="act$index" ve="7">""")
            appendLine("      <code>$ACTION_CODE_VARIABLE_SET</code>")
            appendLine("""      <Str sr="arg0" ve="3">${escapeXml(varName)}</Str>""")
            appendLine("""      <Str sr="arg1" ve="3">${escapeXml(defaultValue)}</Str>""")
            appendLine("    </Action>")
        }
    }

    /**
     * Escape special XML characters in text content.
     */
    private fun escapeXml(text: String): String {
        return text
            .replace("&", "&amp;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")
            .replace("\"", "&quot;")
            .replace("'", "&apos;")
    }
}
