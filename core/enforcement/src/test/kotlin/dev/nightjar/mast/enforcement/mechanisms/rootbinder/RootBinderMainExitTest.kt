package dev.nightjar.mast.enforcement.mechanisms.rootbinder

import com.google.common.truth.Truth.assertThat
import org.junit.Test
import java.io.IOException

/** A closed pipe is a normal end of the root helper, not a crash. */
class RootBinderMainExitTest {
    @Test
    fun `a broken pipe anywhere in the cause chain exits with 0`() {
        assertThat(RootBinderMain.exitCodeOf(IOException("write failed: EPIPE (Broken pipe)"))).isEqualTo(0)
        assertThat(RootBinderMain.exitCodeOf(RuntimeException(IllegalStateException(IOException("EPIPE"))))).isEqualTo(0)
    }

    @Test
    fun `any other error exits with 1`() {
        assertThat(RootBinderMain.exitCodeOf(IllegalStateException("bad"))).isEqualTo(1)
    }

    @Test
    fun `a cause loop ends`() {
        val a = RuntimeException("a")
        val b = RuntimeException("b", a)
        a.initCause(b)
        assertThat(RootBinderMain.exitCodeOf(a)).isEqualTo(1)
    }
}
