package dev.nightjar.mast.dal.registry.capability

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.dal.api.capability.AvailabilityStatus
import dev.nightjar.mast.dal.registry.capability.MergeFixtures.SERVING
import dev.nightjar.mast.dal.registry.capability.MergeFixtures.avail
import dev.nightjar.mast.dal.registry.capability.MergeFixtures.meta
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Test
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class ProviderProbeTest {

    private val bridgeMeta = meta("bridge", setOf(SERVING))

    @Test
    fun aProbeThatReturnsGivesItsClaims() = runTest {
        val input = probeProvider(bridgeMeta, ProviderKind.BACKEND, 1.seconds) {
            mapOf(SERVING to avail(AvailabilityStatus.AVAILABLE))
        }

        assertThat(input.claims[SERVING]?.status).isEqualTo(AvailabilityStatus.AVAILABLE)
        assertThat(input.probeFailure).isNull()
        assertThat(input.active).isTrue()
    }

    @Test
    fun aProbeThatTimesOutGivesNoClaimsSoTheCapabilityIsUnverified() = runTest {
        val input = probeProvider(bridgeMeta, ProviderKind.BACKEND, 100.milliseconds) {
            delay(10.seconds)
            mapOf(SERVING to avail(AvailabilityStatus.AVAILABLE))
        }

        assertThat(input.probeFailure).isEqualTo(ProviderProbeFailure.TIMEOUT)
        assertThat(input.claims).isEmpty()
        val inputs = MergeInputs(providers = listOf(input), install = MergeFixtures.FULL_INSTALL)
        val merged = CapabilityMerger.merge(inputs)
        assertThat(merged.availability[SERVING]?.status).isEqualTo(AvailabilityStatus.UNVERIFIED)
    }

    @Test
    fun aProbeThatThrowsMarksEveryProvidedCapabilityAsFailedForThisProvider() = runTest {
        val input = probeProvider(bridgeMeta, ProviderKind.BACKEND, 1.seconds) {
            throw IllegalStateException("radio interface threw")
        }

        assertThat(input.probeFailure).isEqualTo(ProviderProbeFailure.ERROR)
        val claim = checkNotNull(input.claims[SERVING])
        assertThat(claim.status).isEqualTo(AvailabilityStatus.UNAVAILABLE)
        assertThat(claim.reasonKey).isEqualTo(MergeReasons.PROBE_FAILED)
    }

    @Test
    fun aLinkageErrorIsTreatedAsAProbeError() = runTest {
        val errors: List<LinkageError> = listOf(
            NoClassDefFoundError("vendor/RadioExtension"),
            NoSuchMethodError("getCipherState"),
            UnsatisfiedLinkError("libvendor_radio.so"),
        )
        errors.forEach { linkageError ->
            val input = probeProvider(bridgeMeta, ProviderKind.OEM_EXTENSION, 1.seconds) { throw linkageError }

            assertThat(input.probeFailure).isEqualTo(ProviderProbeFailure.ERROR)
            assertThat(input.claims[SERVING]?.status).isEqualTo(AvailabilityStatus.UNAVAILABLE)
            assertThat(input.claims[SERVING]?.reasonKey).isEqualTo(MergeReasons.PROBE_FAILED)
        }
    }

    @Test
    fun aZeroTimeoutCountsAsATimeoutWithoutCallingTheProbe() = runTest {
        var called = false
        val input = probeProvider(bridgeMeta, ProviderKind.BACKEND, Duration.ZERO) {
            called = true
            emptyMap()
        }

        assertThat(called).isFalse()
        assertThat(input.probeFailure).isEqualTo(ProviderProbeFailure.TIMEOUT)
    }

    @Test
    fun anInactiveProviderIsNotProbed() = runTest {
        var called = false
        val input = probeProvider(bridgeMeta, ProviderKind.OEM_EXTENSION, 1.seconds, active = false) {
            called = true
            emptyMap()
        }

        assertThat(called).isFalse()
        assertThat(input.active).isFalse()
    }

    @Test
    fun cancellingTheCallerCancelsTheProbe() = runTest {
        val started = CompletableDeferred<Unit>()
        val outcome = CompletableDeferred<Throwable?>()
        val job = launch {
            try {
                probeProvider(bridgeMeta, ProviderKind.BACKEND, 10.seconds) {
                    started.complete(Unit)
                    awaitCancellation()
                }
                outcome.complete(null)
            } catch (e: CancellationException) {
                outcome.complete(e)
                throw e
            }
        }
        started.await()
        job.cancel("caller left")
        job.join()

        assertThat(outcome.await()).isInstanceOf(CancellationException::class.java)
    }
}
