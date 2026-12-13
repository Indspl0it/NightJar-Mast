package dev.nightjar.mast.hook.host

import com.google.common.truth.Truth.assertThat
import org.junit.After
import org.junit.Test
import java.net.URLClassLoader

/** The framework flag that the module entry sets in the app's own copy of the class. */
class HookFrameworkTest {
    @After
    fun reset() {
        HookFramework.setForTest(false)
    }

    @Test
    fun theFlagIsClearUntilTheModuleEntryMarksIt() {
        assertThat(HookFramework.loadedInThisProcess()).isFalse()

        assertThat(HookFramework.markIn(HookFramework::class.java.classLoader!!)).isTrue()

        assertThat(HookFramework.loadedInThisProcess()).isTrue()
    }

    @Test
    fun theMarkReachesTheCopyOfTheGivenClassLoaderOnly() {
        // The framework loads the module classes in a second class loader. The mark must reach the
        // copy that the app's class loader holds, not the copy of the caller.
        val classes = HookFramework::class.java.protectionDomain!!.codeSource.location
        val stdlib = Unit::class.java.protectionDomain!!.codeSource.location
        URLClassLoader(arrayOf(classes, stdlib), ClassLoader.getSystemClassLoader().parent).use { appLoader ->
            assertThat(HookFramework.markIn(appLoader)).isTrue()

            val appCopy = appLoader.loadClass(HookFramework.CLASS_NAME)
            assertThat(appCopy).isNotSameInstanceAs(HookFramework::class.java)
            val field = appCopy.getDeclaredField(HookFramework.FIELD_NAME).apply { isAccessible = true }
            assertThat(field.getBoolean(null)).isTrue()
            assertThat(HookFramework.loadedInThisProcess()).isFalse()
        }
    }

    @Test
    fun aClassLoaderWithoutTheClassIsRefusedWithoutThrowing() {
        URLClassLoader(arrayOf(), ClassLoader.getSystemClassLoader().parent).use { empty ->
            assertThat(HookFramework.markIn(empty)).isFalse()
        }
        assertThat(HookFramework.loadedInThisProcess()).isFalse()
    }
}
