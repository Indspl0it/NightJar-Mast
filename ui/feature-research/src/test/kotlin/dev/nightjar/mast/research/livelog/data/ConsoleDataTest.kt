package dev.nightjar.mast.research.livelog.data

import com.google.common.truth.Truth.assertThat
import org.junit.Test

class ConsoleDataTest {
    private fun raw(text: String, source: ConsoleSource = ConsoleSource.F3, sim: Int = 0, code: Int? = null, at: Long = 0) =
        RawConsoleLine(atMs = at, sim = sim, source = source, text = text, logCode = code)

    @Test
    fun longDigitRunsHaveTheirMiddleFiveDigitsMasked() {
        assertThat(IdentifierMasker.mask("imsi 001010000000001 ok")).isEqualTo("imsi 00101•••••00001 ok")
        assertThat(IdentifierMasker.mask("call 9876543210")).isEqualTo("call 98•••••210")
        assertThat(IdentifierMasker.mask("code 123456789")).isEqualTo("code 123456789")
        assertThat(IdentifierMasker.mask("2026-11-22T10:15:30Z")).isEqualTo("2026-11-22T10:15:30Z")
    }

    @Test
    fun simManagerLinesHaveHexRunsMasked() {
        assertThat(IdentifierMasker.mask("MMGSDI iccid 98f1abcdef12345678")).isEqualTo("MMGSDI iccid 98f1ab•••••2345678")
        assertThat(IdentifierMasker.mask("other 98f1abcdef12345678")).isEqualTo("other 98f1abcdef12345678")
    }

    @Test
    fun theBufferKeepsOnlyTheNewestLines() {
        val buffer = ConsoleBuffer(capacity = 3)
        repeat(5) { buffer.add(raw("line $it")) }
        assertThat(buffer.visibleLines().map { it.text }).containsExactly("line 2", "line 3", "line 4").inOrder()
        assertThat(buffer.size).isEqualTo(3)
    }

    @Test
    fun theFilterAppliesToStoredAndNewLines() {
        val buffer = ConsoleBuffer()
        buffer.add(raw("rrc setup", ConsoleSource.F3, sim = 0, code = 0xB0C0))
        buffer.add(raw("nas attach", ConsoleSource.QMI, sim = 1))
        buffer.setFilter(ConsoleFilter(sources = setOf(ConsoleSource.QMI)))
        assertThat(buffer.visibleLines().map { it.text }).containsExactly("nas attach")

        buffer.setFilter(ConsoleFilter(code = 0xB0C0))
        assertThat(buffer.visibleLines().map { it.text }).containsExactly("rrc setup")

        buffer.setFilter(ConsoleFilter(sim = 1, text = "ATTACH"))
        buffer.add(raw("nas attach accept", ConsoleSource.QMI, sim = 1))
        buffer.add(raw("nas attach accept", ConsoleSource.QMI, sim = 0))
        assertThat(buffer.visibleLines().map { it.text }).containsExactly("nas attach", "nas attach accept").inOrder()
    }

    @Test
    fun anEvictedLineLeavesTheFilteredView() {
        val buffer = ConsoleBuffer(capacity = 2)
        buffer.setFilter(ConsoleFilter(text = "keep"))
        buffer.add(raw("keep 1"))
        buffer.add(raw("drop"))
        buffer.add(raw("drop"))
        assertThat(buffer.visibleLines()).isEmpty()
    }

    @Test
    fun anInvalidRegexIsReportedAndIgnored() {
        val filter = CompiledFilter(ConsoleFilter(regex = "(unclosed"))
        assertThat(filter.regexProblem).isEqualTo(RegexProblem.INVALID)
        assertThat(filter.matches(ConsoleLine(0, 0, 0, ConsoleSource.F3, "anything"))).isTrue()
    }

    @Test
    fun aRegexOverItsBudgetSwitchesOff() {
        var now = 0L
        val filter = CompiledFilter(ConsoleFilter(regex = "(a+)+b"), budgetNs = 10, clockNs = { now += 5; now })
        val line = ConsoleLine(0, 0, 0, ConsoleSource.F3, "a".repeat(4_000) + "c")
        assertThat(filter.matches(line)).isTrue()
        assertThat(filter.regexProblem).isEqualTo(RegexProblem.TOO_SLOW)
    }

    @Test
    fun aFastRegexFilters() {
        val filter = CompiledFilter(ConsoleFilter(regex = "^rrc\\s"))
        assertThat(filter.matches(ConsoleLine(0, 0, 0, ConsoleSource.F3, "rrc setup"))).isTrue()
        assertThat(filter.matches(ConsoleLine(1, 0, 0, ConsoleSource.F3, "nas rrc"))).isFalse()
        assertThat(filter.regexProblem).isNull()
    }
}
