package dev.nightjar.mast.buildlogic.datasign

import com.google.common.truth.Truth.assertThat
import org.junit.Test
import java.io.File

class ExemptPatternsTest {
    private fun patterns(vararg lines: String) = ExemptPatterns.read(File.createTempFile("exempt", ".txt").apply {
        deleteOnExit()
        writeText(lines.joinToString("\n"))
    })

    @Test
    fun starAndQuestionMarkMatchAcrossFoldersAndCommentsAreIgnored() {
        val list = patterns("# comment", "", "licenses/*", "fonts/?.ttf")
        assertThat(ExemptPatterns.matches(list, "licenses/a/b.txt")).isTrue()
        assertThat(ExemptPatterns.matches(list, "fonts/a.ttf")).isTrue()
        assertThat(ExemptPatterns.matches(list, "fonts/ab.ttf")).isFalse()
        assertThat(ExemptPatterns.matches(list, "profiles/a.json")).isFalse()
    }

    @Test
    fun otherCharactersMatchOnlyThemselves() {
        val list = patterns("a.b(c)")
        assertThat(ExemptPatterns.matches(list, "a.b(c)")).isTrue()
        assertThat(ExemptPatterns.matches(list, "aXb(c)")).isFalse()
    }
}
