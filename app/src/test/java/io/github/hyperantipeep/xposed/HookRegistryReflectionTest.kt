package io.github.hyperantipeep.xposed

import android.os.Process
import io.github.hyperantipeep.xposed.hooks.SystemServerHooks
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HookRegistryReflectionTest {

    private open class BaseSample {
        @Suppress("unused")
        private var hiddenFlag: Boolean = false

        @Suppress("unused")
        protected fun inheritedMethod(code: Int): String = "base:$code"
    }

    private class ChildSample : BaseSample() {
        @Suppress("unused")
        private val childValue: String = "hyper"

        @Suppress("unused")
        private fun overloaded(a: Int): Int = a

        @Suppress("unused")
        private fun overloaded(a: Int, b: String): String = "$a:$b"
    }

    @Test
    fun reflectionHelpersWalkSuperclassAndReadWriteFields() {
        val sample = ChildSample()

        val inherited = HookRegistry.findMethod(ChildSample::class.java, "inheritedMethod", Int::class.javaPrimitiveType!!)
        assertNotNull(inherited)
        assertEquals("base:7", inherited!!.invoke(sample, 7))

        val arity2 = HookRegistry.findMethodByArity(ChildSample::class.java, "overloaded", 2)
        assertNotNull(arity2)
        assertEquals("3:ok", arity2!!.invoke(sample, 3, "ok"))

        assertEquals(2, HookRegistry.findAllMethodsByName(ChildSample::class.java, "overloaded").size)

        assertEquals(false, HookRegistry.getFieldValue(sample, "hiddenFlag"))
        assertTrue(HookRegistry.setFieldValue(sample, "hiddenFlag", true))
        assertEquals(true, HookRegistry.getFieldValue(sample, "hiddenFlag"))
        assertEquals("hyper", HookRegistry.getFieldValueByPredicate(sample) { it.type == String::class.java })
    }

    @Test
    fun systemServerBridgeAllowsOnlyPrivilegedUids() {
        assertTrue(SystemServerHooks.isPrivilegedCallerUid(Process.SYSTEM_UID))
        assertTrue(SystemServerHooks.isPrivilegedCallerUid(Process.PHONE_UID))
        assertTrue(SystemServerHooks.isPrivilegedCallerUid(Process.ROOT_UID))
        assertFalse(SystemServerHooks.isPrivilegedCallerUid(10_234))
        assertFalse(SystemServerHooks.isPrivilegedCallerUid(-1))
    }
}
