package dev.nightjar.mast.core.api.model.policy

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.dal.api.plugin.SimSlot
import org.junit.Test
import kotlin.test.assertFailsWith

class PolicyStateTest {

    @Test
    fun withoutLockdownTheEffectiveLevelIsTheChosenLevel() {
        val state = PolicyState(sim = SimSlot(0), level = Level.GUARD, updatedMs = 1_000L)

        assertThat(state.lockdown).isNull()
        assertThat(state.effectiveLevel).isEqualTo(Level.GUARD)
    }

    @Test
    fun anActiveLockdownMakesTheEffectiveLevelLockdown() {
        val state = PolicyState(
            sim = SimSlot.DEVICE,
            level = Level.WATCH,
            lockdown = ActiveLockdown(LockdownEnd.UNTIL_STOPPED, startedMs = 5_000L),
            updatedMs = 5_000L,
        )

        assertThat(state.level).isEqualTo(Level.WATCH)
        assertThat(state.effectiveLevel).isEqualTo(Level.LOCKDOWN)
        assertThat(state.sim.isDevice).isTrue()
    }

    @Test
    fun oneHourLockdownEndsSixtyMinutesAfterItStarts() {
        val lockdown = ActiveLockdown.oneHour(startedMs = 10_000L)

        assertThat(lockdown.end).isEqualTo(LockdownEnd.ONE_HOUR)
        assertThat(lockdown.untilMs).isEqualTo(10_000L + 3_600_000L)
        assertThat(lockdown.placeKey).isNull()
    }

    @Test
    fun oneHourLockdownNeedsAnEndTime() {
        assertFailsWith<IllegalArgumentException> {
            ActiveLockdown(LockdownEnd.ONE_HOUR, startedMs = 0L)
        }
    }

    @Test
    fun lockdownCannotEndBeforeItStarts() {
        assertFailsWith<IllegalArgumentException> {
            ActiveLockdown(LockdownEnd.ONE_HOUR, startedMs = 100L, untilMs = 99L)
        }
    }

    @Test
    fun hereLockdownNeedsAPlaceKey() {
        assertFailsWith<IllegalArgumentException> {
            ActiveLockdown(LockdownEnd.HERE, startedMs = 0L)
        }
        assertFailsWith<IllegalArgumentException> {
            ActiveLockdown(LockdownEnd.HERE, startedMs = 0L, placeKey = "")
        }
        val here = ActiveLockdown(LockdownEnd.HERE, startedMs = 0L, placeKey = "place-1")
        assertThat(here.placeKey).isEqualTo("place-1")
    }

    @Test
    fun untilStoppedLockdownHasNoEndTimeAndNoPlace() {
        assertFailsWith<IllegalArgumentException> {
            ActiveLockdown(LockdownEnd.UNTIL_STOPPED, startedMs = 0L, untilMs = 1L)
        }
        assertFailsWith<IllegalArgumentException> {
            ActiveLockdown(LockdownEnd.UNTIL_STOPPED, startedMs = 0L, placeKey = "place-1")
        }
    }

    @Test
    fun desiredStateEntryHoldsItsFields() {
        val entry = DesiredStateEntry(
            sim = SimSlot(1),
            featureId = "block_2g",
            value = "on",
            source = "level",
            computedMs = 42L,
        )

        assertThat(entry.sim).isEqualTo(SimSlot(1))
        assertThat(entry.featureId).isEqualTo("block_2g")
        assertThat(entry.value).isEqualTo("on")
        assertThat(entry.source).isEqualTo("level")
        assertThat(entry.computedMs).isEqualTo(42L)
    }

    @Test
    fun desiredStateEntryNeedsAFeatureId() {
        assertFailsWith<IllegalArgumentException> {
            DesiredStateEntry(SimSlot(0), featureId = "", value = "on", source = "level", computedMs = 0L)
        }
    }
}
