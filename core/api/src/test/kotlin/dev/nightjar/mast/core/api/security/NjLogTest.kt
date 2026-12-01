package dev.nightjar.mast.core.api.security

import com.google.common.truth.Truth.assertThat
import org.junit.After
import org.junit.Before
import org.junit.Test
import kotlin.random.Random

class NjLogTest {

    private data class Line(val level: NjLog.Level, val tag: String, val message: String)

    private val lines = mutableListOf<Line>()
    private lateinit var savedSink: NjLog.Sink
    private var savedMask = true

    private fun dots(n: Int) = Masking.MASK_CHAR.toString().repeat(n)

    @Before
    fun installRecorder() {
        savedSink = NjLog.sink
        savedMask = NjLog.maskIdentifiers
        NjLog.maskIdentifiers = true
        NjLog.sink = NjLog.Sink { level, tag, message -> synchronized(lines) { lines += Line(level, tag, message) } }
    }

    @After
    fun restore() {
        NjLog.sink = savedSink
        NjLog.maskIdentifiers = savedMask
    }

    @Test
    fun maskingIsOnByDefault() {
        // savedMask holds the flag as found before this test. Every test restores it afterwards,
        // so it is the declared default.
        assertThat(savedMask).isTrue()
    }

    @Test
    fun masksTheMiddleFiveDigitsOfAnImsiRun() {
        NjLog.i("Sim", "imsi=001010000000001 ready")

        assertThat(lines.single()).isEqualTo(
            Line(NjLog.Level.INFO, "Sim", "imsi=00101" + dots(5) + "00001 ready"),
        )
    }

    @Test
    fun masksTenDigitNumbersWithoutPlusAndLeavesNineDigitRuns() {
        NjLog.d("Call", "to 5550000001 from +15550000002 id 123456789")

        assertThat(lines.single().message).isEqualTo(
            "to 55" + dots(5) + "001 from +155" + dots(5) + "002 id 123456789",
        )
    }

    @Test
    fun masksImeiAndIccidRuns() {
        NjLog.w("Dev", "imei 350000000000089 iccid 8910010000000000000001")

        assertThat(lines.single().message).isEqualTo(
            "imei 35000" + dots(5) + "00089 iccid 89100100" + dots(5) + "000000001",
        )
    }

    @Test
    fun isoTimestampsAreNotDigitRunsAndStayReadable() {
        val text = "at 2026-11-23T07:40:00.123+05:30 cell 4660"
        NjLog.i("Time", text)

        assertThat(lines.single().message).isEqualTo(text)
    }

    @Test
    fun masksTheTagAndTheThrowableText() {
        NjLog.e("Sim001010000000001", "failed", IllegalStateException("bad imsi 001010000000001"))

        val line = lines.single()
        assertThat(line.level).isEqualTo(NjLog.Level.ERROR)
        assertThat(line.tag).isEqualTo("Sim00101" + dots(5) + "00001")
        assertThat(line.message).startsWith("failed\n")
        assertThat(line.message).contains("bad imsi 00101" + dots(5) + "00001")
        assertThat(line.message).doesNotContain("001010000000001")
    }

    @Test
    fun writesUnmaskedWhenTheSettingIsOff() {
        NjLog.maskIdentifiers = false

        NjLog.v("Sim", "imsi=001010000000001", IllegalStateException("x 350000000000089"))

        assertThat(lines.single().level).isEqualTo(NjLog.Level.VERBOSE)
        assertThat(lines.single().message).startsWith("imsi=001010000000001\n")
        assertThat(lines.single().message).contains("x 350000000000089")
    }

    @Test
    fun aRunOfLengthTwentyThreeKeepsAtMostNineDigitsOnEachSide() {
        val run = "1".repeat(9) + "2".repeat(5) + "3".repeat(9)

        assertThat(NjLog.redact(run)).isEqualTo("1".repeat(9) + dots(5) + "3".repeat(9))
    }

    @Test
    fun longRunsGetAMaskedGroupAfterEveryNineDigits() {
        val run = "0123456789".repeat(4)

        val out = NjLog.redact(run)

        assertThat(out).hasLength(run.length)
        assertThat(out).isEqualTo(
            "012345678" + dots(5) + "456789012" + dots(5) + "890123456" + dots(3),
        )
        assertThat(longestDigitRun(out)).isLessThan(NjLog.MIN_RUN)
    }

    @Test
    fun textWithoutLongRunsIsReturnedAsTheSameObject() {
        val text = "plmn 001-01 tac 4660 pci 501"

        assertThat(NjLog.redact(text)).isSameInstanceAs(text)
        assertThat(NjLog.redact("")).isEqualTo("")
    }

    @Test
    fun runsAtTheStartAndTheEndOfTheTextAreMasked() {
        assertThat(NjLog.redact("5550000001")).isEqualTo("55" + dots(5) + "001")
        assertThat(NjLog.redact("5550000001x5550000002")).isEqualTo(
            "55" + dots(5) + "001x55" + dots(5) + "002",
        )
    }

    @Test
    fun nonAsciiDigitsAreLeftAlone() {
        // Arabic-Indic digits never come from the radio; the logger masks ASCII runs only.
        val text = "١٢٣٤٥٦٧٨٩٠"

        assertThat(NjLog.redact(text)).isEqualTo(text)
    }

    @Test
    fun aSinkThatThrowsDoesNotCrashTheCallerAndIsCounted() {
        val before = NjLog.droppedLines
        NjLog.sink = NjLog.Sink { _, _, _ -> throw IllegalStateException("logcat gone") }

        NjLog.i("Any", "line")
        NjLog.e("Any", "line", RuntimeException())

        assertThat(NjLog.droppedLines - before).isEqualTo(2)
    }

    @Test
    fun noInputRunOfTenOrMoreDigitsSurvivesTenThousandRandomIdentifiers() {
        val random = Random(20261123)
        repeat(10_000) { n ->
            val id = when (n % 3) {
                0 -> "00101" + digits(random, 10) // IMSI, 15 digits
                1 -> digits(random, 14 + random.nextInt(3)) // IMEI, 14 to 16 digits
                else -> (if (random.nextBoolean()) "+" else "") + digits(random, 10 + random.nextInt(6)) // MSISDN
            }
            lines.clear()
            NjLog.i("Prop", "value=$id end")

            val out = lines.single().message
            val inputRun = id.trimStart('+')
            for (start in 0..inputRun.length - NjLog.MIN_RUN) {
                for (end in start + NjLog.MIN_RUN..inputRun.length) {
                    assertThat(out).doesNotContain(inputRun.substring(start, end))
                }
            }
            assertThat(longestDigitRun(out)).isLessThan(NjLog.MIN_RUN)
        }
    }

    private fun digits(random: Random, count: Int): String =
        buildString(count) { repeat(count) { append('0' + random.nextInt(10)) } }

    private fun longestDigitRun(text: String): Int {
        var best = 0
        var current = 0
        for (c in text) {
            current = if (c in '0'..'9') current + 1 else 0
            if (current > best) best = current
        }
        return best
    }
}
