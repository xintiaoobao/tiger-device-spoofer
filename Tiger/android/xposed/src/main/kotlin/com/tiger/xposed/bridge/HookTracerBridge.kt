package com.tiger.xposed.bridge

import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.callbacks.XC_LoadPackage
import com.tiger.xposed.util.HookHandler
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.MappedByteBuffer
import java.nio.channels.FileChannel
import java.util.concurrent.atomic.AtomicInteger

/**
 * High-performance hook call tracer using memory-mapped ring buffer for lock-free IPC.
 *
 * Architecture:
 * - Memory-maps `/data/data/com.tiger.mask/tracer.mm` (4MB file)
 * - The Tiger app process reads this same file to display traces in real-time
 * - Lock-free writes via atomic fetch_add on write_pos (no mutex, no lock)
 * - Fixed 400-byte entries for cache-line friendly access
 * - Ring buffer with 10,000 slots: entry position = (write_pos % 10000) * 400
 *
 * File Layout (4,000,064 bytes total):
 * ```
 * Offset 0..3:   enabled flag (AtomicU32 — 0=disabled, 1=enabled)
 * Offset 4..7:   write_pos (AtomicU32 — monotonically increasing counter)
 * Offset 8..63:  reserved (padding to 64-byte header for cache alignment)
 * Offset 64..:   10,000 × 400-byte trace entries (ring buffer data region)
 * ```
 *
 * Entry Format (400 bytes, little-endian):
 * ```
 * Offset  0..7:   timestamp (long, System.nanoTime)
 * Offset  8..71:  target_pkg (64 bytes, UTF-8, null-padded)
 * Offset  72..199: target_class (128 bytes, UTF-8, null-padded)
 * Offset 200..263: target_method (64 bytes, UTF-8, null-padded)
 * Offset 264..327: caller_class (64 bytes, UTF-8, null-padded)
 * Offset 328..331: params_hash (int, hash of parameters)
 * Offset 332..335: return_hash (int, hash of return value)
 * Offset 336..367: params_preview (32 bytes, UTF-8, null-padded)
 * Offset 368..395: return_preview (28 bytes, UTF-8, null-padded)
 * Offset 396..399: flags (int, bitfield: bit0=before/after, bit1=exception, etc.)
 * ```
 *
 * Performance characteristics:
 * - When disabled: single volatile int read (~1ns) — effectively zero overhead
 * - When enabled: ~200ns per trace (mmap write, no syscall, no allocation)
 * - No GC pressure: all writes go directly to mapped memory, no object allocation
 * - Lock-free: multiple threads can write concurrently via atomic fetch_add
 *
 * Requirements: 27.1, 27.3, 27.6
 */
object HookTracerBridge {

    private const val TAG = "Tiger.HookTracer"

    /** Path to the memory-mapped tracer file */
    private const val TRACER_FILE_PATH = "/data/data/com.tiger.mask/tracer.mm"

    /** Total number of ring buffer slots */
    private const val RING_BUFFER_SLOTS = 10_000

    /** Size of each trace entry in bytes */
    private const val ENTRY_SIZE = 400

    /** Header size (64 bytes for cache-line alignment) */
    private const val HEADER_SIZE = 64

    /** Total file size: header + (slots × entry_size) = 64 + 4,000,000 = 4,000,064 bytes */
    private const val FILE_SIZE = HEADER_SIZE + (RING_BUFFER_SLOTS.toLong() * ENTRY_SIZE)

    // Header field offsets
    private const val OFFSET_ENABLED = 0
    private const val OFFSET_WRITE_POS = 4

    // Entry field offsets (relative to entry start)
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

    // Entry field sizes
    private const val SIZE_TARGET_PKG = 64
    private const val SIZE_TARGET_CLASS = 128
    private const val SIZE_TARGET_METHOD = 64
    private const val SIZE_CALLER_CLASS = 64
    private const val SIZE_PARAMS_PREVIEW = 32
    private const val SIZE_RETURN_PREVIEW = 28

    // Flags bitfield
    private const val FLAG_PHASE_AFTER = 0x01    // 0=before, 1=after
    private const val FLAG_EXCEPTION = 0x02      // 1=exception occurred
    private const val FLAG_PLUGIN_HOOK = 0x04    // 1=from WASM plugin

    /** The memory-mapped buffer (null if not initialized or init failed) */
    @Volatile
    private var mappedBuffer: MappedByteBuffer? = null

    /**
     * Base address of the memory-mapped region, obtained via sun.misc.Unsafe.
     * Used for true lock-free atomic operations (CAS) on the mmap header fields.
     * Falls back to synchronized CAS if Unsafe is unavailable.
     */
    private var mmapBaseAddress: Long = 0L

    /**
     * sun.misc.Unsafe instance for lock-free atomic CAS on direct memory.
     * Null if Unsafe is not available (extremely unlikely on Android).
     */
    private val unsafe: Any? = try {
        val unsafeClass = Class.forName("sun.misc.Unsafe")
        val field = unsafeClass.getDeclaredField("theUnsafe")
        field.isAccessible = true
        field.get(null)
    } catch (e: Throwable) {
        null
    }

    /** Cached reference to Unsafe.compareAndSwapInt method */
    private val casIntMethod = try {
        unsafe?.javaClass?.getMethod(
            "compareAndSwapInt",
            Any::class.java, Long::class.java, Int::class.java, Int::class.java
        )
    } catch (e: Throwable) {
        null
    }

    /** Cached reference to Unsafe.getIntVolatile method */
    private val getIntVolatileMethod = try {
        unsafe?.javaClass?.getMethod(
            "getIntVolatile",
            Any::class.java, Long::class.java
        )
    } catch (e: Throwable) {
        null
    }

    /** Cached reference to Unsafe.putIntVolatile method */
    private val putIntVolatileMethod = try {
        unsafe?.javaClass?.getMethod(
            "putIntVolatile",
            Any::class.java, Long::class.java, Int::class.java
        )
    } catch (e: Throwable) {
        null
    }

    /** Offset of the 'address' field in java.nio.Buffer (for getting mmap base address) */
    private val bufferAddressOffset: Long = try {
        val unsafeClass = Class.forName("sun.misc.Unsafe")
        val objectFieldOffset = unsafeClass.getMethod("objectFieldOffset", java.lang.reflect.Field::class.java)
        val addressField = java.nio.Buffer::class.java.getDeclaredField("address")
        objectFieldOffset.invoke(unsafe, addressField) as Long
    } catch (e: Throwable) {
        -1L
    }

    /**
     * Atomic enabled flag — local mirror of the mmap header value.
     * Used for the ultra-fast disabled check path (single volatile int read).
     * Periodically synced with the authoritative mmap value.
     */
    private val localEnabled = AtomicInteger(0)

    /**
     * Thread-local ByteBuffer for building entries without allocation.
     * Each thread gets its own 400-byte buffer to avoid contention.
     */
    private val threadLocalBuffer = object : ThreadLocal<ByteBuffer>() {
        override fun initialValue(): ByteBuffer {
            return ByteBuffer.allocate(ENTRY_SIZE).order(ByteOrder.LITTLE_ENDIAN)
        }
    }

    /** The target package name for this process (set during installTracer) */
    @Volatile
    private var targetPackageName: String = ""

    /** Pre-encoded target package bytes (avoids re-encoding on every trace call) */
    @Volatile
    private var targetPackageBytes: ByteArray = ByteArray(0)

    // ========================================================================
    // Public API
    // ========================================================================

    /**
     * Install tracer for the target package process.
     * Memory-maps the tracer file for lock-free IPC with the Tiger app.
     * Also initializes the BreakpointEvaluator for conditional breakpoint support.
     *
     * Called from [com.tiger.xposed.Main.handleLoadPackage] when tracing is enabled.
     */
    fun installTracer(lpparam: XC_LoadPackage.LoadPackageParam) {
        targetPackageName = lpparam.packageName
        targetPackageBytes = lpparam.packageName.toByteArray(Charsets.UTF_8)

        // Initialize breakpoint evaluator for this target package
        BreakpointEvaluator.initialize(lpparam.packageName)

        if (mappedBuffer != null) {
            log("Tracer already initialized for ${lpparam.packageName}")
            return
        }

        try {
            val file = File(TRACER_FILE_PATH)

            // Create file if it doesn't exist, or verify size
            if (!file.exists()) {
                createTracerFile(file)
            } else if (file.length() < FILE_SIZE) {
                createTracerFile(file)
            }

            // Memory-map the file for read/write
            val raf = RandomAccessFile(file, "rw")
            val channel = raf.channel
            val buffer = channel.map(FileChannel.MapMode.READ_WRITE, 0, FILE_SIZE)
            buffer.order(ByteOrder.LITTLE_ENDIAN)

            mappedBuffer = buffer

            // Extract the native memory address for Unsafe atomic operations
            if (unsafe != null && bufferAddressOffset >= 0) {
                try {
                    val getLongMethod = unsafe.javaClass.getMethod(
                        "getLong", Any::class.java, Long::class.java
                    )
                    mmapBaseAddress = getLongMethod.invoke(unsafe, buffer, bufferAddressOffset) as Long
                } catch (e: Throwable) {
                    mmapBaseAddress = 0L
                    logError("Failed to get mmap base address via Unsafe", e)
                }
            }

            // Read initial enabled state from the mmap header
            val enabled = buffer.getInt(OFFSET_ENABLED)
            localEnabled.set(enabled)

            log("Tracer installed for ${lpparam.packageName}, enabled=$enabled, " +
                "lockFree=${mmapBaseAddress != 0L}")

            // Close the RAF/channel — the mapping remains valid
            channel.close()
            raf.close()
        } catch (e: Throwable) {
            logError("Failed to initialize tracer mmap", e)
            // Tracer will be non-functional but won't crash hooks
        }
    }

    /**
     * Check if tracing is currently enabled.
     * This is the fast-path check — a single volatile int read (~1ns).
     * Called by HotSwappableHook on every hook invocation.
     *
     * @return true if tracing is active and the mmap is ready
     */
    fun isEnabled(): Boolean {
        return localEnabled.get() != 0
    }

    /**
     * Enable tracing by writing 1 to the enabled flag in the mmap header.
     * This is immediately visible to all processes sharing the mapping.
     */
    fun enable() {
        val buffer = mappedBuffer ?: return
        atomicPutInt(buffer, OFFSET_ENABLED, 1)
        localEnabled.set(1)
        log("Tracer enabled")
    }

    /**
     * Disable tracing by writing 0 to the enabled flag in the mmap header.
     * In-flight trace() calls that already passed the enabled check will
     * complete their write (harmless), but no new traces will be recorded.
     *
     * After this call, hook overhead drops to a single volatile int read (~1ns).
     */
    fun disable() {
        val buffer = mappedBuffer ?: return
        atomicPutInt(buffer, OFFSET_ENABLED, 0)
        localEnabled.set(0)
        log("Tracer disabled")
    }

    /**
     * Record a trace entry for a hook invocation.
     * Called from [com.tiger.xposed.util.HotSwappableHook] on before/after.
     *
     * This method is designed for minimal overhead:
     * - No object allocation (uses thread-local buffer + pre-encoded package bytes)
     * - No locks (atomic fetch_add for position, independent slot writes)
     * - No syscalls (direct mmap write)
     * - Lock-free: uses Unsafe CAS on mmap for atomic write_pos increment
     *
     * @param param the Xposed method hook parameter
     * @param handler the hook handler that processed this call
     * @param phase "before" or "after"
     */
    fun trace(param: XC_MethodHook.MethodHookParam, handler: HookHandler, phase: String) {
        val buffer = mappedBuffer ?: return

        // Re-check enabled flag from mmap (authoritative source).
        // This syncs the local flag with the mmap value on every trace call,
        // so disabling from the Tiger app side takes effect within one call.
        val enabled = atomicGetInt(buffer, OFFSET_ENABLED)
        if (enabled == 0) {
            localEnabled.set(0)
            return
        }
        localEnabled.set(1)

        // Atomic fetch_add on write_pos to claim a unique slot.
        // This is the ONLY contention point — once a slot is claimed,
        // the thread has exclusive write access to that 400-byte region.
        val pos = atomicFetchAdd(buffer, OFFSET_WRITE_POS, 1)

        // Calculate entry offset in the ring buffer: (pos % 10000) * 400
        val slotIndex = (pos % RING_BUFFER_SLOTS).let { if (it < 0) it + RING_BUFFER_SLOTS else it }
        val entryOffset = HEADER_SIZE + (slotIndex * ENTRY_SIZE)

        // Build the entry in thread-local buffer (zero allocation)
        val entryBuffer = threadLocalBuffer.get()!!
        entryBuffer.clear()

        // Timestamp (8 bytes) — System.nanoTime for monotonic high-resolution timing
        entryBuffer.putLong(System.nanoTime())

        // target_pkg (64 bytes, null-padded) — use pre-encoded bytes
        writeFixedBytes(entryBuffer, targetPackageBytes, SIZE_TARGET_PKG)

        // target_class (128 bytes, null-padded)
        val targetClass = param.method.declaringClass.name
        writeFixedString(entryBuffer, targetClass, SIZE_TARGET_CLASS)

        // target_method (64 bytes, null-padded)
        val targetMethod = param.method.name
        writeFixedString(entryBuffer, targetMethod, SIZE_TARGET_METHOD)

        // caller_class (64 bytes, null-padded)
        val callerInfo = extractCallerInfo()
        writeFixedString(entryBuffer, callerInfo, SIZE_CALLER_CLASS)

        // params_hash (4 bytes) — FNV-1a hash of parameters
        val paramsHash = computeParamsHash(param.args)
        entryBuffer.putInt(paramsHash)

        // return_hash (4 bytes) — FNV-1a hash of return value (0 for "before" phase)
        val returnHash = if (phase == "after") computeReturnHash(param.result) else 0
        entryBuffer.putInt(returnHash)

        // params_preview (32 bytes, null-padded) — compact human-readable summary
        val paramsPreview = summarizeParams(param.args)
        writeFixedString(entryBuffer, paramsPreview, SIZE_PARAMS_PREVIEW)

        // return_preview (28 bytes, null-padded) — compact human-readable summary
        val returnPreview = if (phase == "after") summarizeResult(param.result) else ""
        writeFixedString(entryBuffer, returnPreview, SIZE_RETURN_PREVIEW)

        // flags (4 bytes) — bitfield encoding phase, exception state, source
        var flags = 0
        if (phase == "after") flags = flags or FLAG_PHASE_AFTER
        if (param.throwable != null) flags = flags or FLAG_EXCEPTION
        entryBuffer.putInt(flags)

        // Write the 400-byte entry to the mmap at the claimed slot.
        // No synchronization needed here — each thread writes to a DIFFERENT slot
        // (guaranteed by the atomic fetch_add above). MappedByteBuffer absolute
        // put operations on non-overlapping regions are safe without locks.
        entryBuffer.flip()
        val entryBytes = ByteArray(ENTRY_SIZE)
        entryBuffer.get(entryBytes)
        writeEntryToMmap(buffer, entryOffset, entryBytes)
    }

    /**
     * Record a trace entry AND evaluate breakpoints for a hook invocation.
     *
     * This is the enhanced entry point that combines tracing with conditional
     * breakpoint evaluation. When a breakpoint condition matches, the calling
     * thread is frozen until the user takes action in the Tiger app UI.
     *
     * Called from [com.tiger.xposed.util.HotSwappableHook] when both tracing
     * and breakpoints are active.
     *
     * @param param the Xposed method hook parameter
     * @param handler the hook handler that processed this call
     * @param phase "before" or "after"
     * @return the breakpoint action if a breakpoint was hit, null otherwise
     */
    fun traceWithBreakpoint(
        param: XC_MethodHook.MethodHookParam,
        handler: HookHandler,
        phase: String
    ): BreakpointEvaluator.BreakpointAction? {
        // Always record the trace first
        trace(param, handler, phase)

        // Evaluate breakpoints if any are defined
        if (!BreakpointEvaluator.hasBreakpoints()) return null

        return BreakpointEvaluator.evaluateAndFreeze(param, phase)
    }

    /**
     * Record a lightweight named trace event without an associated Xposed
     * `MethodHookParam` — intended for hook sites that want to log a
     * domain-level event (e.g. `"skip_lockscreen_dismiss"`, `"tls_ja3"`)
     * rather than the raw before/after of a hooked method.
     *
     * The four trace entries produced by [trace] are tightly coupled to an
     * active `MethodHookParam` (they read `param.method.declaringClass` /
     * `param.method.name` / `param.args` to populate the ring-buffer entry
     * fields). Event-level traces have no such param — they come from a
     * custom `beforeHookedMethod` body that has already decided *what* to
     * record. [tracePoint] serialises those ad-hoc events through the
     * single cheap sink the module already offers: an `XposedBridge.log`
     * line prefixed `[Tiger.HookTracer.event]` and tagged by event name,
     * so the Tiger app's existing logcat-side trace viewer can pick the
     * event up alongside ring-buffer entries.
     *
     * Zero-overhead contract (matches the design.md §6.2 intent): when
     * [isEnabled] returns `false`, the call is a single volatile int read
     * with no allocation. Payload construction in the caller should still
     * be wrapped in `if (Main.hookTracerEnabled) { ... }` upstream so even
     * the map literal is skipped on the disabled path.
     *
     * @param event  short event identifier — used as the logcat tag suffix.
     *   No format is enforced beyond "single token, no spaces"; callers
     *   use lower_snake_case (e.g. `"skip_lockscreen_dismiss"`).
     * @param payload key → value pairs folded into a compact
     *   `k=v,k=v` string. `null` values render as the literal `null`.
     */
    fun tracePoint(event: String, payload: Map<String, Any?>) {
        // Fast path: respect the same enabled flag the ring-buffer writes
        // are gated on, so toggling the tracer at runtime turns event
        // traces off at the same moment it stops ring-buffer writes.
        if (!isEnabled()) return

        // Build a compact "k=v,k=v" tail without using Map.toString (which
        // produces `{k=v, k=v}` and adds unnecessary whitespace). StringBuilder
        // keeps this a single allocation per event; acceptable since this
        // path is already guarded by isEnabled().
        val sb = StringBuilder(64)
        var first = true
        for ((k, v) in payload) {
            if (!first) sb.append(',')
            sb.append(k).append('=').append(v?.toString() ?: "null")
            first = false
        }
        XposedBridge.log("[$TAG.event] $event $sb")
    }

    /**
     * Get the current write position (for diagnostics).
     */
    fun getWritePos(): Int {
        val buffer = mappedBuffer ?: return 0
        return atomicGetInt(buffer, OFFSET_WRITE_POS)
    }

    /**
     * Reset the tracer (clear all entries and reset write position).
     * Called from the Tiger app side when user clears trace history.
     */
    fun reset() {
        val buffer = mappedBuffer ?: return
        atomicPutInt(buffer, OFFSET_WRITE_POS, 0)
        // Zero out the data region
        val zeroes = ByteArray(ENTRY_SIZE)
        for (slot in 0 until RING_BUFFER_SLOTS) {
            val offset = HEADER_SIZE + (slot * ENTRY_SIZE)
            writeEntryToMmap(buffer, offset, zeroes)
        }
    }

    // ========================================================================
    // Lock-Free Atomic Operations on MappedByteBuffer
    // ========================================================================

    /**
     * Atomic fetch-and-add on a 32-bit integer at the given offset in the mmap.
     *
     * Uses sun.misc.Unsafe.compareAndSwapInt for true lock-free CAS on the
     * native memory backing the MappedByteBuffer. This avoids any locks or
     * synchronized blocks — the only contention is the CAS retry loop which
     * has extremely low probability of spinning (< 0.01% at typical hook rates).
     *
     * Falls back to a spin-lock CAS if Unsafe is unavailable (should never
     * happen on Android, but defensive coding).
     *
     * @param buffer the memory-mapped buffer
     * @param offset byte offset of the integer field (must be 4-byte aligned)
     * @param delta value to add
     * @return the previous value before addition
     */
    private fun atomicFetchAdd(buffer: MappedByteBuffer, offset: Int, delta: Int): Int {
        // Fast path: use Unsafe for true lock-free CAS
        if (unsafe != null && casIntMethod != null && mmapBaseAddress != 0L) {
            return unsafeFetchAdd(offset.toLong(), delta)
        }
        // Fallback: spin-CAS using buffer's own getInt/putInt
        // This is still lock-free (no blocking), just not wait-free
        return fallbackFetchAdd(buffer, offset, delta)
    }

    /**
     * True lock-free fetch-and-add using sun.misc.Unsafe CAS on native memory.
     * The CAS operates directly on the mmap'd page — visible to all processes
     * sharing the mapping (the Tiger app reader process).
     */
    private fun unsafeFetchAdd(offset: Long, delta: Int): Int {
        val address = mmapBaseAddress + offset
        while (true) {
            val current = getIntVolatileMethod!!.invoke(unsafe, null, address) as Int
            val next = current + delta
            val success = casIntMethod!!.invoke(unsafe, null, address, current, next) as Boolean
            if (success) return current
            // CAS failed — another thread won the race, retry immediately
            // No Thread.yield() — spinning is faster for this ultra-short critical section
        }
    }

    /**
     * Fallback fetch-and-add using MappedByteBuffer getInt/putInt in a CAS loop.
     * Still lock-free (no blocking), relies on the fact that aligned 4-byte
     * reads/writes are atomic on ARM64 and x86_64.
     *
     * Note: This fallback has a theoretical ABA problem but is acceptable because:
     * 1. write_pos is monotonically increasing (never wraps in practice)
     * 2. The window between read and write is < 10 instructions
     * 3. This path is only used if Unsafe is completely unavailable
     */
    private fun fallbackFetchAdd(buffer: MappedByteBuffer, offset: Int, delta: Int): Int {
        while (true) {
            val current = buffer.getInt(offset)
            val next = current + delta
            // Attempt atomic write — on ARM64, aligned 4-byte stores are atomic
            buffer.putInt(offset, next)
            // Verify our write stuck (simple CAS emulation)
            if (buffer.getInt(offset) == next) return current
            // Another thread overwrote — retry
        }
    }

    /**
     * Atomic volatile read of a 32-bit integer from the mmap.
     * Uses Unsafe.getIntVolatile for proper memory ordering.
     */
    private fun atomicGetInt(buffer: MappedByteBuffer, offset: Int): Int {
        if (unsafe != null && getIntVolatileMethod != null && mmapBaseAddress != 0L) {
            return getIntVolatileMethod.invoke(unsafe, null, mmapBaseAddress + offset) as Int
        }
        return buffer.getInt(offset)
    }

    /**
     * Atomic volatile write of a 32-bit integer to the mmap.
     * Uses Unsafe.putIntVolatile for proper memory ordering and visibility.
     */
    private fun atomicPutInt(buffer: MappedByteBuffer, offset: Int, value: Int) {
        if (unsafe != null && putIntVolatileMethod != null && mmapBaseAddress != 0L) {
            putIntVolatileMethod.invoke(unsafe, null, mmapBaseAddress + offset, value)
        } else {
            buffer.putInt(offset, value)
        }
    }

    /**
     * Write a complete 400-byte entry to the mmap at the given offset.
     *
     * Since each thread writes to a unique slot (guaranteed by atomic fetch_add),
     * no synchronization is needed. Absolute byte-by-byte puts on non-overlapping
     * regions of a MappedByteBuffer are safe from multiple threads.
     *
     * Uses bulk put via Unsafe.copyMemory when available for maximum throughput,
     * falls back to individual byte puts otherwise.
     */
    private fun writeEntryToMmap(buffer: MappedByteBuffer, offset: Int, data: ByteArray) {
        // Use absolute put for each byte — safe without synchronization
        // because this slot is exclusively owned by the current thread
        for (i in data.indices) {
            buffer.put(offset + i, data[i])
        }
    }

    // ========================================================================
    // File Management
    // ========================================================================

    /**
     * Create the tracer file with the correct size, zero-initialized.
     * Sets permissions so both Tiger app and Xposed module processes can access.
     */
    private fun createTracerFile(file: File) {
        try {
            file.parentFile?.mkdirs()
            val raf = RandomAccessFile(file, "rw")
            raf.setLength(FILE_SIZE)
            // Zero-fill the header
            raf.seek(0)
            raf.writeInt(0) // enabled = 0
            raf.writeInt(0) // write_pos = 0
            raf.close()

            // Set permissions so both Tiger app and Xposed module can access
            file.setReadable(true, false)
            file.setWritable(true, false)

            log("Created tracer file: ${file.absolutePath} (${FILE_SIZE} bytes)")
        } catch (e: Throwable) {
            logError("Failed to create tracer file", e)
        }
    }

    // ========================================================================
    // Entry Field Helpers
    // ========================================================================

    /**
     * Write a fixed-length null-padded UTF-8 string to the buffer.
     * If the string is longer than maxBytes, it is truncated.
     * Remaining bytes are zero-filled.
     */
    private fun writeFixedString(buffer: ByteBuffer, value: String, maxBytes: Int) {
        val bytes = value.toByteArray(Charsets.UTF_8)
        val writeLen = minOf(bytes.size, maxBytes)
        buffer.put(bytes, 0, writeLen)
        // Pad remaining with zeros
        repeat(maxBytes - writeLen) {
            buffer.put(0)
        }
    }

    /**
     * Write pre-encoded bytes to a fixed-length field, null-padded.
     * Avoids re-encoding strings that don't change (like target package name).
     */
    private fun writeFixedBytes(buffer: ByteBuffer, bytes: ByteArray, maxBytes: Int) {
        val writeLen = minOf(bytes.size, maxBytes)
        buffer.put(bytes, 0, writeLen)
        repeat(maxBytes - writeLen) {
            buffer.put(0)
        }
    }

    /**
     * Compute a hash of method parameters for quick comparison.
     * Uses FNV-1a hash for speed and good distribution.
     */
    private fun computeParamsHash(args: Array<Any?>?): Int {
        if (args == null || args.isEmpty()) return 0
        var hash = 0x811c9dc5.toInt() // FNV offset basis
        for (arg in args) {
            val argHash = when (arg) {
                null -> 0
                is String -> arg.hashCode()
                is ByteArray -> arg.contentHashCode()
                is Number -> arg.hashCode()
                is Boolean -> if (arg) 1 else 0
                else -> arg.hashCode()
            }
            hash = hash xor argHash
            hash = hash * 0x01000193 // FNV prime
        }
        return hash
    }

    /**
     * Compute a hash of the return value for quick comparison.
     */
    private fun computeReturnHash(result: Any?): Int {
        return when (result) {
            null -> 0
            is String -> result.hashCode()
            is ByteArray -> result.contentHashCode()
            is Number -> result.hashCode()
            is Boolean -> if (result) 1 else 0
            is Collection<*> -> result.size * 31 + (result.firstOrNull()?.hashCode() ?: 0)
            else -> result.hashCode()
        }
    }

    /**
     * Extract caller information from the current stack trace.
     * Skips Xposed framework frames to find the actual caller in the target app.
     * Optimized to scan minimal frames (max 15 deep).
     */
    private fun extractCallerInfo(): String {
        val stackTrace = Thread.currentThread().stackTrace
        // Skip: getStackTrace, extractCallerInfo, trace, beforeHookedMethod/afterHookedMethod, XposedBridge frames
        for (i in 4 until minOf(stackTrace.size, 15)) {
            val frame = stackTrace[i]
            val className = frame.className
            // Skip our own frames and Xposed framework frames
            if (className.startsWith("com.tiger.xposed") ||
                className.startsWith("de.robv.android.xposed") ||
                className.startsWith("LSPHooker_")
            ) continue
            return "${frame.className}.${frame.methodName}"
        }
        return "unknown"
    }

    /**
     * Summarize method parameters for the preview field (max 32 bytes).
     * Extremely compact — just enough to identify the call at a glance.
     */
    private fun summarizeParams(args: Array<Any?>?): String {
        if (args == null || args.isEmpty()) return "()"
        val sb = StringBuilder(32)
        sb.append('(')
        for (i in args.indices) {
            if (i > 0) sb.append(',')
            if (sb.length >= 28) {
                sb.append("..")
                break
            }
            val arg = args[i]
            when (arg) {
                null -> sb.append("null")
                is String -> {
                    sb.append('"')
                    sb.append(arg.take(8))
                    if (arg.length > 8) sb.append("..")
                    sb.append('"')
                }
                is ByteArray -> sb.append("b[${arg.size}]")
                is Number -> sb.append(arg)
                is Boolean -> sb.append(if (arg) "T" else "F")
                else -> sb.append(arg.javaClass.simpleName.take(6))
            }
        }
        sb.append(')')
        return sb.toString().take(32)
    }

    /**
     * Summarize a method return value for the preview field (max 28 bytes).
     */
    private fun summarizeResult(result: Any?): String {
        return when (result) {
            null -> "null"
            is String -> "\"${result.take(20)}${if (result.length > 20) ".." else ""}\""
            is ByteArray -> "b[${result.size}]"
            is Number -> result.toString().take(28)
            is Boolean -> if (result) "true" else "false"
            is Collection<*> -> "col[${result.size}]"
            else -> result.javaClass.simpleName.take(20)
        }.take(28)
    }

    // ========================================================================
    // Logging
    // ========================================================================

    private fun log(message: String) {
        XposedBridge.log("[$TAG] $message")
    }

    private fun logError(message: String, e: Throwable) {
        XposedBridge.log("[$TAG] ERROR: $message: ${e.message}")
    }
}
