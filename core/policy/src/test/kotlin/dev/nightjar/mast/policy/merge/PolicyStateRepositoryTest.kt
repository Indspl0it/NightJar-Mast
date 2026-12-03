package dev.nightjar.mast.policy.merge

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.fakes.plugin.FakeEventBus
import dev.nightjar.mast.core.api.fakes.store.FakePolicyStateStore
import dev.nightjar.mast.core.api.model.policy.ActiveLockdown
import dev.nightjar.mast.core.api.model.policy.DesiredStateEntry
import dev.nightjar.mast.core.api.model.policy.Level
import dev.nightjar.mast.core.api.model.policy.PolicyState
import dev.nightjar.mast.core.api.store.PolicyStateStore
import dev.nightjar.mast.dal.api.plugin.SimSlot
import java.io.IOException
import kotlinx.coroutines.test.runTest
import org.junit.Test

class PolicyStateRepositoryTest {

    private val sim0 = SimSlot(0)
    private val sim1 = SimSlot(1)
    private val store = FakePolicyStateStore()
    private val bus = FakeEventBus()
    private val clock = object : PolicyClock {
        var wall = 1_700_000_000_000L
        override fun wallMs(): Long = wall
        override fun elapsedNs(): Long = 5_000_000_000L
    }
    private val repo = PolicyStateRepository(store, bus, clock)

    private fun entry(sim: SimSlot, key: String, value: String, computedMs: Long = clock.wall) =
        DesiredStateEntry(sim, key, value, "preset", computedMs)

    @Test
    fun aFreshInstallGivesGuardForEverySimWithoutWriting() = runTest {
        val states = repo.loadAll(listOf(sim0, sim1))

        assertThat(states.map { it.level }).containsExactly(Level.GUARD, Level.GUARD)
        assertThat(states.map { it.lockdown }).containsExactly(null, null)
        assertThat(store.get(sim0)).isNull()
    }

    @Test
    fun aLevelChangeWritesOneRowAndPublishesOneEvent() = runTest {
        val state = PolicyState(sim0, Level.LOCKDOWN, updatedMs = clock.wall)

        val result = repo.commit(state, listOf(entry(sim0, "block_3g", "on"), entry(sim0, "block_2g", "on")))

        assertThat(result.changed).isTrue()
        assertThat(store.get(sim0)).isEqualTo(state)
        assertThat(repo.desired(sim0).map { it.featureId }).containsExactly("block_2g", "block_3g").inOrder()
        val event = bus.publishedEvents.single()
        assertThat(event.sim).isEqualTo(0)
        assertThat(event.backend).isEqualTo(PolicyStateRepository.BACKEND)
        assertThat(event.generic_event!!.type).isEqualTo(PolicyStateRepository.EVENT_TYPE)
        assertThat(event.generic_event!!.fields["level"]).isEqualTo("lockdown")
        assertThat(event.generic_event!!.fields["features"]).isEqualTo("2")
    }

    @Test
    fun aCommitWithNothingNewPublishesNoEvent() = runTest {
        val state = PolicyState(sim0, Level.GUARD, updatedMs = clock.wall)
        repo.commit(state, listOf(entry(sim0, "block_2g", "on")))
        clock.wall += 60_000

        // Only the computed time differs: that is not a change.
        val again = repo.commit(state.copy(updatedMs = clock.wall), listOf(entry(sim0, "block_2g", "on")))

        assertThat(again.changed).isFalse()
        assertThat(bus.publishedEvents).hasSize(1)
        assertThat(store.get(sim0)!!.updatedMs).isEqualTo(clock.wall)
    }

    @Test
    fun aChangedDesiredValueOrLockdownIsAChange() = runTest {
        val state = PolicyState(sim0, Level.GUARD, updatedMs = clock.wall)
        repo.commit(state, listOf(entry(sim0, "block_2g", "on")))

        assertThat(repo.commit(state, listOf(entry(sim0, "block_2g", "suspended:emergency"))).changed).isTrue()
        val locked = state.copy(lockdown = ActiveLockdown.oneHour(clock.wall))
        assertThat(repo.commit(locked, listOf(entry(sim0, "block_2g", "suspended:emergency"))).changed).isTrue()
        assertThat(bus.publishedEvents.last().generic_event!!.fields["effective_level"]).isEqualTo("lockdown")
        assertThat(bus.publishedEvents.last().generic_event!!.fields["lockdown_end"]).isEqualTo("one_hour")
    }

    @Test
    fun aCommitKeepsTheDesiredStateOfTheOtherSim() = runTest {
        repo.commit(PolicyState(sim1, Level.WATCH, updatedMs = clock.wall), listOf(entry(sim1, "block_2g", "off")))

        repo.commit(PolicyState(sim0, Level.GUARD, updatedMs = clock.wall), listOf(entry(sim0, "block_2g", "on")))

        assertThat(repo.desired(sim1).single().value).isEqualTo("off")
        assertThat(repo.desired(sim0).single().value).isEqualTo("on")
    }

    @Test
    fun theStateComesBackAfterARestart() = runTest {
        val locked = PolicyState(sim0, Level.WATCH, ActiveLockdown.oneHour(clock.wall), clock.wall)
        repo.commit(locked, listOf(entry(sim0, "block_2g", "on")))

        val restarted = PolicyStateRepository(store, FakeEventBus(), clock)

        assertThat(restarted.load(sim0)).isEqualTo(locked)
        assertThat(restarted.load(sim0).effectiveLevel).isEqualTo(Level.LOCKDOWN)
        assertThat(restarted.desired(sim0).single().featureId).isEqualTo("block_2g")
    }

    @Test
    fun entriesForAnotherSimOrTwiceTheSameFeatureAreRefused() = runTest {
        val state = PolicyState(sim0, Level.GUARD, updatedMs = clock.wall)

        val otherSim = runCatching { repo.commit(state, listOf(entry(sim1, "block_2g", "on"))) }
        val twice = runCatching { repo.commit(state, listOf(entry(sim0, "block_2g", "on"), entry(sim0, "block_2g", "off"))) }

        assertThat(otherSim.exceptionOrNull()).isInstanceOf(IllegalArgumentException::class.java)
        assertThat(twice.exceptionOrNull()).isInstanceOf(IllegalArgumentException::class.java)
        assertThat(store.get(sim0)).isNull()
        assertThat(bus.publishedEvents).isEmpty()
    }

    @Test
    fun aStoreFailurePublishesNoEventAndKeepsTheOldRow() = runTest {
        val failing = object : PolicyStateStore by store {
            override suspend fun replaceDesired(entries: List<DesiredStateEntry>) {
                throw IOException("disk full")
            }
        }
        val failingRepo = PolicyStateRepository(failing, bus, clock)

        val result = runCatching {
            failingRepo.commit(PolicyState(sim0, Level.LOCKDOWN, updatedMs = clock.wall), listOf(entry(sim0, "block_2g", "on")))
        }

        assertThat(result.exceptionOrNull()).isInstanceOf(IOException::class.java)
        assertThat(bus.publishedEvents).isEmpty()
        // The desired entries are written first, so the failure leaves no new row behind.
        assertThat(store.get(sim0)).isNull()
    }

    @Test
    fun setLevelKeepsTheLockdownAndTheDesiredEntries() = runTest {
        val locked = PolicyState(sim0, Level.GUARD, ActiveLockdown.oneHour(clock.wall), updatedMs = clock.wall)
        repo.commit(locked, listOf(entry(sim0, "block_2g", "on")))
        clock.wall += 1_000

        val result = repo.setLevel(sim0, Level.WATCH)

        assertThat(result.changed).isTrue()
        assertThat(store.get(sim0)!!.level).isEqualTo(Level.WATCH)
        assertThat(store.get(sim0)!!.lockdown).isEqualTo(locked.lockdown)
        assertThat(store.get(sim0)!!.updatedMs).isEqualTo(clock.wall)
        assertThat(repo.desired(sim0).map { it.featureId }).containsExactly("block_2g")
        assertThat(bus.publishedEvents.last().generic_event!!.fields["level"]).isEqualTo("watch")
        assertThat(bus.publishedEvents.last().generic_event!!.fields["features"]).isEqualTo("1")
    }

    @Test
    fun setLevelToTheSameLevelPublishesNoEvent() = runTest {
        repo.setLevel(sim1, Level.WATCH)
        val events = bus.publishedEvents.size

        val again = repo.setLevel(sim1, Level.WATCH)

        assertThat(again.changed).isFalse()
        assertThat(bus.publishedEvents).hasSize(events)
    }

    @Test
    fun commitDesiredKeepsALevelThatChangedAfterTheMergeRead() = runTest {
        repo.commit(PolicyState(sim0, Level.GUARD, updatedMs = clock.wall), emptyList())
        // The user sets Watch while a merge that read Guard is still running.
        repo.setLevel(sim0, Level.WATCH)

        repo.commitDesired(sim0, listOf(entry(sim0, "block_2g", "on")), nowMs = clock.wall + 5)

        assertThat(store.get(sim0)!!.level).isEqualTo(Level.WATCH)
        assertThat(store.get(sim0)!!.updatedMs).isEqualTo(clock.wall + 5)
        assertThat(repo.desired(sim0).single().value).isEqualTo("on")
    }

    @Test
    fun aLevelWriteWithoutAnnounceStartsNoPassOnTheOldEntries() = runTest {
        repo.commit(PolicyState(sim0, Level.GUARD, updatedMs = clock.wall), listOf(entry(sim0, "block_2g", "on")))
        val events = bus.publishedEvents.size

        val result = repo.setLevel(sim0, Level.WATCH, announce = false)

        assertThat(result.changed).isTrue()
        assertThat(store.get(sim0)!!.level).isEqualTo(Level.WATCH)
        assertThat(bus.publishedEvents).hasSize(events)

        // The merge of the new level commits its entries: that commit publishes the one event.
        repo.commitDesired(sim0, listOf(entry(sim0, "block_2g", "off")), nowMs = clock.wall + 5)

        assertThat(bus.publishedEvents).hasSize(events + 1)
        assertThat(bus.publishedEvents.last().generic_event!!.fields["level"]).isEqualTo("watch")
    }

    @Test
    fun announcePublishesOneEventWithTheStoredLevel() = runTest {
        repo.commit(PolicyState(sim1, Level.WATCH, updatedMs = clock.wall), emptyList())
        val events = bus.publishedEvents.size

        repo.announce(sim1)

        assertThat(bus.publishedEvents).hasSize(events + 1)
        assertThat(bus.publishedEvents.last().sim).isEqualTo(1)
        assertThat(bus.publishedEvents.last().generic_event!!.fields["level"]).isEqualTo("watch")
    }
}
