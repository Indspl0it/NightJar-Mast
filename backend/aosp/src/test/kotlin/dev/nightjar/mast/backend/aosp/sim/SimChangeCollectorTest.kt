package dev.nightjar.mast.backend.aosp.sim

import app.cash.turbine.test
import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.dal.api.plugin.SimSlot
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import nightjar.contract.v1.Confidence
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.SimChanged.Change
import nightjar.contract.v1.Source
import org.junit.Test
import kotlin.test.assertFailsWith

@OptIn(ExperimentalCoroutinesApi::class)
class SimChangeCollectorTest {

    private val hasher = TestIccidHasher()
    private var seq = 100L

    private fun TestScope.collectorFor(
        source: FakeSimStateSource,
        store: SimIdentityStore = FakeIdentityStore(),
    ): SimChangeCollector = SimChangeCollector(
        source = source,
        hasher = hasher,
        identityStore = store,
        readDispatcher = UnconfinedTestDispatcher(testScheduler),
        nextSeq = { ++seq },
        elapsedRealtimeNanos = { ELAPSED_NS },
        wallClockMillis = { WALL_MS },
    )

    @Test
    fun insertedSimPublishesOneEventWithTheHashedIccidAndTheFrameworkEnvelope() = runTest {
        val source = FakeSimStateSource(slots(absent(0), absent(1)))
        val collector = collectorFor(source)

        collector.events().test {
            source.awaitReads(1)
            source.next = slots(present(0, TestIccids.FIRST), absent(1))
            source.trigger()

            val event = awaitItem()
            assertThat(event.seq).isEqualTo(101L)
            assertThat(event.ts_elapsed_ns).isEqualTo(ELAPSED_NS)
            assertThat(event.ts_wall_ms).isEqualTo(WALL_MS)
            assertThat(event.sim).isEqualTo(0)
            assertThat(event.source).isEqualTo(Source.SOURCE_FW)
            assertThat(event.confidence).isEqualTo(Confidence.CONFIDENCE_MEDIUM)
            assertThat(event.backend).isEqualTo("aosp")
            assertThat(event.schema_minor).isEqualTo(SimChangeCollector.SCHEMA_MINOR)
            val body = event.sim_changed!!
            assertThat(body.change).isEqualTo(Change.CHANGE_INSERTED)
            assertThat(body.iccid_hash).isEqualTo(hasher.idHashOf(TestIccids.FIRST))
            assertThat(body.imsi_hash).isNull()
            assertThat(body.esim).isFalse()
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun noEventFieldContainsTheRawIccid() = runTest {
        val source = FakeSimStateSource(slots(present(0, TestIccids.FIRST, subscriptionId = 1), absent(1)))
        val collector = collectorFor(source)
        val events = mutableListOf<NormalizedEvent>()

        collector.events().test {
            source.awaitReads(1)
            // Swap in slot 0 and insert in slot 1, then remove both: every change kind of a
            // physical card, with both synthetic ICCIDs.
            source.next = slots(present(0, TestIccids.SECOND, subscriptionId = 2), present(1, TestIccids.FIRST))
            source.trigger()
            events += awaitItem()
            events += awaitItem()
            source.next = slots(absent(0), absent(1))
            source.trigger()
            events += awaitItem()
            events += awaitItem()
            cancelAndIgnoreRemainingEvents()
        }

        assertThat(events.map { it.sim_changed!!.change }).containsExactly(
            Change.CHANGE_ICCID_CHANGED,
            Change.CHANGE_INSERTED,
            Change.CHANGE_REMOVED,
            Change.CHANGE_REMOVED,
        ).inOrder()
        val forbidden = listOf(TestIccids.FIRST, TestIccids.SECOND).flatMap { iccid ->
            // Every 8-digit window, so a cut or partly masked ICCID would also fail the test.
            iccid.windowed(8) + iccid.reversed().windowed(8)
        }
        for (event in events) {
            val encoded = NormalizedEvent.ADAPTER.encode(event).toString(Charsets.ISO_8859_1)
            val text = event.toString()
            val hashHex = event.sim_changed!!.iccid_hash!!.value_.hex()
            forbidden.forEach { window ->
                assertThat(encoded).doesNotContain(window)
                assertThat(text).doesNotContain(window)
                assertThat(hashHex).doesNotContain(window)
            }
        }
        for (info in collector.slots.value) {
            forbidden.forEach { window -> assertThat(info.toString()).doesNotContain(window) }
        }
    }

    @Test
    fun removedSimPublishesRemovedWithTheHashOfTheRemovedCard() = runTest {
        val source = FakeSimStateSource(slots(present(0, TestIccids.FIRST)))
        val collector = collectorFor(source)

        collector.events().test {
            source.awaitReads(1)
            source.next = slots(absent(0))
            source.trigger()

            val body = awaitItem().sim_changed!!
            assertThat(body.change).isEqualTo(Change.CHANGE_REMOVED)
            assertThat(body.iccid_hash).isEqualTo(hasher.idHashOf(TestIccids.FIRST))
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun hotSwapWithinOneReadPublishesIccidChanged() = runTest {
        val source = FakeSimStateSource(slots(present(0, TestIccids.FIRST, subscriptionId = 1)))
        val collector = collectorFor(source)

        collector.events().test {
            source.awaitReads(1)
            source.next = slots(present(0, TestIccids.SECOND, subscriptionId = 2))
            source.trigger()

            val body = awaitItem().sim_changed!!
            assertThat(body.change).isEqualTo(Change.CHANGE_ICCID_CHANGED)
            assertThat(body.iccid_hash).isEqualTo(hasher.idHashOf(TestIccids.SECOND))
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun esimProfileSwitchPublishesDisabledThenEnabled() = runTest {
        val source = FakeSimStateSource(slots(present(1, TestIccids.FIRST, subscriptionId = 4, esim = true)))
        val collector = collectorFor(source)

        collector.events().test {
            source.awaitReads(1)
            source.next = slots(present(1, TestIccids.SECOND, subscriptionId = 5, esim = true))
            source.trigger()

            val disabled = awaitItem()
            val enabled = awaitItem()
            assertThat(disabled.sim).isEqualTo(1)
            assertThat(disabled.sim_changed!!.change).isEqualTo(Change.CHANGE_ESIM_PROFILE_DISABLED)
            assertThat(disabled.sim_changed!!.iccid_hash).isEqualTo(hasher.idHashOf(TestIccids.FIRST))
            assertThat(disabled.sim_changed!!.esim).isTrue()
            assertThat(enabled.sim_changed!!.change).isEqualTo(Change.CHANGE_ESIM_PROFILE_ENABLED)
            assertThat(enabled.sim_changed!!.iccid_hash).isEqualTo(hasher.idHashOf(TestIccids.SECOND))
            assertThat(enabled.seq).isGreaterThan(disabled.seq)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun dualSimEventsCarryTheSlotOfTheChangedSim() = runTest {
        val source = FakeSimStateSource(
            slots(present(0, TestIccids.FIRST, subscriptionId = 1), present(1, TestIccids.SECOND, subscriptionId = 2)),
        )
        val collector = collectorFor(source)

        collector.events().test {
            source.awaitReads(1)
            source.next = slots(
                present(0, TestIccids.FIRST, subscriptionId = 1),
                present(1, TestIccids.THIRD, subscriptionId = 3),
            )
            source.trigger()

            val event = awaitItem()
            assertThat(event.sim).isEqualTo(1)
            assertThat(event.sim_changed!!.change).isEqualTo(Change.CHANGE_ICCID_CHANGED)
            assertThat(event.sim_changed!!.iccid_hash).isEqualTo(hasher.idHashOf(TestIccids.THIRD))
            source.awaitReads(2)
            expectNoEvents()
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun startupReadIsABaselineAndPublishesNothing() = runTest {
        val source = FakeSimStateSource(slots(present(0, TestIccids.FIRST), absent(1)))
        val collector = collectorFor(source)

        collector.events().test {
            source.awaitReads(1)
            collector.status.first { it == SimChangeCollector.Status.RUNNING }
            expectNoEvents()
            assertThat(collector.slots.value.map { it.slot }).containsExactly(SimSlot(0), SimSlot(1)).inOrder()
            assertThat(collector.slots.value.first().iccidHash).isEqualTo(hasher.idHashOf(TestIccids.FIRST))
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun manyTriggersForOneChangePublishOneEvent() = runTest {
        val source = FakeSimStateSource(slots(absent(0)))
        val collector = collectorFor(source)

        collector.events().test {
            source.awaitReads(1)
            source.next = slots(present(0, TestIccids.FIRST))
            repeat(5) { source.trigger() }

            assertThat(awaitItem().sim_changed!!.change).isEqualTo(Change.CHANGE_INSERTED)
            source.trigger()
            source.awaitReads(3)
            expectNoEvents()
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun permissionDeniedKeepsQuietAndTheFirstGrantedReadIsTheBaseline() = runTest {
        val source = FakeSimStateSource(SimRead.PermissionDenied)
        val collector = collectorFor(source)

        collector.events().test {
            collector.status.first { it == SimChangeCollector.Status.PERMISSION_DENIED }
            assertThat(collector.slots.value).isEmpty()

            source.next = slots(present(0, TestIccids.FIRST))
            source.trigger()
            collector.status.first { it == SimChangeCollector.Status.RUNNING }
            expectNoEvents()

            source.next = slots(absent(0))
            source.trigger()
            assertThat(awaitItem().sim_changed!!.change).isEqualTo(Change.CHANGE_REMOVED)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun permissionLostLaterKeepsTheLastKnownStateWithoutFalseRemoval() = runTest {
        val source = FakeSimStateSource(slots(present(0, TestIccids.FIRST)))
        val collector = collectorFor(source)

        collector.events().test {
            source.awaitReads(1)
            source.next = SimRead.PermissionDenied
            source.trigger()
            collector.status.first { it == SimChangeCollector.Status.PERMISSION_DENIED }
            expectNoEvents()
            assertThat(collector.slots.value.single().present).isTrue()

            source.next = slots(present(0, TestIccids.FIRST))
            source.trigger()
            collector.status.first { it == SimChangeCollector.Status.RUNNING }
            expectNoEvents()
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun failedReadsKeepTheStateAndTheNextReadContinues() = runTest {
        val source = FakeSimStateSource(slots(present(0, TestIccids.FIRST)))
        val collector = collectorFor(source)

        collector.events().test {
            source.awaitReads(1)
            source.readFailure = IllegalStateException("telephony restarting")
            source.trigger()
            collector.status.first { it == SimChangeCollector.Status.READ_FAILED }

            source.readFailure = null
            source.next = SimRead.Failed("telephony service not available")
            source.trigger()
            source.awaitReads(3)
            assertThat(collector.status.value).isEqualTo(SimChangeCollector.Status.READ_FAILED)
            expectNoEvents()

            source.next = slots(absent(0))
            source.trigger()
            val body = awaitItem().sim_changed!!
            assertThat(body.change).isEqualTo(Change.CHANGE_REMOVED)
            assertThat(body.iccid_hash).isEqualTo(hasher.idHashOf(TestIccids.FIRST))
            assertThat(collector.status.value).isEqualTo(SimChangeCollector.Status.RUNNING)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun hasherFailurePublishesTheEventWithoutAHashAndNeverTheRawIccid() = runTest {
        val source = FakeSimStateSource(slots(absent(0)))
        val collector = collectorFor(source)
        hasher.failure = IllegalStateException("secret not available")

        collector.events().test {
            source.awaitReads(1)
            source.next = slots(present(0, TestIccids.FIRST))
            source.trigger()

            val event = awaitItem()
            assertThat(event.sim_changed!!.change).isEqualTo(Change.CHANGE_INSERTED)
            assertThat(event.sim_changed!!.iccid_hash).isNull()
            assertThat(event.toString()).doesNotContain(TestIccids.FIRST)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun unreadableIccidStillDetectsASwapThroughTheSubscriptionId() = runTest {
        val source = FakeSimStateSource(slots(present(0, iccid = "", subscriptionId = 1)))
        val collector = collectorFor(source)

        collector.events().test {
            source.awaitReads(1)
            source.next = slots(present(0, iccid = "", subscriptionId = 2))
            source.trigger()

            val body = awaitItem().sim_changed!!
            assertThat(body.change).isEqualTo(Change.CHANGE_ICCID_CHANGED)
            assertThat(body.iccid_hash).isNull()
            assertThat(hasher.hashedInputs).isEmpty()
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun absentSlotsAreNeverHashed() = runTest {
        val source = FakeSimStateSource(slots(SimSlotReading(0, CardPresence.ABSENT, 1, TestIccids.FIRST, false, null)))
        val collector = collectorFor(source)

        collector.events().test {
            source.awaitReads(1)
            collector.status.first { it == SimChangeCollector.Status.RUNNING }
            assertThat(hasher.hashedInputs).isEmpty()
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun secondCollectionWhileActiveFails() = runTest {
        val source = FakeSimStateSource(slots(absent(0)))
        val collector = collectorFor(source)

        collector.events().test {
            source.awaitReads(1)
            assertFailsWith<IllegalStateException> { collector.events().collect {} }
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun cancellationStopsTheCollectorAndAllowsANewCollection() = runTest {
        val source = FakeSimStateSource(slots(absent(0)))
        val collector = collectorFor(source)
        assertThat(collector.status.value).isEqualTo(SimChangeCollector.Status.STOPPED)

        collector.events().test {
            source.awaitReads(1)
            cancelAndIgnoreRemainingEvents()
        }
        collector.status.first { it == SimChangeCollector.Status.STOPPED }

        collector.events().test {
            source.awaitReads(2)
            collector.status.first { it == SimChangeCollector.Status.RUNNING }
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun swapWhileTheAppWasOffIsReportedOnTheFirstRead() = runTest {
        val store = FakeIdentityStore(mapOf(0 to storedPresent(TestIccids.FIRST, subscriptionId = 1)))
        val source = FakeSimStateSource(slots(present(0, TestIccids.SECOND, subscriptionId = 2)))
        val collector = collectorFor(source, store)

        collector.events().test {
            val body = awaitItem().sim_changed!!
            assertThat(body.change).isEqualTo(Change.CHANGE_ICCID_CHANGED)
            assertThat(body.iccid_hash).isEqualTo(hasher.idHashOf(TestIccids.SECOND))
            cancelAndIgnoreRemainingEvents()
        }
        assertThat(store.stored.getValue(0).iccidHash).isEqualTo(hasher.idHashOf(TestIccids.SECOND))
        assertThat(collector.identityStoreFailed.value).isFalse()
    }

    @Test
    fun sameCardAsLastRunPublishesNothing() = runTest {
        val store = FakeIdentityStore(mapOf(0 to storedPresent(TestIccids.FIRST, subscriptionId = 1)))
        val source = FakeSimStateSource(slots(present(0, TestIccids.FIRST, subscriptionId = 1)))
        val collector = collectorFor(source, store)

        collector.events().test {
            source.awaitReads(1)
            collector.status.first { it == SimChangeCollector.Status.RUNNING }
            expectNoEvents()
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun removalWhileTheAppWasOffIsReportedOnTheFirstRead() = runTest {
        val store = FakeIdentityStore(mapOf(1 to storedPresent(TestIccids.FIRST, subscriptionId = 4)))
        val source = FakeSimStateSource(slots(absent(0), absent(1)))
        val collector = collectorFor(source, store)

        collector.events().test {
            val event = awaitItem()
            assertThat(event.sim).isEqualTo(1)
            assertThat(event.sim_changed!!.change).isEqualTo(Change.CHANGE_REMOVED)
            assertThat(event.sim_changed!!.iccid_hash).isEqualTo(hasher.idHashOf(TestIccids.FIRST))
            cancelAndIgnoreRemainingEvents()
        }
        assertThat(store.stored.getValue(1).present).isFalse()
    }

    @Test
    fun savedIdentitiesNeverHoldTheRawIccid() = runTest {
        val store = FakeIdentityStore()
        val source = FakeSimStateSource(slots(present(0, TestIccids.FIRST), absent(1)))
        val collector = collectorFor(source, store)

        collector.events().test {
            source.awaitReads(1)
            collector.status.first { it == SimChangeCollector.Status.RUNNING }
            cancelAndIgnoreRemainingEvents()
        }
        assertThat(store.saves).isNotEmpty()
        val text = store.saves.joinToString()
        TestIccids.FIRST.windowed(8).forEach { assertThat(text).doesNotContain(it) }
    }

    @Test
    fun unchangedIdentitiesAreNotSavedAgain() = runTest {
        val store = FakeIdentityStore()
        val source = FakeSimStateSource(slots(present(0, TestIccids.FIRST)))
        val collector = collectorFor(source, store)

        collector.events().test {
            source.awaitReads(1)
            repeat(3) { source.trigger() }
            source.awaitReads(2)
            collector.status.first { it == SimChangeCollector.Status.RUNNING }
            cancelAndIgnoreRemainingEvents()
        }
        assertThat(store.saves).hasSize(1)
    }

    @Test
    fun loadFailureMakesTheFirstReadABaselineAndSetsTheStoreFlag() = runTest {
        val store = FakeIdentityStore(mapOf(0 to storedPresent(TestIccids.FIRST, subscriptionId = 1)))
        store.loadFailure = IllegalStateException("store locked")
        store.saveFailure = IllegalStateException("store locked")
        val source = FakeSimStateSource(slots(present(0, TestIccids.SECOND, subscriptionId = 2)))
        val collector = collectorFor(source, store)

        collector.events().test {
            source.awaitReads(1)
            collector.status.first { it == SimChangeCollector.Status.RUNNING }
            expectNoEvents()
            assertThat(collector.identityStoreFailed.value).isTrue()

            // The store recovers: the next save clears the flag, and changes are still found.
            store.saveFailure = null
            source.next = slots(absent(0))
            source.trigger()
            assertThat(awaitItem().sim_changed!!.change).isEqualTo(Change.CHANGE_REMOVED)
            assertThat(collector.identityStoreFailed.value).isFalse()
            cancelAndIgnoreRemainingEvents()
        }
        assertThat(store.stored.getValue(0).present).isFalse()
    }

    @Test
    fun saveFailureSetsTheStoreFlagAndIsRetriedAfterTheNextRead() = runTest {
        val store = FakeIdentityStore()
        store.saveFailure = IllegalStateException("disk full")
        val source = FakeSimStateSource(slots(present(0, TestIccids.FIRST)))
        val collector = collectorFor(source, store)

        collector.events().test {
            source.awaitReads(1)
            collector.identityStoreFailed.first { it }
            assertThat(store.saves).isEmpty()

            store.saveFailure = null
            source.trigger()
            collector.identityStoreFailed.first { !it }
            assertThat(store.saves).hasSize(1)
            expectNoEvents()
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun noRegisteredListenerGivesNoTriggersStatus() = runTest {
        val source = FakeSimStateSource(slots(present(0, TestIccids.FIRST)))
        source.triggersUnavailable = true
        val collector = collectorFor(source)

        collector.events().test {
            collector.status.first { it == SimChangeCollector.Status.NO_TRIGGERS }
            expectNoEvents()
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun slotMissingFromOneReadIsKeptUntilAConfirmedSlotCountDropsIt() = runTest {
        val source = FakeSimStateSource(
            slots(present(0, TestIccids.FIRST, subscriptionId = 1), present(1, TestIccids.SECOND, subscriptionId = 2)),
        )
        val collector = collectorFor(source)

        collector.events().test {
            source.awaitReads(1)
            source.next = slots(present(0, TestIccids.FIRST, subscriptionId = 1))
            source.trigger()
            source.awaitReads(2)
            expectNoEvents()
            assertThat(collector.slots.value).hasSize(2)

            source.next = SimRead.Slots(
                slots = listOf(present(0, TestIccids.FIRST, subscriptionId = 1)),
                confirmedSlotCount = 1,
            )
            source.trigger()
            collector.slots.first { it.size == 1 }
            expectNoEvents()
            cancelAndIgnoreRemainingEvents()
        }
    }

    private fun storedPresent(iccid: String, subscriptionId: Int): StoredIdentity = StoredIdentity(
        present = true,
        iccidHash = hasher.idHashOf(iccid),
        subscriptionId = subscriptionId,
        esim = false,
        homePlmn = TEST_PLMN,
    )

    private companion object {
        // Neither value holds an 8-digit window of a test ICCID.
        const val ELAPSED_NS: Long = 7_000_000_042L
        const val WALL_MS: Long = 1_767_225_613_000L
    }
}
