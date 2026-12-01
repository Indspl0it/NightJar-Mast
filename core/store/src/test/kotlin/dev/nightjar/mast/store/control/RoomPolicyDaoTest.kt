package dev.nightjar.mast.store.control

import app.cash.turbine.test
import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.store.api.ALL_SIMS
import dev.nightjar.mast.store.api.DesiredStateRow
import dev.nightjar.mast.store.api.PolicyOverrideRow
import dev.nightjar.mast.store.api.PolicyStateRow
import dev.nightjar.mast.store.api.PolicyTriggerRow
import kotlin.test.assertFailsWith
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class RoomPolicyDaoTest {
    private lateinit var db: ControlTestDatabase
    private lateinit var dao: RoomPolicyDao

    @Before
    fun setUp() {
        db = ControlTestDatabase.create()
        dao = db.policyDao()
    }

    @After
    fun tearDown() = db.close()

    private fun desired(simId: Long, featureId: String, value: String = "on") =
        DesiredStateRow(simId = simId, featureId = featureId, value = value, source = "preset", computedMs = 1_000)

    private fun trigger(kind: String = "schedule") =
        PolicyTriggerRow(kind = kind, config = "{}", overlay = "{\"block_2g\":true}", enabled = true)

    // ----- policy_state -----

    @Test
    fun upsertStateKeepsOneRowPerSimIncludingTheGlobalRow() = runTest {
        dao.upsertState(PolicyStateRow(simId = ALL_SIMS, level = "watch", updatedMs = 1))
        val lockdown = PolicyStateRow(
            simId = ALL_SIMS,
            level = "lockdown",
            lockdownActive = true,
            lockdownEndKind = "one_hour",
            lockdownEndValue = "3600000",
            lockdownStartedMs = 2,
            updatedMs = 2,
        )
        dao.upsertState(lockdown)

        assertThat(dao.state(ALL_SIMS)).isEqualTo(lockdown)
        assertThat(dao.state(1)).isNull()
    }

    @Test
    fun observeStatesEmitsEachChangeOrderedBySimId() = runTest {
        dao.observeStates().test {
            assertThat(awaitItem()).isEmpty()
            dao.upsertState(PolicyStateRow(simId = 2, level = "guard", updatedMs = 1))
            assertThat(awaitItem().map { it.simId }).containsExactly(2L)
            dao.upsertState(PolicyStateRow(simId = ALL_SIMS, level = "watch", updatedMs = 1))
            assertThat(awaitItem().map { it.simId }).containsExactly(ALL_SIMS, 2L).inOrder()
            cancelAndIgnoreRemainingEvents()
        }
    }

    // ----- policy_overrides -----

    @Test
    fun overridesUpsertDeleteAndObserveInKeyOrder() = runTest {
        dao.observeOverrides().test {
            assertThat(awaitItem()).isEmpty()
            dao.upsertOverride(PolicyOverrideRow(simId = 1, featureId = "block_2g", value = "true", setMs = 1))
            assertThat(awaitItem()).hasSize(1)
            dao.upsertOverride(PolicyOverrideRow(simId = 1, featureId = "block_2g", value = "false", setMs = 2))
            assertThat(awaitItem().single().value).isEqualTo("false")
            dao.upsertOverride(PolicyOverrideRow(simId = ALL_SIMS, featureId = "z_feature", value = "1", setMs = 3))
            assertThat(awaitItem().map { it.simId to it.featureId })
                .containsExactly(ALL_SIMS to "z_feature", 1L to "block_2g").inOrder()

            assertThat(dao.deleteOverride(1, "block_2g")).isTrue()
            assertThat(awaitItem().map { it.featureId }).containsExactly("z_feature")
            assertThat(dao.deleteOverride(1, "block_2g")).isFalse()
            cancelAndIgnoreRemainingEvents()
        }
    }

    // ----- policy_triggers -----

    @Test
    fun triggersInsertWithNewIdsUpdateAndDelete() = runTest {
        val first = dao.insertTrigger(trigger())
        val second = dao.insertTrigger(trigger(kind = "geofence"))
        assertThat(second).isGreaterThan(first)

        val activated = trigger().copy(id = first, active = true, lastChangeMs = 5)
        assertThat(dao.updateTrigger(activated)).isTrue()
        assertThat(dao.updateTrigger(trigger().copy(id = 999))).isFalse()

        assertThat(dao.deleteTrigger(second)).isTrue()
        assertThat(dao.deleteTrigger(second)).isFalse()

        dao.observeTriggers().test {
            assertThat(awaitItem()).containsExactly(activated)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun newTriggerIsInactiveByDefault() = runTest {
        val id = dao.insertTrigger(trigger())
        dao.observeTriggers().test {
            val stored = awaitItem().single()
            assertThat(stored.id).isEqualTo(id)
            assertThat(stored.active).isFalse()
            assertThat(stored.lastChangeMs).isNull()
            cancelAndIgnoreRemainingEvents()
        }
    }

    // ----- desired_state -----

    @Test
    fun replaceDesiredStateReplacesOnlyThatSim() = runTest {
        dao.replaceDesiredState(1, listOf(desired(1, "b_feature"), desired(1, "a_feature")))
        dao.replaceDesiredState(2, listOf(desired(2, "a_feature")))

        dao.replaceDesiredState(1, listOf(desired(1, "c_feature", value = "off")))

        assertThat(dao.desiredState(1)).containsExactly(desired(1, "c_feature", value = "off"))
        assertThat(dao.desiredState(2)).containsExactly(desired(2, "a_feature"))
    }

    @Test
    fun desiredStateIsOrderedByFeatureId() = runTest {
        dao.replaceDesiredState(1, listOf(desired(1, "b_feature"), desired(1, "a_feature")))
        assertThat(dao.desiredState(1).map { it.featureId }).containsExactly("a_feature", "b_feature").inOrder()
    }

    @Test
    fun replaceWithAnEmptyListClearsTheSim() = runTest {
        dao.replaceDesiredState(1, listOf(desired(1, "a_feature")))
        dao.replaceDesiredState(1, emptyList())
        assertThat(dao.desiredState(1)).isEmpty()
    }

    @Test
    fun replaceWithARowOfAnotherSimThrowsAndChangesNothing() = runTest {
        dao.replaceDesiredState(1, listOf(desired(1, "a_feature")))
        assertFailsWith<IllegalArgumentException> {
            dao.replaceDesiredState(1, listOf(desired(1, "b_feature"), desired(2, "c_feature")))
        }
        assertThat(dao.desiredState(1)).containsExactly(desired(1, "a_feature"))
        assertThat(dao.desiredState(2)).isEmpty()
    }

    @Test
    fun observeDesiredStateEmitsOneListPerReplace() = runTest {
        dao.observeDesiredState(1).test {
            assertThat(awaitItem()).isEmpty()
            dao.replaceDesiredState(1, listOf(desired(1, "a_feature"), desired(1, "b_feature")))
            assertThat(awaitItem()).hasSize(2)
            dao.replaceDesiredState(1, listOf(desired(1, "c_feature")))
            assertThat(awaitItem().map { it.featureId }).containsExactly("c_feature")
            cancelAndIgnoreRemainingEvents()
        }
    }
}
