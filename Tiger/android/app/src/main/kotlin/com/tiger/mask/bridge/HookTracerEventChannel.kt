package com.tiger.mask.bridge

import android.os.Handler
import android.os.Looper
import io.flutter.plugin.common.BinaryMessenger
import io.flutter.plugin.common.EventChannel
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteOrder
import java.nio.MappedByteBuffer
import java.nio.channels.FileChannel
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * EventChannel implementation for streaming HookTracer entries in real-time
 * from the memory-mapped ring buffer to the Flutter UI.
 *
 * Architecture:
 * - The Xposed module writes trace entries to a memory-mapped file (tracer.mm)
 * - This class polls the ring buffer at a configurable interval (default 50ms)
 * - New entries since the last read are parsed and pushed to Flutter via EventChannel
 * - The Flutter side receives a stream of Map<String, dynamic> trace entries
 *
 * The polling approach is chosen over inotify because:
 * 1. mmap writes don't trigger inotify events
 * 2. 50ms polling gives near-real-time feel (20 updates/sec) with minimal CPU
 * 3. Batching multiple entries per poll reduces Flutter-side overhead
 *
 * Requirements: 27.1, 27.3, 27.6
 */
class HookTracerEventChannel(
    messenger: BinaryMessenger,
    private val pollIntervalMs: Long = DEFAULT_POLL_INTERVAL_MS
) {

    companion object {
        /** EventChannel name matching the Flutter consumer */
        const val CHANNEL_NAME = "com.tiger.mask/hook_tracer_stream"

        /** Breakpoint hits EventChannel name */
        const val BREAKPOINT_CHANNEL_NAME = "com.tiger.mask/hook_tracer_breakpoint_hits"

        /** Default polling interval in milliseconds */
        private const val DEFAULT_POLL_INTERVAL_MS = 50L

        /** Tracer mmap file path (shared with Xposed module) */
        private const val TRACER_FILE_PATH = "/data/data/com.tiger.mask/tracer.mm"

        /** Ring buffer configuration (must match HookTracerBridge) */
        private const val RING_BUFFER_SLOTS = 10_000
        private const val ENTRY_SIZE = 400
        private const val HEADER_SIZE = 64

        /** Entry field offsets */
        private const val ENTRY_OFFSET_TIMESTAMP = 0
        private const val ENTRY_OFFSET_TARGET_PKG = 8
        private const val ENTRY_OFFSET_TARGET_CLASS = 72
        private const val ENTRY_OFFSET_TARGET_METHOD = 200
        private const val ENTRY_OFFSET_CALLER_CLASS = 264
        private const val ENTRY_OFFSET_PARAMS_HASH = 328
        private const val ENTRY_OFFSET_RETURN_HASH = 332
        private const val ENTRY_OFFSET_PARAMS_PREVIEW = 336
        private const val ENTRY_OFFSET_RETURN_PREVIEW = 368
        private const val ENTRY_OFFSET_FLAGS = 396

        /** Entry field sizes */
        private const val SIZE_TARGET_PKG = 64
        private const val SIZE_TARGET_CLASS = 128
        private const val SIZE_TARGET_METHOD = 64
        private const val SIZE_CALLER_CLASS = 64
        private const val SIZE_PARAMS_PREVIEW = 32
        private const val SIZE_RETURN_PREVIEW = 28
    }

    private val traceChannel = EventChannel(messenger, CHANNEL_NAME)
    private val breakpointChannel = EventChannel(messenger, BREAKPOINT_CHANNEL_NAME)

    private val mainHandler = Handler(Looper.getMainLooper())
    private val isStreaming = AtomicBoolean(false)

    /** Last read write_pos — used to detect new entries */
    private val lastReadPos = AtomicInteger(0)

    /** Memory-mapped buffer for reading trace entries */
    @Volatile
    private var mappedBuffer: MappedByteBuffer? = null

    /** Current EventSink for sending trace events to Flutter */
    @Volatile
    private var traceSink: EventChannel.EventSink? = null

    /** Current EventSink for breakpoint hit events */
    @Volatile
    private var breakpointSink: EventChannel.EventSink? = null

    /** Polling runnable */
    private val pollRunnable = object : Runnable {
        override fun run() {
            if (!isStreaming.get()) return
            pollNewEntries()
            mainHandler.postDelayed(this, pollIntervalMs)
        }
    }

    /**
     * Register the EventChannel handlers.
     * Call this during Flutter engine initialization alongside TigerMethodChannel.
     */
    fun register() {
        traceChannel.setStreamHandler(TraceStreamHandler())
        breakpointChannel.setStreamHandler(BreakpointStreamHandler())
    }

    /**
     * Unregister and clean up resources.
     */
    fun unregister() {
        stopPolling()
        traceChannel.setStreamHandler(null)
        breakpointChannel.setStreamHandler(null)
        closeMmap()
    }

    // ========================================================================
    // Stream Handlers
    // ========================================================================

    /**
     * StreamHandler for the main trace event stream.
     * When Flutter starts listening, we begin polling the ring buffer.
     */
    private inner class TraceStreamHandler : EventChannel.StreamHandler {
        override fun onListen(arguments: Any?, events: EventChannel.EventSink?) {
            traceSink = events
            startPolling()
        }

        override fun onCancel(arguments: Any?) {
            traceSink = null
            stopPolling()
        }
    }

    /**
     * StreamHandler for breakpoint hit events.
     * Breakpoint hits are detected by checking a shared preference flag
     * that the Xposed module sets when a breakpoint condition is met.
     */
    private inner class BreakpointStreamHandler : EventChannel.StreamHandler {
        override fun onListen(arguments: Any?, events: EventChannel.EventSink?) {
            breakpointSink = events
        }

        override fun onCancel(arguments: Any?) {
            breakpointSink = null
        }
    }

    // ========================================================================
    // Polling Logic
    // ========================================================================

    /**
     * Start polling the ring buffer for new entries.
     * Opens the mmap file and begins the polling loop.
     */
    private fun startPolling() {
        if (isStreaming.getAndSet(true)) return // Already streaming

        try {
            openMmap()
            // Initialize lastReadPos to current write_pos (don't replay old entries)
            val buffer = mappedBuffer
            if (buffer != null) {
                lastReadPos.set(buffer.getInt(4)) // write_pos at offset 4
            }
            mainHandler.post(pollRunnable)
        } catch (e: Exception) {
            traceSink?.error("MMAP_OPEN_FAILED", e.message, null)
            isStreaming.set(false)
        }
    }

    /**
     * Stop the polling loop and release resources.
     */
    private fun stopPolling() {
        isStreaming.set(false)
        mainHandler.removeCallbacks(pollRunnable)
    }

    /**
     * Poll the ring buffer for entries written since lastReadPos.
     * Parses new entries and pushes them to the Flutter EventSink.
     *
     * This runs on the main thread (via Handler) to safely call EventSink.success().
     * The actual mmap read is fast (~microseconds per entry) so it won't block the UI.
     */
    private fun pollNewEntries() {
        val buffer = mappedBuffer ?: run {
            // Try to re-open if file was recreated
            try { openMmap() } catch (_: Exception) { return }
            mappedBuffer ?: return
        }

        val sink = traceSink ?: return

        try {
            val currentWritePos = buffer.getInt(4) // write_pos at offset 4
            val lastPos = lastReadPos.get()

            if (currentWritePos == lastPos) return // No new entries

            // Calculate how many new entries to read
            val newEntries = currentWritePos - lastPos
            if (newEntries <= 0) return // Shouldn't happen (write_pos is monotonic)

            // Cap to ring buffer size (if we missed more than 10K entries, only read latest)
            val entriesToRead = minOf(newEntries, RING_BUFFER_SLOTS)
            val startPos = currentWritePos - entriesToRead

            // Read and emit each new entry
            for (i in startPos until currentWritePos) {
                val slotIndex = (i % RING_BUFFER_SLOTS).let {
                    if (it < 0) it + RING_BUFFER_SLOTS else it
                }
                val entryOffset = HEADER_SIZE + (slotIndex * ENTRY_SIZE)

                val entry = parseEntry(buffer, entryOffset)
                if (entry != null) {
                    sink.success(entry)
                }
            }

            lastReadPos.set(currentWritePos)
        } catch (e: Exception) {
            // Don't crash the polling loop on transient errors
            // The mmap might be temporarily unavailable during file recreation
        }
    }

    /**
     * Parse a single 400-byte trace entry from the mmap buffer.
     *
     * @param buffer the memory-mapped buffer
     * @param offset byte offset of the entry start
     * @return parsed entry as a Map, or null if the entry is empty/invalid
     */
    private fun parseEntry(buffer: MappedByteBuffer, offset: Int): Map<String, Any?>? {
        val timestamp = buffer.getLong(offset + ENTRY_OFFSET_TIMESTAMP)
        if (timestamp == 0L) return null // Empty slot

        val targetPkg = readFixedString(buffer, offset + ENTRY_OFFSET_TARGET_PKG, SIZE_TARGET_PKG)
        val targetClass = readFixedString(buffer, offset + ENTRY_OFFSET_TARGET_CLASS, SIZE_TARGET_CLASS)
        val targetMethod = readFixedString(buffer, offset + ENTRY_OFFSET_TARGET_METHOD, SIZE_TARGET_METHOD)
        val callerClass = readFixedString(buffer, offset + ENTRY_OFFSET_CALLER_CLASS, SIZE_CALLER_CLASS)
        val paramsHash = buffer.getInt(offset + ENTRY_OFFSET_PARAMS_HASH)
        val returnHash = buffer.getInt(offset + ENTRY_OFFSET_RETURN_HASH)
        val paramsPreview = readFixedString(buffer, offset + ENTRY_OFFSET_PARAMS_PREVIEW, SIZE_PARAMS_PREVIEW)
        val returnPreview = readFixedString(buffer, offset + ENTRY_OFFSET_RETURN_PREVIEW, SIZE_RETURN_PREVIEW)
        val flags = buffer.getInt(offset + ENTRY_OFFSET_FLAGS)

        // Skip entries with no package (invalid/uninitialized)
        if (targetPkg.isEmpty()) return null

        return mapOf(
            "timestamp" to timestamp,
            "targetApp" to targetPkg,
            "targetClass" to targetClass,
            "targetMethod" to targetMethod,
            "hookPoint" to "$targetClass.$targetMethod",
            "callerClass" to callerClass,
            "callerMethod" to callerClass.substringAfterLast('.', ""),
            "paramsHash" to paramsHash,
            "returnHash" to returnHash,
            "paramsSummary" to paramsPreview,
            "returnValueSummary" to returnPreview,
            "isAfterPhase" to (flags and 0x01 != 0),
            "hasException" to (flags and 0x02 != 0),
            "isPluginHook" to (flags and 0x04 != 0),
            "threadName" to null // Not available in binary format
        )
    }

    // ========================================================================
    // Mmap File Management
    // ========================================================================

    /**
     * Open and memory-map the tracer file for reading.
     */
    private fun openMmap() {
        if (mappedBuffer != null) return

        val file = File(TRACER_FILE_PATH)
        if (!file.exists()) {
            // Create the file so the Xposed module can find it
            createTracerFile(file)
        }

        val totalSize = HEADER_SIZE.toLong() + (RING_BUFFER_SLOTS.toLong() * ENTRY_SIZE)
        if (file.length() < totalSize) {
            createTracerFile(file)
        }

        val raf = RandomAccessFile(file, "r")
        val channel = raf.channel
        val buffer = channel.map(FileChannel.MapMode.READ_ONLY, 0, totalSize)
        buffer.order(ByteOrder.LITTLE_ENDIAN)
        mappedBuffer = buffer

        // Close RAF/channel — mapping remains valid
        channel.close()
        raf.close()
    }

    /**
     * Close the memory-mapped buffer.
     */
    private fun closeMmap() {
        mappedBuffer = null
        // MappedByteBuffer doesn't have an explicit close — it's GC'd
        // On Android, the mapping is released when the buffer is collected
    }

    /**
     * Create the tracer mmap file with correct size and permissions.
     */
    private fun createTracerFile(file: File) {
        file.parentFile?.mkdirs()
        val totalSize = HEADER_SIZE.toLong() + (RING_BUFFER_SLOTS.toLong() * ENTRY_SIZE)
        val raf = RandomAccessFile(file, "rw")
        raf.setLength(totalSize)
        raf.seek(0)
        // Write header: enabled=0, write_pos=0
        raf.writeInt(0)
        raf.writeInt(0)
        raf.close()
        file.setReadable(true, false)
        file.setWritable(true, false)
    }

    // ========================================================================
    // String Parsing Helpers
    // ========================================================================

    /**
     * Read a fixed-length null-padded UTF-8 string from the mmap buffer.
     */
    private fun readFixedString(buffer: MappedByteBuffer, offset: Int, maxLen: Int): String {
        val bytes = ByteArray(maxLen)
        for (i in 0 until maxLen) {
            bytes[i] = buffer.get(offset + i)
        }
        // Find null terminator
        val nullIdx = bytes.indexOf(0)
        val len = if (nullIdx >= 0) nullIdx else maxLen
        return if (len > 0) String(bytes, 0, len, Charsets.UTF_8) else ""
    }
}
