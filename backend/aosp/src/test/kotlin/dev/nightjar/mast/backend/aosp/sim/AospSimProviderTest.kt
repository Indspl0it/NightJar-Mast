package dev.nightjar.mast.backend.aosp.sim

import app.cash.turbine.test
import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.dal.api.model.EfReadResult
import dev.nightjar.mast.dal.api.model.ElementaryFile
import dev.nightjar.mast.dal.api.model.SimInfo
import dev.nightjar.mast.dal.api.plugin.SimSlot
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import nightjar.contract.v1.SimChanged.Change
import org.junit.Test
import kotlin.test.assertFailsWith

@OptIn(ExperimentalCoroutinesApi::class)
class AospSimProviderTest {

    private val hasher = TestIccidHasher()

    private fun TestScope.providerFor(source: FakeSimStateSource): AospSimProvider =
        AospSimProvider(source, hasher, UnconfinedTestDispatcher(testScheduler))

    @Test
    fun theSimsInThePhoneAreInTheSlotsFromTheFirstReadWithHashesOnly() = runTest {
        val source = FakeSimStateSource(slots(present(0, TestIccids.FIRST), absent(1)))
        val provider = providerFor(source)

        assertThat(provider.slots.value).isEmpty()
        assertThat(provider.start(backgroundScope)).isTrue()
        source.awaitReads(1)

        assertThat(provider.slots.value).containsExactly(
            SimInfo(SimSlot(0), present = true, iccidHash = hasher.idHashOf(TestIccids.FIRST), imsiHash = null, esim = false),
            SimInfo(SimSlot(1), present = false, iccidHash = null, imsiHash = null, esim = false),
        ).inOrder()
        assertThat(provider.slots.value.toString()).doesNotContain(TestIccids.FIRST)
    }

    @Test
    fun aSimChangeIsReadAgain() = runTest {
        val source = FakeSimStateSource(slots(present(0, TestIccids.FIRST)))
        val provider = providerFor(source)
        provider.start(backgroundScope)
        source.awaitReads(1)

        source.next = slots(present(0, TestIccids.SECOND, subscriptionId = 9))
        source.trigger()
        source.awaitReads(2)

        assertThat(provider.slots.value.single().iccidHash).isEqualTo(hasher.idHashOf(TestIccids.SECOND))
    }

    @Test
    fun aFailedOrDeniedReadKeepsTheLastSlots() = runTest {
        val source = FakeSimStateSource(slots(present(0, TestIccids.FIRST)))
        val provider = providerFor(source)
        provider.start(backgroundScope)
        source.awaitReads(1)
        val before = provider.slots.value

        source.readFailure = IllegalStateException("binder died")
        source.trigger()
        source.awaitReads(2)
        source.readFailure = null
        source.next = SimRead.PermissionDenied
        source.trigger()
        source.awaitReads(3)

        assertThat(provider.slots.value).isEqualTo(before)
        assertThat(provider.readFailures).isEqualTo(2)
    }

    @Test
    fun aFailedFirstReadLeavesTheSlotsEmptyAndNotAbsent() = runTest {
        val source = FakeSimStateSource(SimRead.Failed("no service"))
        val provider = providerFor(source)
        provider.start(backgroundScope)
        source.awaitReads(1)

        assertThat(provider.slots.value).isEmpty()
        assertThat(provider.readFailures).isEqualTo(1)
    }

    @Test
    fun aHasherFailureGivesNoHashAndNeverTheRawValue() = runTest {
        hasher.failure = IllegalStateException("secret not ready")
        val source = FakeSimStateSource(slots(present(0, TestIccids.FIRST)))
        val provider = providerFor(source)
        provider.start(backgroundScope)
        source.awaitReads(1)

        val info = provider.slots.value.single()
        assertThat(info.present).isTrue()
        assertThat(info.iccidHash).isNull()
    }

    @Test
    fun withoutChangeTriggersOnlyTheFirstReadIsMade() = runTest {
        val source = FakeSimStateSource(slots(present(0))).apply { triggersUnavailable = true }
        val provider = providerFor(source)
        provider.start(backgroundScope)
        runCurrent()

        assertThat(provider.slots.value).hasSize(1)
        assertThat(source.reads.value).isAtLeast(1)
    }

    @Test
    fun aSecondStartDoesNothing() = runTest {
        val source = FakeSimStateSource(slots(present(0)))
        val provider = providerFor(source)

        assertThat(provider.start(backgroundScope)).isTrue()
        assertThat(provider.start(backgroundScope)).isFalse()
    }

    @Test
    fun theHomeNetworkComesFromTheLastReadAndTheOtherReadsAreNotServed() = runTest {
        val source = FakeSimStateSource(slots(present(0, homePlmn = TEST_PLMN), absent(1)))
        val provider = providerFor(source)
        provider.start(backgroundScope)
        source.awaitReads(1)

        assertThat(provider.homePlmn(SimSlot(0))).isEqualTo(TEST_PLMN)
        assertThat(provider.homePlmn(SimSlot(1))).isNull()
        assertThat(provider.homePlmn(SimSlot.DEVICE)).isNull()
        assertThat(provider.readEf(SimSlot(0), ElementaryFile.UST)).isEqualTo(EfReadResult.Unsupported)
        assertThat(provider.suciProvisioning(SimSlot(0))).isNull()
        assertFailsWith<UnsupportedOperationException> { provider.esimProfiles() }
        assertFailsWith<UnsupportedOperationException> { provider.carrierPrivilegedPackages(SimSlot(0)) }
        assertThat(provider.meta.provides).containsExactly(AospSimProvider.SIM_IDENTITY)
    }

    @Test
    fun anUnchangedSimIsInTheSlotsWithoutAChangeEventAndARealSwapIsStillFound() = runTest {
        // The SIM was saved by the last run and did not change: the collector sends nothing.
        val store = FakeIdentityStore(
            mapOf(0 to StoredIdentity(true, hasher.idHashOf(TestIccids.FIRST), 1, false, TEST_PLMN)),
        )
        val source = FakeSimStateSource(slots(present(0, TestIccids.FIRST, subscriptionId = 1)))
        val collector = SimChangeCollector(
            source = source,
            hasher = hasher,
            identityStore = store,
            readDispatcher = UnconfinedTestDispatcher(testScheduler),
            nextSeq = { 1L },
            elapsedRealtimeNanos = { 0L },
            wallClockMillis = { 0L },
        )
        val provider = providerFor(source)
        provider.start(backgroundScope)

        collector.events().test {
            source.awaitReads(2)
            expectNoEvents()
            assertThat(provider.slots.first { it.isNotEmpty() }.single().iccidHash)
                .isEqualTo(hasher.idHashOf(TestIccids.FIRST))

            source.next = slots(present(0, TestIccids.SECOND, subscriptionId = 2))
            source.trigger()

            assertThat(awaitItem().sim_changed?.change).isEqualTo(Change.CHANGE_ICCID_CHANGED)
            cancelAndIgnoreRemainingEvents()
        }
        // Two first reads, then one read of the swap by each.
        source.awaitReads(4)
        runCurrent()
        assertThat(provider.slots.value.single().iccidHash).isEqualTo(hasher.idHashOf(TestIccids.SECOND))
    }
}
