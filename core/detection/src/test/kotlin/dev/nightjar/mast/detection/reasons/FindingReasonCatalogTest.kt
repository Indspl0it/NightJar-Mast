package dev.nightjar.mast.detection.reasons

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import dev.nightjar.mast.detection.analyzers.crash_correlator.CrashCorrelatorAnalyzer
import dev.nightjar.mast.detection.analyzers.pipeline_health.PipelineHealthAnalyzer
import org.junit.Test

/**
 * The catalog covers every reason that a bundled analyzer can make, and every line it names is
 * a real string of the right shape. A new reason without a line fails here.
 */
class FindingReasonCatalogTest {

    @Test
    fun `every reason of every bundled descriptor has a line`() {
        assertThat(ReasonTestSupport.signalReasons).isNotEmpty()
        val missing = ReasonTestSupport.signalReasons - FindingReasonCatalog.reasons
        assertWithMessage("Reasons without a line").that(missing).isEmpty()
    }

    @Test
    fun `every reason that an analyzer class declares has a line`() {
        val declared = CrashCorrelatorAnalyzer.REASONS + PipelineHealthAnalyzer.REASONS
        assertThat(declared).isNotEmpty()
        assertThat(FindingReasonCatalog.reasons).containsAtLeastElementsIn(declared)
    }

    @Test
    fun `the catalog has no reason that no descriptor lists`() {
        val stale = FindingReasonCatalog.reasons - ReasonTestSupport.signalReasons
        assertWithMessage("Catalog entries for reasons that do not exist").that(stale).isEmpty()
    }

    @Test
    fun `no two descriptors use one reason key`() {
        val keys = ReasonTestSupport.descriptors.flatMap { d -> d.signals.map { it.key } }
        val repeated = keys.groupingBy { it }.eachCount().filterValues { it > 1 }.keys
        assertWithMessage("Reason keys that two analyzers use").that(repeated).isEmpty()
    }

    @Test
    fun `every line names a string that exists`() {
        for (reason in FindingReasonCatalog.reasons) {
            val line = FindingReasonCatalog.lineOf(reason)!!
            for (key in listOfNotNull(line.withArgs, line.plain)) {
                assertWithMessage("$reason: string $key").that(ReasonTestSupport.strings).containsKey(key)
            }
        }
        assertThat(ReasonTestSupport.strings).containsKey(FindingReasonCatalog.UNKNOWN_KEY)
    }

    @Test
    fun `a line with arguments has a placeholder and a plain line has none`() {
        for (reason in FindingReasonCatalog.reasons) {
            val line = FindingReasonCatalog.lineOf(reason)!!
            line.withArgs?.let {
                val text = ReasonTestSupport.strings.getValue(it)
                assertWithMessage("$reason: $it").that(ReasonTestSupport.placeholderCount(text)).isAtLeast(1)
            }
            line.plain?.let {
                val text = ReasonTestSupport.strings.getValue(it)
                assertWithMessage("$reason: $it").that(ReasonTestSupport.placeholderCount(text)).isEqualTo(0)
            }
        }
    }

    @Test
    fun `the lines that this module owns follow the text rules`() {
        val own = ReasonTestSupport.strings.filterKeys { it.startsWith("finding_reason_") }
        assertThat(own).isNotEmpty()
        for ((key, text) in own) {
            assertWithMessage("$key is not blank").that(text.isNotBlank()).isTrue()
            assertWithMessage("$key has no question mark: $text").that(text).doesNotContain("?")
            assertWithMessage("$key has no semicolon: $text").that(text).doesNotContain(";")
            assertWithMessage("$key has no phone maker term: $text").that(text.lowercase()).doesNotContain("phone maker")
            assertWithMessage("$key is one fact: $text").that(text).doesNotContain(". ")
            val words = text.trim().split(Regex("\\s+")).size
            assertWithMessage("$key has at most $MAX_WORDS words: $text").that(words).isAtMost(MAX_WORDS)
            assertWithMessage("$key is a terse line without a full stop: $text").that(text.trim()).doesNotMatch(".*\\.$")
            assertWithMessage("$key does not narrate: $text").that(text).doesNotContain("NightJar noted")
            assertWithMessage("$key does not narrate: $text").that(text).doesNotContain("NightJar noticed")
        }
    }

    private companion object {
        const val MAX_WORDS = 12
    }
}
