package dev.nightjar.mast.detection.reasons

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import dev.nightjar.mast.core.api.analyzer.descriptor.AnalyzerDescriptor
import dev.nightjar.mast.core.api.finding.FindingFormatArg
import java.util.Locale
import org.junit.Test

class FindingReasonResolverTest {

    private val resolver = FindingReasonResolver(ReasonTestSupport.source, locale = { Locale.ENGLISH })

    private fun descriptor(id: String): AnalyzerDescriptor = ReasonTestSupport.descriptors.first { it.id == id }

    /** Arguments that fit [template]: a token for each text placeholder, a count for each number. */
    private fun argsFor(template: String): List<FindingFormatArg> {
        val placeholders = Regex("%(?:([0-9]+)\\$)?[-#+ 0,(]*[0-9]*(?:\\.[0-9]+)?([sSdfeEgG])").findAll(template).toList()
        return placeholders.mapIndexed { i, m ->
            val index = m.groupValues[1].toIntOrNull() ?: (i + 1)
            index to if (m.groupValues[2].lowercase() == "d") FindingFormatArg.Count(7) else FindingFormatArg.Token("abc")
        }.sortedBy { it.first }.map { it.second }
    }

    @Test
    fun `every reason of every bundled analyzer renders its own line, with and without arguments`() {
        for (reason in ReasonTestSupport.signalReasons) {
            val line = FindingReasonCatalog.lineOf(reason)!!
            val withArgs = line.withArgs?.let { argsFor(ReasonTestSupport.strings.getValue(it)) }.orEmpty()
            for (args in listOf(withArgs, emptyList())) {
                val text = resolver.resolve(reason, args)
                assertWithMessage("$reason with ${args.size} arguments").that(text.origin)
                    .isEqualTo(ReasonTextOrigin.REASON_LINE)
                assertWithMessage("$reason: $text").that(text.text).isNotEmpty()
                assertWithMessage("$reason has no open placeholder: ${text.text}").that(text.text).doesNotContain("%")
                assertWithMessage("$reason does not show its key: ${text.text}").that(text.text).doesNotContain(reason)
            }
        }
    }

    @Test
    fun `a line with arguments puts the values in`() {
        val text = resolver.resolve("restart_unseen", listOf(FindingFormatArg.Count(3)))
        assertThat(text.text).isEqualTo("Modem restarts while NightJar was not running: 3")
        assertThat(text.origin).isEqualTo(ReasonTextOrigin.REASON_LINE)
    }

    @Test
    fun `the arguments of the weaker cipher line keep their order`() {
        val args = listOf(FindingFormatArg.Token("A5_3"), FindingFormatArg.Token("A5_1"))
        assertThat(resolver.resolve("weaker_2g_cipher", args).text).isEqualTo("Cipher downgrade: A5/3 to A5/1")
    }

    @Test
    fun `the removed reasons are not in the catalog`() {
        for (removed in listOf("weaker_4g_cipher", "no_service_good_signal", "denied_reject_not_seen")) {
            assertWithMessage(removed).that(FindingReasonCatalog.lineOf(removed)).isNull()
        }
    }

    @Test
    fun `a token with a label shows the label, never the code word`() {
        assertThat(resolver.resolve("forwarding_changed", listOf(FindingFormatArg.Token("CFNRY"))).text)
            .isEqualTo("Call forwarding changed: no reply")
        val position = listOf(FindingFormatArg.Count(1200), FindingFormatArg.Token("gnss"))
        assertThat(resolver.resolve("position_disagreement", position).text)
            .isEqualTo("Position mismatch: 1200 m (network vs GNSS)")
        val wifi = listOf(FindingFormatArg.Count(80), FindingFormatArg.Token("wifi"))
        assertThat(resolver.resolve("position_disagreement", wifi).text)
            .isEqualTo("Position mismatch: 80 m (network vs Wi-Fi)")
        val cipher = listOf(FindingFormatArg.Token("A5_3"), FindingFormatArg.Token("UNKNOWN"))
        assertThat(resolver.resolve("weaker_2g_cipher", cipher).text)
            .isEqualTo("Cipher downgrade: A5/3 to unknown")
    }

    @Test
    fun `a token label never fills a number placeholder`() {
        // position_disagreement wants a number first. A token there does not fit, so the plain line shows.
        val wrong = listOf(FindingFormatArg.Token("gnss"), FindingFormatArg.Token("wifi"))
        assertThat(resolver.resolve("position_disagreement", wrong).text)
            .isEqualTo("Position mismatch: network vs other source")
    }

    @Test
    fun `every token label has a key that a token can make`() {
        val labels = ReasonTestSupport.strings.filterKeys { it.startsWith(FindingReasonResolver.TOKEN_KEY_PREFIX) }
        assertThat(labels).isNotEmpty()
        for ((key, text) in labels) {
            assertWithMessage("$key is lower case").that(key).matches("[a-z0-9_]+")
            assertWithMessage("$key is not blank").that(text.isNotBlank()).isTrue()
        }
    }

    @Test
    fun `arguments that do not fit give the plain line`() {
        // restart_unseen wants one count. A token, two values or none must not throw or show a placeholder.
        val wrong = listOf(
            listOf(FindingFormatArg.Token("abc")),
            listOf(FindingFormatArg.Count(1), FindingFormatArg.Count(2)),
            emptyList(),
        )
        for (args in wrong) {
            assertThat(resolver.resolve("restart_unseen", args).text)
                .isEqualTo("Modem restart: while NightJar was not running")
        }
    }

    @Test
    fun `a reason with an optional argument gives both lines`() {
        assertThat(resolver.resolve("dereg_good_radio", listOf(FindingFormatArg.Count(11))).text)
            .isEqualTo("Cause code 11")
        assertThat(resolver.resolve("dereg_good_radio").text).isEqualTo("Cause omitted")
    }

    @Test
    fun `a line without placeholders ignores extra arguments`() {
        val text = resolver.resolve("dereg_good_radio_suspect_cell", listOf(FindingFormatArg.Count(11)))
        assertThat(text.text).isEqualTo("Tower is part of an open suspect-tower alert")
    }

    @Test
    fun `an unknown reason gives the neutral line and never its key`() {
        for (key in listOf("not_a_reason", "", "  ", "%1\$s", "%", "restart_self\u0000")) {
            val text = resolver.resolve(key)
            assertThat(text.origin).isEqualTo(ReasonTextOrigin.FALLBACK)
            assertThat(text.text).isEqualTo(ReasonTestSupport.strings.getValue(FindingReasonCatalog.UNKNOWN_KEY))
        }
    }

    @Test
    fun `an unknown reason of a known analyzer uses the analyzer summary, then its title`() {
        val crash = descriptor("crash_correlator")
        val find = { id: String, _: Int -> crash.takeIf { id == "crash_correlator" } }
        val withDescriptor = FindingReasonResolver(ReasonTestSupport.source, find, locale = { Locale.ENGLISH })
        // The summary of this analyzer has a placeholder, so the title is the next step.
        val text = withDescriptor.resolve("future_reason", emptyList(), "crash_correlator", crash.version)
        assertThat(text.origin).isEqualTo(ReasonTextOrigin.ANALYZER)
        assertThat(text.text).isEqualTo("Modem restart")

        val plainSummary = descriptor("null_cipher")
        val find2 = { _: String, _: Int -> plainSummary }
        val second = FindingReasonResolver(ReasonTestSupport.source, find2, locale = { Locale.ENGLISH })
        assertThat(second.resolve("future_reason", emptyList(), "null_cipher", 1).text)
            .isEqualTo(ReasonTestSupport.strings.getValue("null_cipher_summary"))
    }

    @Test
    fun `an unknown analyzer gives the neutral line`() {
        val withDescriptor = FindingReasonResolver(ReasonTestSupport.source, { _, _ -> null }, locale = { Locale.ENGLISH })
        assertThat(withDescriptor.resolve("future_reason", emptyList(), "gone", 9).origin)
            .isEqualTo(ReasonTextOrigin.FALLBACK)
    }

    @Test
    fun `a source that has no strings gives the built-in neutral text`() {
        val empty = FindingReasonResolver({ null }, locale = { Locale.ENGLISH })
        assertThat(empty.resolve("restart_self")).isEqualTo(
            ReasonText(FindingReasonResolver.NEUTRAL_TEXT, ReasonTextOrigin.FALLBACK),
        )
        assertThat(empty.resolve("not_a_reason").text).isEqualTo(FindingReasonResolver.NEUTRAL_TEXT)
    }

    @Test
    fun `a blank string gives the next step`() {
        val blank = FindingReasonResolver(
            { key -> if (key == "crash_correlator_reason_self") "  " else ReasonTestSupport.strings[key] },
            locale = { Locale.ENGLISH },
        )
        assertThat(blank.resolve("restart_self").origin).isEqualTo(ReasonTextOrigin.FALLBACK)
    }

    @Test
    fun `a source or descriptor lookup that throws gives the neutral text`() {
        val throwingSource = FindingReasonResolver({ error("Resources are gone.") }, locale = { Locale.ENGLISH })
        assertThat(throwingSource.resolve("restart_self").origin).isEqualTo(ReasonTextOrigin.FALLBACK)
        assertThat(throwingSource.resolve("restart_self").text).isEqualTo(FindingReasonResolver.NEUTRAL_TEXT)

        val throwingDescriptors = FindingReasonResolver(
            ReasonTestSupport.source,
            { _, _ -> error("The descriptors are gone.") },
            locale = { Locale.ENGLISH },
        )
        assertThat(throwingDescriptors.resolve("future_reason", emptyList(), "x", 1).origin)
            .isEqualTo(ReasonTextOrigin.FALLBACK)
    }

    @Test
    fun `the same lines come back for every call and for several threads at once`() {
        // A throwing source makes every thread race on the log-once flag as well as on the lookups.
        val sources = listOf(resolver, FindingReasonResolver({ error("Resources are gone.") }, locale = { Locale.ENGLISH }))
        for (shared in sources) {
            val expected = ReasonTestSupport.signalReasons.associateWith { shared.resolve(it) }
            val failures = java.util.concurrent.ConcurrentLinkedQueue<String>()
            val start = java.util.concurrent.CountDownLatch(1)
            val threads = List(THREADS) {
                Thread {
                    try {
                        start.await()
                        repeat(ROUNDS) {
                            for ((reason, text) in expected) {
                                if (shared.resolve(reason) != text) failures += reason
                            }
                        }
                    } catch (@Suppress("TooGenericExceptionCaught") t: Throwable) {
                        failures += "thread failed: $t"
                    }
                }
            }
            threads.forEach(Thread::start)
            start.countDown()
            threads.forEach { it.join(JOIN_TIMEOUT_MS) }
            assertWithMessage("threads still running").that(threads.none(Thread::isAlive)).isTrue()
            assertThat(failures).isEmpty()
        }
    }

    private companion object {
        const val THREADS = 4
        const val ROUNDS = 20
        const val JOIN_TIMEOUT_MS = 30_000L
    }
}
