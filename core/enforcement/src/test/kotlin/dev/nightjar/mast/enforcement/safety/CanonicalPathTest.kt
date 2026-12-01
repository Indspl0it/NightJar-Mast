package dev.nightjar.mast.enforcement.safety

import com.google.common.truth.Truth.assertThat
import org.junit.Test

class CanonicalPathTest {

    @Test
    fun `a canonical absolute path gives its parts`() {
        assertThat(CanonicalPath.parts("/a/b/c")).containsExactly("a", "b", "c").inOrder()
        assertThat(CanonicalPath.parts("/a")).containsExactly("a")
        assertThat(CanonicalPath.isCanonical("/a/b.c_d-e")).isTrue()
    }

    @Test
    fun `a path that cannot be compared gives no parts`() {
        val bad = listOf("", "/", "a/b", "/a//b", "/a/", "/a/./b", "/a/../b", "/a/b\u0000c", "//a", "..")
        for (path in bad) {
            assertThat(CanonicalPath.parts(path)).isNull()
            assertThat(CanonicalPath.isCanonical(path)).isFalse()
        }
    }
}
