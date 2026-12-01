package dev.nightjar.mast.app.strictmode

import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.Test

class DebugStrictModeTest {

    private fun frame(className: String) = StackTraceElement(className, "run", "X.kt", 1)

    @Test
    fun aReadFromNightJarCodeIsFromTheApp() {
        val stack = arrayOf(
            frame("java.io.File"),
            frame("dev.nightjar.mast.store.SomeReader"),
            frame("android.os.Looper"),
        )
        assertTrue(DebugStrictMode.fromApp(stack))
    }

    @Test
    fun aReadFromOemFrameworkCodeIsNotFromTheApp() {
        val stack = arrayOf(
            frame("java.io.File"),
            frame("com.oplus.uifirst.Utils"),
            frame("android.os.Binder"),
        )
        assertFalse(DebugStrictMode.fromApp(stack))
    }

    @Test
    fun theStrictModeListenerItselfDoesNotCount() {
        val stack = arrayOf(
            frame("com.oplus.uifirst.Utils"),
            frame("dev.nightjar.mast.app.strictmode.DebugStrictMode\$arm\$1"),
        )
        assertFalse(DebugStrictMode.fromApp(stack))
    }
}
