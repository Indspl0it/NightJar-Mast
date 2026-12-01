package dev.nightjar.mast.detection.runtime.compile

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.model.detection.RawSeverity
import dev.nightjar.mast.detection.dsl.GuardValue
import org.junit.Assert.assertThrows
import org.junit.Test
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

class SignatureAndRateTest {

    private val signature = (CompileFixtures.compiled(CompileFixtures.SIGNATURE) as CompiledSignature).matcher
    private val rate = (CompileFixtures.compiled(CompileFixtures.RATE) as CompiledRate).matcher

    private fun cipher(name: String) = TestContext(event = mapOf(listOf("enc_alg") to GuardValue.Constant(name)))

    @Test
    fun signatureFiresWhenThePredicateIsTrue() {
        val context = cipher("EEA0").apply {
            roaming = false
            homeNetwork = true
        }
        assertThat(signature.onEvent("SecurityModeObserved", context))
            .isEqualTo(Emission("null_cipher_selected", RawSeverity.HIGH, false, null))
    }

    @Test
    fun signatureIgnoresAnEventTypeItDoesNotConsume() {
        val context = cipher("EEA0").apply { roaming = false }
        assertThat(signature.onEvent("IdentityRequested", context)).isNull()
    }

    @Test
    fun signatureMakesNoFindingWhenThePredicateIsFalseOrUnknown() {
        assertThat(signature.onEvent("SecurityModeObserved", cipher("EEA2").apply { roaming = false })).isNull()
        // The roaming state is not known, so the predicate is unknown and makes no finding.
        assertThat(signature.onEvent("SecurityModeObserved", cipher("EEA0"))).isNull()
        assertThat(signature.onEvent("SecurityModeObserved", TestContext(roaming = false))).isNull()
    }

    @Test
    fun signatureSeverityWithUnknownConditionIsTheLowestLeaf() {
        // homeNetwork() is not known: the severity is the lowest leaf, LOW, never HIGH.
        val context = cipher("EEA0").apply { roaming = false }
        assertThat(signature.onEvent("SecurityModeObserved", context))
            .isEqualTo(Emission("null_cipher_selected", RawSeverity.LOW, true, null))
    }

    @Test
    fun ratePoissonFiresAtOrBelowTheThresholdAndQueriesTheBaseline() {
        val context = TestContext(tail = 0.001)
        val decision = rate.test(42.0, context)
        assertThat(decision).isEqualTo(RateDecision.Fire(Emission("identity_exposure_high", RawSeverity.LOW, false, null), 0.001))
        assertThat(context.baselineQueries).containsExactly("identity_exposure_hourly")
        assertThat(rate.test(42.0, TestContext(tail = 0.5))).isEqualTo(RateDecision.Quiet(0.5))
    }

    @Test
    fun rateIsUnknownForBadInputOrMissingBaseline() {
        assertThat(rate.test(Double.NaN, TestContext(tail = 0.0))).isInstanceOf(RateDecision.Unknown::class.java)
        assertThat(rate.test(-1.0, TestContext(tail = 0.0))).isInstanceOf(RateDecision.Unknown::class.java)
        assertThat(rate.test(Double.POSITIVE_INFINITY, TestContext(tail = 0.0))).isInstanceOf(RateDecision.Unknown::class.java)
        assertThat(rate.test(5.0, TestContext(tail = null))).isInstanceOf(RateDecision.Unknown::class.java)
        assertThat(rate.test(5.0, TestContext(tail = 1.5))).isInstanceOf(RateDecision.Unknown::class.java)
        assertThat(rate.test(5.0, TestContext(tail = Double.NaN))).isInstanceOf(RateDecision.Unknown::class.java)
        val failing = TestContext(tail = 0.0, baselineFailure = IllegalStateException("store closed"))
        assertThat(rate.test(5.0, failing)).isInstanceOf(RateDecision.Unknown::class.java)
    }

    @Test
    fun rateEwmaFiresAtOrAboveTheThreshold() {
        val yaml = CompileFixtures.replaceLine(
            CompileFixtures.replaceLine(CompileFixtures.RATE, "test:", "test: ewma"),
            "threshold:",
            "threshold: 3.0",
        )
        val ewma = (CompileFixtures.compiled(yaml) as CompiledRate).matcher
        assertThat(ewma.test(10.0, TestContext(ratio = 3.0))).isInstanceOf(RateDecision.Fire::class.java)
        assertThat(ewma.test(10.0, TestContext(ratio = 2.9))).isEqualTo(RateDecision.Quiet(2.9))
        assertThat(ewma.test(10.0, TestContext(ratio = -1.0))).isInstanceOf(RateDecision.Unknown::class.java)
        assertThat(ewma.test(10.0, TestContext(ratio = null))).isInstanceOf(RateDecision.Unknown::class.java)
    }

    @Test
    fun rateBaselineCancellationIsPassedOn() {
        val cancelled = TestContext(baselineFailure = CancellationException("stop"))
        assertThrows(CancellationException::class.java) { rate.test(5.0, cancelled) }
    }

    @Test
    fun rateWindowCountsEventsInsideTheWindowOnly() {
        val window = RateWindow(60.seconds, bucketCount = 60)
        repeat(5) { window.add(it * SECOND) }
        assertThat(window.count(5 * SECOND)).isEqualTo(5)
        // At 63 s the window holds the buckets from 4 s to 63 s, so only the event at 4 s is left.
        assertThat(window.count(63 * SECOND)).isEqualTo(1)
        assertThat(window.count(10 * MINUTE)).isEqualTo(0)
    }

    @Test
    fun rateWindowTakesLateEventsInsideTheWindowAndDropsOlderOnes() {
        val window = RateWindow(60.seconds, bucketCount = 60)
        window.add(100 * SECOND)
        assertThat(window.add(70 * SECOND)).isTrue()
        assertThat(window.add(30 * SECOND)).isFalse()
        assertThat(window.dropped).isEqualTo(1)
        assertThat(window.count(100 * SECOND)).isEqualTo(2)
        // A time before the newest bucket does not move the window back.
        assertThat(window.count(0L)).isEqualTo(2)
    }

    @Test
    fun rateWindowClearKeepsTheDropCount() {
        val window = RateWindow(1.minutes)
        window.add(100 * SECOND)
        window.add(0L)
        window.clear()
        assertThat(window.count(100 * SECOND)).isEqualTo(0)
        assertThat(window.dropped).isEqualTo(1)
    }

    @Test
    fun rateWindowRejectsBadSettings() {
        assertThrows(IllegalArgumentException::class.java) { RateWindow(Duration.ZERO) }
        assertThrows(IllegalArgumentException::class.java) { RateWindow(Duration.INFINITE) }
        assertThrows(IllegalArgumentException::class.java) { RateWindow(1.minutes, bucketCount = 0) }
        assertThrows(IllegalArgumentException::class.java) { RateWindow(1.minutes, bucketCount = RateWindow.MAX_BUCKETS + 1) }
    }

    @Test
    fun rateWindowHandlesExtremeTimes() {
        val window = RateWindow(1.minutes)
        window.add(Long.MIN_VALUE)
        assertThat(window.add(Long.MAX_VALUE)).isTrue()
        assertThat(window.add(Long.MIN_VALUE)).isFalse()
        assertThat(window.count(Long.MAX_VALUE)).isEqualTo(1)
    }

    private companion object {
        const val SECOND = 1_000_000_000L
        const val MINUTE = 60 * SECOND
    }
}
