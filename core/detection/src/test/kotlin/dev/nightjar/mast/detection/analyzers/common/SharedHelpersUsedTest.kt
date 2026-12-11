package dev.nightjar.mast.detection.analyzers.common

import com.google.common.truth.Truth.assertWithMessage
import org.junit.Test
import java.io.File

/**
 * The Kotlin analyzers use the shared helpers of [AnalyzerSupport] and keep no copies of them. A
 * copy drifts: two analyzers then rank an unknown confidence or clamp a time in different ways.
 */
class SharedHelpersUsedTest {

    private val copies = listOf(
        Regex("""fun\s+clusterKeyOf\s*\("""),
        Regex("""fun\s+saturating(Sub|Add)\s*\("""),
        Regex("""fun\s+rank\s*\(\s*confidence\s*:\s*Confidence\s*\)"""),
    )

    @Test
    fun `no analyzer outside the common folder keeps its own copy of a shared helper`() {
        val root = listOf(File(ANALYZERS), File("core/detection/$ANALYZERS")).first { it.isDirectory }
        val sources = root.walkTopDown()
            .filter { it.isFile && it.extension == "kt" && it.parentFile?.name != "common" }
            .toList()
        assertWithMessage("analyzer sources").that(sources).isNotEmpty()
        val found = sources.flatMap { file ->
            val text = file.readText()
            copies.filter { it.containsMatchIn(text) }.map { "${file.parentFile?.name}/${file.name}: ${it.pattern}" }
        }
        assertWithMessage("helper copies").that(found).isEmpty()
    }

    @Test
    fun `an unknown confidence ranks below low`() {
        assertWithMessage("unspecified").that(AnalyzerSupport.rank(nightjar.contract.v1.Confidence.CONFIDENCE_UNSPECIFIED))
            .isLessThan(AnalyzerSupport.rank(nightjar.contract.v1.Confidence.CONFIDENCE_LOW))
    }

    private companion object {
        const val ANALYZERS = "src/main/kotlin/dev/nightjar/mast/detection/analyzers"
    }
}
