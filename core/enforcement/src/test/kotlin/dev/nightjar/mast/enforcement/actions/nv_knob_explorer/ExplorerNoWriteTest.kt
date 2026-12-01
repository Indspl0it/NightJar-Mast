package dev.nightjar.mast.enforcement.actions.nv_knob_explorer

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import org.junit.Test
import java.io.File

/** A static scan: no code of the explorer folder refers to a modem file change. */
class ExplorerNoWriteTest {
    @Test
    fun `no explorer source refers to a modem file write or delete`() {
        val folder = File(SOURCE_FOLDER)
        val sources = folder.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()

        assertWithMessage("the explorer sources must exist at $SOURCE_FOLDER").that(sources).isNotEmpty()
        for (file in sources) {
            val text = file.readText()
            for (pattern in FORBIDDEN) {
                assertWithMessage("${file.name} refers to ${pattern.pattern}").that(pattern.containsMatchIn(text))
                    .isFalse()
            }
        }
    }

    @Test
    fun `the scan finds a write reference when one is there`() {
        val sample = "store.write(path, bytes, ExpectPrev.Absent, txn, sha)"

        assertThat(FORBIDDEN.any { it.containsMatchIn(sample) }).isTrue()
    }

    private companion object {
        const val SOURCE_FOLDER: String = "src/main/kotlin/dev/nightjar/mast/enforcement/actions/nv_knob_explorer"

        val FORBIDDEN: List<Regex> = listOf(
            Regex("""\.write\s*\("""),
            Regex("""\.delete\s*\("""),
            Regex("""\bExpectPrev\b"""),
            Regex("""\bbackupSha256\b"""),
            Regex("""\bGuardedWriter\b""", RegexOption.IGNORE_CASE),
            Regex("""\befs2?_?(write|put|unlink|delete|mkdir|rename|rmdir)\b""", RegexOption.IGNORE_CASE),
            Regex("""\bEfsWrite\b|\bNvWrite\b""", RegexOption.IGNORE_CASE),
            Regex("""\bActionPlugin\b"""),
        )
    }
}
