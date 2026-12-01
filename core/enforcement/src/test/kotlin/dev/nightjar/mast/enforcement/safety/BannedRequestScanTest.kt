package dev.nightjar.mast.enforcement.safety

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import org.junit.Test
import java.io.File

/**
 * A static scan of the main code of this module: no class may build or name the banned bridge
 * request. The one banned request is a write of the IMEI NV item. The bridge writer holds the ban;
 * this module only passes its refusal on.
 *
 * Comments are removed before the scan, so text that explains a ban does not count. Tests are not scanned.
 */
class BannedRequestScanTest {

    @Test
    fun `no main class of the enforcement module names a banned bridge request`() {
        val root = sourceRoot()
        val files = root.walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .toList()
        assertWithMessage("Kotlin files found under $root").that(files.size).isAtLeast(MIN_FILES)

        val hits = files.flatMap { file ->
            val code = stripComments(file.readText())
            BANNED.mapNotNull { (name, pattern) ->
                pattern.find(code)?.let { "${file.relativeTo(root).invariantSeparatorsPath}: $name (${it.value})" }
            }
        }

        assertWithMessage("banned bridge requests in main code").that(hits).isEmpty()
    }

    @Test
    fun `the scan finds each banned request in a sample`() {
        val samples = mapOf(
            "imei write" to "setImei(value)",
            "imei item" to "nv.write(\"/nv/num/550\", value)",
        )
        for ((name, sample) in samples) {
            val found = BANNED.any { (_, pattern) -> pattern.containsMatchIn(stripComments(sample)) }
            assertWithMessage(name).that(found).isTrue()
        }
    }

    @Test
    fun `comments do not count`() {
        val open = "/" + "*"
        val close = "*" + "/"
        val code = "// never set_imei\nval a = 1 $open no write_imei here $close\n$open* No /nv/num/550. $close\nval b = 2"

        assertThat(BANNED.none { (_, pattern) -> pattern.containsMatchIn(stripComments(code)) }).isTrue()
    }

    private fun sourceRoot(): File {
        // Gradle runs unit tests in the module folder. Also accept the repository root.
        val candidates = listOf(File(MODULE_SOURCES), File("core/enforcement/$MODULE_SOURCES"))
        return candidates.firstOrNull { it.isDirectory }
            ?: error("The main sources were not found from ${File(".").absolutePath}")
    }

    private companion object {
        const val MODULE_SOURCES: String = "src/main/kotlin"
        const val MIN_FILES: Int = 10

        val BANNED: List<Pair<String, Regex>> = listOf(
            "imei write" to Regex("(?i)(set|write|change)_?imei"),
            "imei item" to Regex("/nv/num/0*550\\b|/nvm/0*550\\b"),
        )

        /**
         * Removes line comments and block comments. A `//` inside a string such as a URL also
         * starts a "comment" here; that can only hide text, and main code in this module has no
         * URL that holds a banned word.
         */
        fun stripComments(code: String): String =
            code.replace(Regex("(?s)/\\*.*?\\*/"), " ").replace(Regex("//[^\n]*"), " ")
    }
}
