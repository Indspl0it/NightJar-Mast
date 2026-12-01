package dev.nightjar.mast.dal.registry.capability

import app.cash.turbine.test
import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.dal.api.capability.AvailabilityStatus
import dev.nightjar.mast.dal.api.capability.InstallLevel
import dev.nightjar.mast.dal.registry.capability.MergeFixtures.FAKE_BS_EVENT
import dev.nightjar.mast.dal.registry.capability.MergeFixtures.FULL_INSTALL
import dev.nightjar.mast.dal.registry.capability.MergeFixtures.ROOT
import dev.nightjar.mast.dal.registry.capability.MergeFixtures.SERVING
import dev.nightjar.mast.dal.registry.capability.MergeFixtures.avail
import dev.nightjar.mast.dal.registry.capability.MergeFixtures.backend
import dev.nightjar.mast.dal.registry.capability.MergeFixtures.oem
import dev.nightjar.mast.dal.registry.capability.MergeFixtures.profile
import kotlinx.coroutines.test.runTest
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.time.Duration.Companion.seconds

class CapabilityRegistryTest {

    @Test
    fun theFirstMapIsTheMergeOfTheInitialInputs() {
        val initial = MergeInputs(
            providers = listOf(backend("bridge", SERVING to avail(AvailabilityStatus.AVAILABLE))),
            install = FULL_INSTALL,
        )
        val registry = CapabilityRegistry(initial)

        assertThat(registry.availability.value).isEqualTo(CapabilityMerger.merge(initial).availability)
        assertThat(registry[SERVING]?.providedBy).isEqualTo("bridge")
        assertThat(registry.inputs).isEqualTo(initial)
    }

    @Test
    fun anInputChangeEmitsTheNewMapAtOnce() = runTest(timeout = 1.seconds) {
        val registry = CapabilityRegistry(MergeInputs(install = FULL_INSTALL))

        registry.availability.test {
            assertThat(awaitItem()[SERVING]?.status).isEqualTo(AvailabilityStatus.UNAVAILABLE)

            // The bridge comes up.
            registry.putProvider(backend("bridge", SERVING to avail(AvailabilityStatus.AVAILABLE)))
            assertThat(awaitItem()[SERVING]?.providedBy).isEqualTo("bridge")

            // The bridge goes down again.
            registry.removeProvider("bridge")
            assertThat(awaitItem()[SERVING]?.status).isEqualTo(AvailabilityStatus.UNAVAILABLE)
            expectNoEvents()
        }
    }

    @Test
    fun theNewMapIsVisibleBeforeTheUpdateCallReturns() {
        val registry = CapabilityRegistry(MergeInputs(install = FULL_INSTALL))

        val result = registry.putProvider(backend("bridge", SERVING to avail(AvailabilityStatus.AVAILABLE)))

        assertThat(registry.availability.value).isSameInstanceAs(result.availability)
        assertThat(registry.report.value).isSameInstanceAs(result.report)
    }

    @Test
    fun anUpdateThatDoesNotChangeTheMapEmitsNothing() = runTest(timeout = 1.seconds) {
        val registry = CapabilityRegistry(
            MergeInputs(
                providers = listOf(backend("bridge", SERVING to avail(AvailabilityStatus.AVAILABLE))),
                install = FULL_INSTALL,
            ),
        )

        registry.availability.test {
            awaitItem()
            // Same inputs.
            registry.update { it }
            // Different inputs, same map: a probe for a capability that the bridge already gives.
            registry.putProvider(backend("bridge", SERVING to avail(AvailabilityStatus.AVAILABLE)))
            // A profile without declarations does not change any capability.
            registry.setProfile(profile())
            expectNoEvents()
        }
    }

    @Test
    fun hookLoadAndSimOrModemChangesRecomputeTheMap() = runTest(timeout = 1.seconds) {
        val registry = CapabilityRegistry(
            MergeInputs(
                providers = listOf(oem("oplus", FAKE_BS_EVENT to avail(AvailabilityStatus.AVAILABLE))),
                install = InstallState(InstallLevel.L3, hookLoaded = false),
            ),
        )

        registry.availability.test {
            assertThat(awaitItem()[FAKE_BS_EVENT]?.status).isEqualTo(AvailabilityStatus.NEEDS_INSTALL)

            registry.setInstallState(InstallState(InstallLevel.L3, hookLoaded = true))
            assertThat(awaitItem()[FAKE_BS_EVENT]?.status).isEqualTo(AvailabilityStatus.AVAILABLE)

            // After a modem update the extension probes again and reports the capability lost.
            registry.putProvider(oem("oplus", FAKE_BS_EVENT to avail(AvailabilityStatus.UNAVAILABLE)))
            assertThat(awaitItem()[FAKE_BS_EVENT]?.status).isEqualTo(AvailabilityStatus.UNAVAILABLE)

            // A runtime probe result arrives, for example after a SIM change, and is then cleared.
            registry.setRuntimeProbe(ROOT, RuntimeProbe("su_check", ProbeOutcome.Passed))
            assertThat(awaitItem()[ROOT]?.status).isEqualTo(AvailabilityStatus.AVAILABLE)
            registry.setRuntimeProbe(ROOT, null)
            assertThat(awaitItem()[ROOT]?.status).isEqualTo(AvailabilityStatus.UNAVAILABLE)
            expectNoEvents()
        }
    }

    @Test
    fun aTransformThatThrowsChangesNothing() {
        val registry = CapabilityRegistry(MergeInputs(install = FULL_INSTALL))
        val before = registry.availability.value
        val beforeInputs = registry.inputs

        val error = runCatching { registry.update { error("broken transform") } }.exceptionOrNull()

        assertThat(error).isInstanceOf(IllegalStateException::class.java)
        assertThat(registry.availability.value).isSameInstanceAs(before)
        assertThat(registry.inputs).isEqualTo(beforeInputs)
    }

    @Test
    fun theReportFollowsTheMap() {
        val registry = CapabilityRegistry(MergeInputs(install = FULL_INSTALL))

        registry.putProvider(backend("old_backend", SERVING to avail(AvailabilityStatus.AVAILABLE), apiLevels = 5..6))

        assertThat(registry.report.value.rejectedPlugins.map { it.id }).containsExactly("old_backend")
    }

    @Test
    fun heldInputsStayBounded() {
        val registry = CapabilityRegistry(MergeInputs(install = FULL_INSTALL))

        repeat(CapabilityRegistry.MAX_HELD_PROVIDERS + 5) { i ->
            registry.putProvider(backend("backend_$i", SERVING to avail(AvailabilityStatus.AVAILABLE)))
        }
        assertThat(registry.inputs.providers).hasSize(CapabilityRegistry.MAX_HELD_PROVIDERS)

        // Replacing a held provider still works at the limit.
        registry.putProvider(backend("backend_0", SERVING to avail(AvailabilityStatus.UNAVAILABLE)))
        assertThat(registry.inputs.providers).hasSize(CapabilityRegistry.MAX_HELD_PROVIDERS)
        assertThat(registry.inputs.providers.last().claims[SERVING]?.status).isEqualTo(AvailabilityStatus.UNAVAILABLE)
    }

    @Test
    fun aProviderRefusedAtTheHeldLimitIsReportedAndCounted() {
        val registry = CapabilityRegistry(MergeInputs(install = FULL_INSTALL))
        repeat(CapabilityRegistry.MAX_HELD_PROVIDERS) { i ->
            registry.putProvider(backend("backend_$i", SERVING to avail(AvailabilityStatus.AVAILABLE)))
        }
        val mapBefore = registry.availability.value
        val reportBefore = registry.report.value
        val listedBefore = reportBefore.ignoredInputs.size
        val droppedBefore = reportBefore.droppedCount

        val result = registry.putProvider(backend("one_too_many", SERVING to avail(AvailabilityStatus.AVAILABLE)))

        assertThat(registry.inputs.providers.none { it.meta.id == "one_too_many" }).isTrue()
        assertThat(registry.availability.value).isSameInstanceAs(mapBefore)
        assertThat(result.report).isSameInstanceAs(registry.report.value)
        val report = registry.report.value
        // The merge already lists 64 providers over its own limit, so the refusal is counted.
        assertThat(report.ignoredInputs.size + report.droppedCount).isEqualTo(listedBefore + droppedBefore + 1)
        assertThat(report.ignoredInputs.size).isAtMost(CapabilityMerger.MAX_RECORDED)

        // A later merge keeps the refusal in the report.
        registry.setInstallState(InstallState(InstallLevel.L2, hookLoaded = true))
        val later = registry.report.value
        assertThat(later.ignoredInputs.size + later.droppedCount).isEqualTo(listedBefore + droppedBefore + 1)
    }

    @Test
    fun aRefusedProviderIsListedWhenTheReportHasRoom() {
        // Providers outside the API range are refused plug-ins, not ignored inputs, so the
        // ignored list stays empty while the registry holds its maximum.
        val registry = CapabilityRegistry(MergeInputs(install = FULL_INSTALL))
        repeat(CapabilityRegistry.MAX_HELD_PROVIDERS) { i ->
            registry.putProvider(backend("old_$i", SERVING to avail(AvailabilityStatus.AVAILABLE), apiLevels = 5..6))
        }
        assertThat(registry.report.value.ignoredInputs).isEmpty()
        val droppedBefore = registry.report.value.droppedCount

        registry.putProvider(backend("one_too_many", SERVING to avail(AvailabilityStatus.AVAILABLE)))

        val after = registry.report.value
        assertThat(after.ignoredInputs).containsExactly(IgnoredInput("one_too_many", null, IgnoreCause.OVER_LIMIT))
        assertThat(after.droppedCount).isEqualTo(droppedBefore)
    }

    @Test
    fun concurrentUpdatesAreAllApplied() {
        val registry = CapabilityRegistry(MergeInputs(install = FULL_INSTALL))
        val threads = 8
        val perThread = 5
        val pool = Executors.newFixedThreadPool(threads)
        val done = CountDownLatch(threads)
        try {
            repeat(threads) { t ->
                pool.execute {
                    try {
                        repeat(perThread) { i ->
                            val provider = backend("backend_${t}_$i", SERVING to avail(AvailabilityStatus.AVAILABLE))
                            registry.putProvider(provider)
                        }
                    } finally {
                        done.countDown()
                    }
                }
            }
            assertThat(done.await(10, TimeUnit.SECONDS)).isTrue()
        } finally {
            pool.shutdownNow()
        }

        assertThat(registry.inputs.providers).hasSize(threads * perThread)
        // The published map is the merge of the final inputs.
        assertThat(registry.availability.value).isEqualTo(CapabilityMerger.merge(registry.inputs).availability)
    }
}
