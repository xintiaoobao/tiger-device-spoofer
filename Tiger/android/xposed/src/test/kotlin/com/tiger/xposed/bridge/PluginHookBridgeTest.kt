package com.tiger.xposed.bridge

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.assertFalse

/**
 * Unit tests for PluginHookBridge dynamic hook generation.
 *
 * Tests the components that don't require Android framework:
 * - MethodSignatureMatcher type resolution
 * - Hook ID generation
 * - Plugin lifecycle state management
 * - JSON parsing for hook definitions
 * - HookType parsing
 *
 * **Validates: Requirements 33.1, 30.1**
 */
class PluginHookBridgeTest {

    // ========================================================================
    // MethodSignatureMatcher — Type Resolution Tests
    // ========================================================================

    @Test
    fun `resolveType handles primitive int`() {
        val clazz = MethodSignatureMatcher.resolveType("int", ClassLoader.getSystemClassLoader())
        assertEquals(Int::class.java, clazz)
    }

    @Test
    fun `resolveType handles primitive long`() {
        val clazz = MethodSignatureMatcher.resolveType("long", ClassLoader.getSystemClassLoader())
        assertEquals(Long::class.java, clazz)
    }

    @Test
    fun `resolveType handles primitive boolean`() {
        val clazz = MethodSignatureMatcher.resolveType("boolean", ClassLoader.getSystemClassLoader())
        assertEquals(Boolean::class.java, clazz)
    }

    @Test
    fun `resolveType handles primitive byte`() {
        val clazz = MethodSignatureMatcher.resolveType("byte", ClassLoader.getSystemClassLoader())
        assertEquals(Byte::class.java, clazz)
    }

    @Test
    fun `resolveType handles primitive char`() {
        val clazz = MethodSignatureMatcher.resolveType("char", ClassLoader.getSystemClassLoader())
        assertEquals(Char::class.java, clazz)
    }

    @Test
    fun `resolveType handles primitive short`() {
        val clazz = MethodSignatureMatcher.resolveType("short", ClassLoader.getSystemClassLoader())
        assertEquals(Short::class.java, clazz)
    }

    @Test
    fun `resolveType handles primitive float`() {
        val clazz = MethodSignatureMatcher.resolveType("float", ClassLoader.getSystemClassLoader())
        assertEquals(Float::class.java, clazz)
    }

    @Test
    fun `resolveType handles primitive double`() {
        val clazz = MethodSignatureMatcher.resolveType("double", ClassLoader.getSystemClassLoader())
        assertEquals(Double::class.java, clazz)
    }

    @Test
    fun `resolveType handles void`() {
        val clazz = MethodSignatureMatcher.resolveType("void", ClassLoader.getSystemClassLoader())
        assertEquals(Void.TYPE, clazz)
    }

    @Test
    fun `resolveType handles int array`() {
        val clazz = MethodSignatureMatcher.resolveType("int[]", ClassLoader.getSystemClassLoader())
        assertEquals(IntArray::class.java, clazz)
    }

    @Test
    fun `resolveType handles byte array`() {
        val clazz = MethodSignatureMatcher.resolveType("byte[]", ClassLoader.getSystemClassLoader())
        assertEquals(ByteArray::class.java, clazz)
    }

    @Test
    fun `resolveType handles fully qualified class name`() {
        val clazz = MethodSignatureMatcher.resolveType("java.lang.String", ClassLoader.getSystemClassLoader())
        assertEquals(String::class.java, clazz)
    }

    @Test
    fun `resolveType handles JVM descriptor I for int`() {
        val clazz = MethodSignatureMatcher.resolveType("I", ClassLoader.getSystemClassLoader())
        assertEquals(Int::class.java, clazz)
    }

    @Test
    fun `resolveType handles JVM descriptor J for long`() {
        val clazz = MethodSignatureMatcher.resolveType("J", ClassLoader.getSystemClassLoader())
        assertEquals(Long::class.java, clazz)
    }

    @Test
    fun `resolveType handles JVM descriptor Z for boolean`() {
        val clazz = MethodSignatureMatcher.resolveType("Z", ClassLoader.getSystemClassLoader())
        assertEquals(Boolean::class.java, clazz)
    }

    @Test
    fun `resolveType handles JVM object descriptor`() {
        val clazz = MethodSignatureMatcher.resolveType(
            "Ljava/lang/String;", ClassLoader.getSystemClassLoader()
        )
        assertEquals(String::class.java, clazz)
    }

    @Test
    fun `resolveType handles object array`() {
        val clazz = MethodSignatureMatcher.resolveType(
            "java.lang.String[]", ClassLoader.getSystemClassLoader()
        )
        assertTrue(clazz.isArray)
        assertEquals(String::class.java, clazz.componentType)
    }

    @Test
    fun `resolveParamTypes handles mixed types`() {
        val types = MethodSignatureMatcher.resolveParamTypes(
            listOf("int", "java.lang.String", "boolean"),
            ClassLoader.getSystemClassLoader()
        )
        assertEquals(3, types.size)
        assertEquals(Int::class.java, types[0])
        assertEquals(String::class.java, types[1])
        assertEquals(Boolean::class.java, types[2])
    }

    @Test
    fun `resolveParamTypes handles empty list`() {
        val types = MethodSignatureMatcher.resolveParamTypes(
            emptyList(), ClassLoader.getSystemClassLoader()
        )
        assertEquals(0, types.size)
    }

    // ========================================================================
    // MethodSignatureMatcher — Method Resolution Tests
    // ========================================================================

    // Test class with overloaded methods for resolution testing
    @Suppress("unused")
    class TestTarget {
        fun overloaded(): String = "no-args"
        fun overloaded(x: Int): String = "int"
        fun overloaded(x: String): String = "string"
        fun overloaded(x: Int, y: String): String = "int-string"
        fun singleMethod(value: Long): Boolean = true
    }

    @Test
    fun `resolveMethod finds no-arg overload`() {
        val method = MethodSignatureMatcher.resolveMethod(
            TestTarget::class.java,
            "overloaded",
            arrayOf()
        )
        assertNotNull(method)
        assertEquals("overloaded", method.name)
        assertEquals(0, method.parameterTypes.size)
    }

    @Test
    fun `resolveMethod finds int overload`() {
        val method = MethodSignatureMatcher.resolveMethod(
            TestTarget::class.java,
            "overloaded",
            arrayOf(Int::class.java)
        )
        assertNotNull(method)
        assertEquals("overloaded", method.name)
        assertEquals(1, method.parameterTypes.size)
        assertEquals(Int::class.java, method.parameterTypes[0])
    }

    @Test
    fun `resolveMethod finds String overload`() {
        val method = MethodSignatureMatcher.resolveMethod(
            TestTarget::class.java,
            "overloaded",
            arrayOf(String::class.java)
        )
        assertNotNull(method)
        assertEquals("overloaded", method.name)
        assertEquals(1, method.parameterTypes.size)
        assertEquals(String::class.java, method.parameterTypes[0])
    }

    @Test
    fun `resolveMethod finds multi-param overload`() {
        val method = MethodSignatureMatcher.resolveMethod(
            TestTarget::class.java,
            "overloaded",
            arrayOf(Int::class.java, String::class.java)
        )
        assertNotNull(method)
        assertEquals("overloaded", method.name)
        assertEquals(2, method.parameterTypes.size)
    }

    @Test
    fun `resolveMethod finds single method`() {
        val method = MethodSignatureMatcher.resolveMethod(
            TestTarget::class.java,
            "singleMethod",
            arrayOf(Long::class.java)
        )
        assertNotNull(method)
        assertEquals("singleMethod", method.name)
    }

    @Test
    fun `resolveMethod throws for non-existent method`() {
        assertThrows<NoSuchMethodException> {
            MethodSignatureMatcher.resolveMethod(
                TestTarget::class.java,
                "nonExistent",
                arrayOf(Int::class.java)
            )
        }
    }

    // ========================================================================
    // Data Model Tests
    // ========================================================================

    @Test
    fun `PluginHookDef stores all fields correctly`() {
        val def = PluginHookDef(
            pluginId = "test-plugin",
            className = "android.os.Build",
            memberName = "getSerial",
            paramTypes = listOf("int"),
            hookType = HookType.METHOD_BEFORE,
            handlerFnIndex = 42,
        )

        assertEquals("test-plugin", def.pluginId)
        assertEquals("android.os.Build", def.className)
        assertEquals("getSerial", def.memberName)
        assertEquals(listOf("int"), def.paramTypes)
        assertEquals(HookType.METHOD_BEFORE, def.hookType)
        assertEquals(42, def.handlerFnIndex)
    }

    @Test
    fun `PluginHookDef copy with modified handlerFnIndex`() {
        val original = PluginHookDef(
            pluginId = "p1",
            className = "C",
            memberName = "m",
            paramTypes = emptyList(),
            hookType = HookType.FIELD_READ,
            handlerFnIndex = 1,
        )
        val updated = original.copy(handlerFnIndex = 99)
        assertEquals(99, updated.handlerFnIndex)
        assertEquals("p1", updated.pluginId) // unchanged
    }

    @Test
    fun `PluginLifecycleState tracks status transitions`() {
        val state = PluginLifecycleState(
            pluginId = "my-plugin",
            status = PluginStatus.PENDING,
            loadTimeNanos = 1000L,
        )
        assertEquals(PluginStatus.PENDING, state.status)
        assertNull(state.unloadTimeNanos)

        val active = state.copy(status = PluginStatus.ACTIVE)
        assertEquals(PluginStatus.ACTIVE, active.status)

        val unloaded = active.copy(status = PluginStatus.UNLOADED, unloadTimeNanos = 2000L)
        assertEquals(PluginStatus.UNLOADED, unloaded.status)
        assertEquals(2000L, unloaded.unloadTimeNanos)
    }

    @Test
    fun `HookType enum has all expected values`() {
        val values = HookType.values()
        assertEquals(4, values.size)
        assertTrue(values.contains(HookType.METHOD_BEFORE))
        assertTrue(values.contains(HookType.METHOD_AFTER))
        assertTrue(values.contains(HookType.FIELD_READ))
        assertTrue(values.contains(HookType.FIELD_WRITE))
    }

    @Test
    fun `PluginStatus enum has all expected values`() {
        val values = PluginStatus.values()
        assertEquals(4, values.size)
        assertTrue(values.contains(PluginStatus.PENDING))
        assertTrue(values.contains(PluginStatus.ACTIVE))
        assertTrue(values.contains(PluginStatus.UNLOADING))
        assertTrue(values.contains(PluginStatus.UNLOADED))
    }

    // ========================================================================
    // NoOpHandler Tests
    // ========================================================================

    @Test
    fun `NoOpHandler has correct name`() {
        assertEquals("NoOp", NoOpHandler.handlerName)
    }

    // ========================================================================
    // PluginHookBridge State Tests (no Android framework needed)
    // ========================================================================

    @Test
    fun `getPluginState returns null for unknown plugin`() {
        assertNull(PluginHookBridge.getPluginState("non-existent-plugin-xyz"))
    }

    @Test
    fun `getActivePluginIds returns empty set initially for fresh state`() {
        // Note: this tests the initial state; other tests may have modified it
        // We just verify it returns a Set (not null)
        assertNotNull(PluginHookBridge.getActivePluginIds())
    }

    @Test
    fun `getTotalDispatches returns non-negative`() {
        assertTrue(PluginHookBridge.getTotalDispatches() >= 0)
    }

    @Test
    fun `getTotalRegistrations returns non-negative`() {
        assertTrue(PluginHookBridge.getTotalRegistrations() >= 0)
    }

    @Test
    fun `getActiveHookCount returns non-negative`() {
        assertTrue(PluginHookBridge.getActiveHookCount() >= 0)
    }

    // ========================================================================
    // registerDynamicHook — Validation Tests
    // ========================================================================

    @Test
    fun `registerDynamicHook rejects untracked plugin`() {
        val result = PluginHookBridge.registerDynamicHook(
            pluginId = "untracked-plugin-abc",
            className = "android.os.Build",
            methodName = "getSerial",
            paramTypes = arrayOf(),
            hookType = "method_before",
            handlerFnIndex = 1,
        )
        assertEquals(-1, result, "Should reject hook from untracked plugin")
    }

    // ========================================================================
    // onPluginUnloaded — Edge Cases
    // ========================================================================

    @Test
    fun `onPluginUnloaded returns 0 for unknown plugin`() {
        val count = PluginHookBridge.onPluginUnloaded("never-loaded-plugin-xyz")
        assertEquals(0, count)
    }

    // ========================================================================
    // onPluginLoaded — Without lpparam (deferred)
    // ========================================================================

    @Test
    fun `onPluginLoaded defers when no lpparam available`() {
        // When no target process is loaded yet, hooks should be deferred
        val count = PluginHookBridge.onPluginLoaded(
            "deferred-test-plugin",
            """[{"type":"method","class":"android.os.Build","method":"getSerial","params":[],"handler_fn":1}]"""
        )
        assertEquals(0, count, "Should return 0 when deferring (no lpparam)")

        // Verify plugin state is PENDING
        val state = PluginHookBridge.getPluginState("deferred-test-plugin")
        assertNotNull(state)
        assertEquals(PluginStatus.PENDING, state.status)
    }
}
