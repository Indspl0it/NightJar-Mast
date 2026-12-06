package dev.nightjar.mast.policy.autoblock

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.fakes.plugin.FakeEventBus
import dev.nightjar.mast.core.api.model.AreaKey
import dev.nightjar.mast.core.api.model.CellKeys
import dev.nightjar.mast.core.api.model.tower.TowerState
import dev.nightjar.mast.core.api.model.tower.TowerStateMark
import dev.nightjar.mast.core.api.model.tower.TowerStateSetter
import dev.nightjar.mast.dal.api.plugin.SimSlot
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import nightjar.contract.v1.CellObserved
import nightjar.contract.v1.Confidence
import nightjar.contract.v1.EnforcementEvent
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.RegistrationState
import nightjar.contract.v1.Source
import org.junit.Test

// Synthetic test data only: test PLMN 001-01, no real cell or area.

@OptIn(ExperimentalCoroutinesApi::class)
class AutoBlockCoordinatorTest {
    private val cellA = CellKeys.global("lte", "001", "01", 7L, 100L)
    private val cellB = CellKeys.global("lte", "001", "01", 7L, 200L)
    private val areaA = requireNotNull(AreaKey.tower("001-01", 7L))
    private val areaB = requireNotNull(AreaKey.tower("001-01", 9L))

    private class FakeLedger(var state: AutoBlockLedgerState = AutoBlockLedgerState(), var fails: Boolean = false) : AutoBlockLedger {
        var saves = 0

        override suspend fun load(): AutoBlockLedgerState = state

        override suspend fun save(state: AutoBlockLedgerState): Boolean {
            saves += 1
            if (fails) return false
            this.state = state
            return true
        }
    }

    private class FakeNotices : AutoBlockNotices {
        val log = mutableListOf<String>()

        override fun blocked(sim: SimSlot, cellKey: String) {
            log += "blocked:${sim.index}:$cellKey"
        }

        override fun lifted(sim: SimSlot, cellKey: String) {
            log += "lifted:${sim.index}:$cellKey"
        }

        override fun failed(sim: SimSlot, cellKey: String) {
            log += "failed:${sim.index}:$cellKey"
        }
    }

    private class FakeProbe(var answer: Boolean? = true) : AppliedBlockProbe {
        override suspend fun isApplied(sim: SimSlot): Boolean? = answer
    }

    private fun mark(cell: String, area: AreaKey? = areaA, at: Long = 1_000L) =
        TowerStateMark(cell, TowerState.UNTRUSTED, TowerStateSetter.APP, area, at)

    private class Rig(
        private val scope: TestScope,
        val ledger: FakeLedger = FakeLedger(),
        val probe: FakeProbe = FakeProbe(),
        initialMarks: List<TowerStateMark> = emptyList(),
        initialAreas: List<AreaKey> = emptyList(),
    ) {
        val bus = FakeEventBus(capacity = 256)
        val notices = FakeNotices()
        val marks = MutableStateFlow(initialMarks)
        val user = MutableStateFlow<Set<String>>(emptySet())
        val areas = MutableStateFlow(initialAreas)
        val coordinator = AutoBlockCoordinator(bus, marks, user, areas, ledger, notices, probe, wallMs = { WALL_MS })
        val job: Job = coordinator.start(scope.backgroundScope)
        private var seq = 0L

        init {
            scope.runCurrent()
        }

        val activeCell: String? get() = coordinator.active.value?.cellKey

        private fun event(sim: Int) = NormalizedEvent(
            seq = ++seq,
            ts_elapsed_ns = seq * 1_000_000L,
            sim = sim,
            source = Source.SOURCE_APP,
            confidence = Confidence.CONFIDENCE_HIGH,
            backend = "test",
            ts_wall_ms = WALL_MS,
            schema_minor = 1,
        )

        private suspend fun publish(event: NormalizedEvent) {
            bus.publish(listOf(event))
            scope.runCurrent()
        }

        suspend fun registration(sim: Int, state: RegistrationState.State, simPresent: Boolean = true) =
            publish(event(sim).copy(registration_state = RegistrationState(state = state, sim_present = simPresent)))

        suspend fun registeredOn(sim: Int, cellKey: String) = publish(
            event(sim).copy(
                cell_observed = CellObserved(cell = CellKeys.toProto(cellKey), serving = true, registered = true),
            ),
        )

        /** The change of the avoid feature as the runtime publishes it: the device-wide copy by default. */
        suspend fun change(
            sim: Int,
            phase: EnforcementEvent.Phase,
            deviceWide: Boolean = true,
            feature: String = "avoid_suspect_cell",
        ) = publish(
            event(if (deviceWide) -1 else sim).copy(
                enforcement_event = EnforcementEvent(
                    feature_id = feature,
                    action_id = feature,
                    txn_id = 9,
                    phase = phase,
                    target = "$feature/sim$sim",
                ),
            ),
        )

        /** A block that begins and is applied on [sim]. */
        suspend fun applyBlock(sim: Int = 0) {
            change(sim, EnforcementEvent.Phase.PHASE_BEGIN)
            change(sim, EnforcementEvent.Phase.PHASE_APPLIED)
        }

        fun kill() {
            job.cancel()
            scope.runCurrent()
        }
    }

    // ---- which tower is blocked ----

    @Test
    fun `an app mark is a block and is the active one`() = runTest {
        val rig = Rig(this, initialMarks = listOf(mark(cellA)))

        assertThat(rig.coordinator.loaded.value).isTrue()
        assertThat(rig.coordinator.blocks.value.map { it.cellKey }).containsExactly(cellA)
        assertThat(rig.activeCell).isEqualTo(cellA)
    }

    @Test
    fun `a phone with no marks has no block and the coordinator is loaded`() = runTest {
        val rig = Rig(this)

        assertThat(rig.coordinator.loaded.value).isTrue()
        assertThat(rig.coordinator.blocks.value).isEmpty()
        assertThat(rig.activeCell).isNull()
    }

    @Test
    fun `a mark that is not an app untrusted mark is not a block`() = runTest {
        val userSet = TowerStateMark(cellA, TowerState.UNTRUSTED, TowerStateSetter.USER, areaA, 1L)
        val suspect = TowerStateMark(cellB, TowerState.SUSPECT, TowerStateSetter.APP, areaA, 2L)

        val rig = Rig(this, initialMarks = listOf(userSet, suspect))

        assertThat(rig.coordinator.blocks.value).isEmpty()
    }

    @Test
    fun `the newest app mark is the active block`() = runTest {
        val rig = Rig(this, initialMarks = listOf(mark(cellA, at = 1_000L), mark(cellB, at = 2_000L)))

        assertThat(rig.coordinator.blocks.value.map { it.cellKey }).containsExactly(cellB, cellA).inOrder()
        assertThat(rig.activeCell).isEqualTo(cellB)
    }

    @Test
    fun `the user's own mark wins and no app block is active while it exists`() = runTest {
        val rig = Rig(this, initialMarks = listOf(mark(cellA)))

        rig.user.value = setOf(cellB)
        runCurrent()

        assertThat(rig.activeCell).isNull()
        // The app block stays listed for the screens. It is not active.
        assertThat(rig.coordinator.blocks.value.map { it.cellKey }).containsExactly(cellA)

        rig.user.value = emptySet()
        runCurrent()

        assertThat(rig.activeCell).isEqualTo(cellA)
    }

    @Test
    fun `a tower that the user marked is not an app block`() = runTest {
        val rig = Rig(this, initialMarks = listOf(mark(cellA)))

        rig.user.value = setOf(cellA)
        runCurrent()

        assertThat(rig.coordinator.blocks.value).isEmpty()
        assertThat(rig.activeCell).isNull()
    }

    @Test
    fun `when the user removes the app mark the block ends and the watch goes`() = runTest {
        val rig = Rig(this, initialMarks = listOf(mark(cellA)))
        rig.applyBlock()

        rig.marks.value = emptyList()
        runCurrent()

        assertThat(rig.activeCell).isNull()
        assertThat(rig.ledger.state.watches).isEmpty()
        // A later loss of service lifts nothing and records nothing.
        rig.registration(0, RegistrationState.State.STATE_NO_SERVICE)
        assertThat(rig.ledger.state.suppressions).isEmpty()
        assertThat(rig.notices.log.filter { it.startsWith("lifted") }).isEmpty()
    }

    // ---- notices and watch ----

    @Test
    fun `an applied block tells the user once and saves a pending watch`() = runTest {
        val rig = Rig(this, initialMarks = listOf(mark(cellA)))

        rig.applyBlock()
        // The SIM copy of the same event changes nothing.
        rig.change(0, EnforcementEvent.Phase.PHASE_APPLIED, deviceWide = false)

        assertThat(rig.notices.log).containsExactly("blocked:0:$cellA")
        assertThat(rig.ledger.state.watches)
            .containsExactly(BlockWatch(0, cellA, BlockPhase.PENDING, applied = true))
    }

    @Test
    fun `the watch is saved before the change runs`() = runTest {
        val rig = Rig(this, initialMarks = listOf(mark(cellA)))

        rig.change(0, EnforcementEvent.Phase.PHASE_BEGIN)

        assertThat(rig.ledger.state.watches).containsExactly(BlockWatch(0, cellA, BlockPhase.PENDING, applied = false))
        assertThat(rig.notices.log).isEmpty()
    }

    @Test
    fun `a change of another feature is ignored`() = runTest {
        val rig = Rig(this, initialMarks = listOf(mark(cellA)))

        rig.change(0, EnforcementEvent.Phase.PHASE_APPLIED, feature = "block_2g")

        assertThat(rig.notices.log).isEmpty()
        assertThat(rig.ledger.state.watches).isEmpty()
    }

    @Test
    fun `a change that switched the feature off is not a block`() = runTest {
        val rig = Rig(this, initialMarks = listOf(mark(cellA)))
        rig.probe.answer = false

        rig.applyBlock()

        assertThat(rig.notices.log).isEmpty()
        assertThat(rig.ledger.state.watches).isEmpty()
    }

    @Test
    fun `a failed block is reported once and is not tried again by the coordinator`() = runTest {
        val rig = Rig(this, initialMarks = listOf(mark(cellA)))

        rig.change(0, EnforcementEvent.Phase.PHASE_BEGIN)
        rig.change(0, EnforcementEvent.Phase.PHASE_FAILED)
        rig.change(0, EnforcementEvent.Phase.PHASE_FAILED, deviceWide = false)

        assertThat(rig.notices.log).containsExactly("failed:0:$cellA")
        assertThat(rig.ledger.state.watches).isEmpty()
        // The tower stays the active block. A later loss of service does not lift a block that never applied.
        assertThat(rig.activeCell).isEqualTo(cellA)
        rig.registration(0, RegistrationState.State.STATE_NO_SERVICE)
        assertThat(rig.ledger.state.suppressions).isEmpty()
    }

    @Test
    fun `a refused block drops its watch without a lift and tells the user once`() = runTest {
        val rig = Rig(this, initialMarks = listOf(mark(cellA)))

        rig.change(0, EnforcementEvent.Phase.PHASE_BEGIN)
        rig.change(0, EnforcementEvent.Phase.PHASE_ABORTED)
        // The device-wide copy and the SIM copy of the same event, and a second refusal of the next pass.
        rig.change(0, EnforcementEvent.Phase.PHASE_ABORTED, deviceWide = false)
        rig.change(0, EnforcementEvent.Phase.PHASE_BEGIN)
        rig.change(0, EnforcementEvent.Phase.PHASE_ABORTED)

        assertThat(rig.ledger.state.watches).isEmpty()
        assertThat(rig.notices.log).containsExactly("failed:0:$cellA")
        // The block stays wanted and no suppression is recorded: a refusal is not a loss of service.
        assertThat(rig.activeCell).isEqualTo(cellA)
        assertThat(rig.ledger.state.suppressions).isEmpty()
    }

    @Test
    fun `an abort of a block that is no longer wanted drops the watch and tells nobody`() = runTest {
        val rig = Rig(this, initialMarks = listOf(mark(cellA)))
        rig.change(0, EnforcementEvent.Phase.PHASE_BEGIN)
        // The user removes the mark while the change starts: the block is no longer wanted.
        rig.marks.value = emptyList()
        runCurrent()
        rig.change(0, EnforcementEvent.Phase.PHASE_ABORTED)

        assertThat(rig.ledger.state.watches).isEmpty()
        assertThat(rig.notices.log).isEmpty()
    }

    @Test
    fun `a block that applies later after a refusal is reported again if it fails again`() = runTest {
        val rig = Rig(this, initialMarks = listOf(mark(cellA)))
        rig.change(0, EnforcementEvent.Phase.PHASE_BEGIN)
        rig.change(0, EnforcementEvent.Phase.PHASE_ABORTED)
        rig.applyBlock()
        rig.change(0, EnforcementEvent.Phase.PHASE_REVERTED)
        rig.change(0, EnforcementEvent.Phase.PHASE_BEGIN)
        rig.change(0, EnforcementEvent.Phase.PHASE_ABORTED)

        assertThat(rig.notices.log).containsExactly("failed:0:$cellA", "blocked:0:$cellA", "failed:0:$cellA").inOrder()
    }

    @Test
    fun `a reverted block drops its watch`() = runTest {
        val rig = Rig(this, initialMarks = listOf(mark(cellA)))
        rig.applyBlock()

        rig.change(0, EnforcementEvent.Phase.PHASE_REVERTED)

        assertThat(rig.ledger.state.watches).isEmpty()
    }

    // ---- call active ----

    @Test
    fun `during a call nothing is applied, so no notice and no lift and the block waits`() = runTest {
        // The enforcement runtime skips the change while a call is active: it publishes no change event.
        val rig = Rig(this, initialMarks = listOf(mark(cellA)))

        rig.registration(0, RegistrationState.State.STATE_NO_SERVICE)
        rig.registration(0, RegistrationState.State.STATE_SEARCHING)

        assertThat(rig.notices.log).isEmpty()
        assertThat(rig.ledger.state.suppressions).isEmpty()
        // The block is still wanted, so the reconciler applies it at the end of the call.
        assertThat(rig.activeCell).isEqualTo(cellA)

        // After the call the block applies and is watched from that moment.
        rig.applyBlock()
        assertThat(rig.notices.log).containsExactly("blocked:0:$cellA")
    }

    // ---- registered elsewhere keeps the block ----

    @Test
    fun `a SIM that registers on another tower keeps the block`() = runTest {
        val rig = Rig(this, initialMarks = listOf(mark(cellA)))
        rig.registeredOn(0, cellA)
        rig.applyBlock()

        rig.registeredOn(0, cellB)

        assertThat(rig.ledger.state.watches).containsExactly(BlockWatch(0, cellA, BlockPhase.HELD, applied = true))
        // A later loss of service keeps the block: the SIM registered elsewhere first.
        rig.registration(0, RegistrationState.State.STATE_NO_SERVICE)
        assertThat(rig.activeCell).isEqualTo(cellA)
        assertThat(rig.ledger.state.suppressions).isEmpty()
        assertThat(rig.notices.log).containsExactly("blocked:0:$cellA")
    }

    @Test
    fun `a SIM that already sits on another tower when the block applies holds at once`() = runTest {
        val rig = Rig(this, initialMarks = listOf(mark(cellA)))
        rig.registeredOn(0, cellB)

        rig.applyBlock()
        rig.registration(0, RegistrationState.State.STATE_NO_SERVICE)

        assertThat(rig.ledger.state.watches.single().phase).isEqualTo(BlockPhase.HELD)
        assertThat(rig.activeCell).isEqualTo(cellA)
    }

    @Test
    fun `a search after the block applied lifts it at once, so the phone never stays unreachable`() = runTest {
        val rig = Rig(this, initialMarks = listOf(mark(cellA)), initialAreas = listOf(areaA))
        rig.registeredOn(0, cellA)
        rig.applyBlock()

        rig.registration(0, RegistrationState.State.STATE_SEARCHING)

        assertThat(rig.activeCell).isNull()
        assertThat(rig.notices.log).containsExactly("blocked:0:$cellA", "lifted:0:$cellA").inOrder()
        assertThat(rig.ledger.state.watches).isEmpty()
        assertThat(rig.ledger.state.suppressions)
            .containsExactly(BlockSuppression(cellA, areaA.text, WALL_MS, SuppressionReason.NO_SERVICE_LIFT))
        // The state that follows changes nothing: the watch is gone, so nothing lifts twice.
        rig.registration(0, RegistrationState.State.STATE_NO_SERVICE)
        assertThat(rig.notices.log).hasSize(2)
    }

    @Test
    fun `a search after the SIM registered on another tower keeps the block`() = runTest {
        val rig = Rig(this, initialMarks = listOf(mark(cellA)))
        rig.registeredOn(0, cellA)
        rig.applyBlock()
        rig.registeredOn(0, cellB)

        rig.registration(0, RegistrationState.State.STATE_SEARCHING)
        rig.registration(0, RegistrationState.State.STATE_NO_SERVICE)

        assertThat(rig.activeCell).isEqualTo(cellA)
        assertThat(rig.ledger.state.watches.single().phase).isEqualTo(BlockPhase.HELD)
        assertThat(rig.ledger.state.suppressions).isEmpty()
    }

    @Test
    fun `a search before the block applied lifts nothing`() = runTest {
        val rig = Rig(this, initialMarks = listOf(mark(cellA)))

        rig.registration(0, RegistrationState.State.STATE_SEARCHING)
        rig.applyBlock()

        // The search came first. No event after the apply shows a loss, so the block stands.
        assertThat(rig.activeCell).isEqualTo(cellA)
        assertThat(rig.ledger.state.watches.single().phase).isEqualTo(BlockPhase.PENDING)
        assertThat(rig.ledger.state.suppressions).isEmpty()
    }

    @Test
    fun `radio off does not lift the block`() = runTest {
        val rig = Rig(this, initialMarks = listOf(mark(cellA)))
        rig.applyBlock()

        rig.registration(0, RegistrationState.State.STATE_DEREGISTERED)

        assertThat(rig.activeCell).isEqualTo(cellA)
        assertThat(rig.ledger.state.suppressions).isEmpty()
    }

    @Test
    fun `a registration of a SIM that is not in the phone is ignored`() = runTest {
        val rig = Rig(this, initialMarks = listOf(mark(cellA)))
        rig.applyBlock()

        rig.registration(0, RegistrationState.State.STATE_NO_SERVICE, simPresent = false)

        assertThat(rig.activeCell).isEqualTo(cellA)
    }

    // ---- no service lifts the block ----

    @Test
    fun `no service before registering elsewhere lifts the block at once and records the tower and area`() = runTest {
        val rig = Rig(this, initialMarks = listOf(mark(cellA)), initialAreas = listOf(areaA))
        rig.registeredOn(0, cellA)
        rig.applyBlock()

        rig.registration(0, RegistrationState.State.STATE_NO_SERVICE)

        assertThat(rig.activeCell).isNull()
        assertThat(rig.coordinator.blocks.value).isEmpty()
        assertThat(rig.notices.log).containsExactly("blocked:0:$cellA", "lifted:0:$cellA").inOrder()
        assertThat(rig.ledger.state.watches).isEmpty()
        assertThat(rig.ledger.state.suppressions)
            .containsExactly(BlockSuppression(cellA, areaA.text, WALL_MS, SuppressionReason.NO_SERVICE_LIFT))
    }

    @Test
    fun `each no service state lifts a pending block`() = runTest {
        listOf(
            RegistrationState.State.STATE_SEARCHING,
            RegistrationState.State.STATE_NO_SERVICE,
            RegistrationState.State.STATE_LIMITED_SERVICE,
            RegistrationState.State.STATE_EMERGENCY_ONLY,
            RegistrationState.State.STATE_DENIED,
        ).forEach { state ->
            val rig = Rig(this, initialMarks = listOf(mark(cellA)))
            rig.applyBlock()

            rig.registration(0, state)

            assertThat(rig.activeCell).isNull()
            assertThat(rig.notices.log.last()).isEqualTo("lifted:0:$cellA")
        }
    }

    @Test
    fun `a lift stays when the mark stays and the app never blocks the tower again in that area`() = runTest {
        val rig = Rig(this, initialMarks = listOf(mark(cellA)), initialAreas = listOf(areaA))
        rig.applyBlock()
        rig.registration(0, RegistrationState.State.STATE_NO_SERVICE)

        // New evidence stores the same mark again. The block does not come back here.
        rig.marks.value = listOf(mark(cellA, at = 5_000L))
        runCurrent()

        assertThat(rig.activeCell).isNull()
    }

    @Test
    fun `a lift of one SIM ends the watches of every SIM`() = runTest {
        val rig = Rig(this, initialMarks = listOf(mark(cellA)))
        rig.applyBlock(sim = 0)
        rig.applyBlock(sim = 1)

        rig.registration(1, RegistrationState.State.STATE_NO_SERVICE)

        assertThat(rig.ledger.state.watches).isEmpty()
        assertThat(rig.activeCell).isNull()
        assertThat(rig.notices.log.filter { it.startsWith("lifted") }).containsExactly("lifted:1:$cellA")
    }

    @Test
    fun `a lift keeps working when the state cannot be saved`() = runTest {
        val rig = Rig(this, ledger = FakeLedger(fails = true), initialMarks = listOf(mark(cellA)))
        rig.applyBlock()

        rig.registration(0, RegistrationState.State.STATE_NO_SERVICE)

        assertThat(rig.activeCell).isNull()
        assertThat(rig.notices.log.last()).isEqualTo("lifted:0:$cellA")
    }

    // ---- user mark versus app mark ----

    @Test
    fun `the user's mark on the same tower is never lifted`() = runTest {
        val rig = Rig(this, initialMarks = listOf(mark(cellA)))
        rig.applyBlock()

        // The user marks the same tower while the app block is in force.
        rig.user.value = setOf(cellA)
        runCurrent()
        rig.registration(0, RegistrationState.State.STATE_NO_SERVICE)

        assertThat(rig.ledger.state.suppressions).isEmpty()
        assertThat(rig.notices.log.filter { it.startsWith("lifted") }).isEmpty()
        assertThat(rig.ledger.state.watches).isEmpty()
    }

    @Test
    fun `the user's mark on another tower is never lifted either`() = runTest {
        val rig = Rig(this, initialMarks = listOf(mark(cellA)))
        rig.user.value = setOf(cellB)
        runCurrent()

        // The avoid action now blocks the tower of the user. Its changes are not app blocks.
        rig.applyBlock()
        rig.registration(0, RegistrationState.State.STATE_NO_SERVICE)

        assertThat(rig.notices.log).isEmpty()
        assertThat(rig.ledger.state.suppressions).isEmpty()
    }

    @Test
    fun `when the user removes the mark the app block returns`() = runTest {
        val rig = Rig(this, initialMarks = listOf(mark(cellA)))
        rig.user.value = setOf(cellB)
        runCurrent()
        assertThat(rig.activeCell).isNull()

        rig.user.value = emptySet()
        runCurrent()

        assertThat(rig.activeCell).isEqualTo(cellA)
    }

    // ---- area ----

    @Test
    fun `a lift holds in its area and the block returns in another area`() = runTest {
        val rig = Rig(this, initialMarks = listOf(mark(cellA)), initialAreas = listOf(areaA))
        rig.applyBlock()
        rig.registration(0, RegistrationState.State.STATE_NO_SERVICE)
        assertThat(rig.activeCell).isNull()

        rig.areas.value = listOf(areaB)
        runCurrent()
        assertThat(rig.activeCell).isEqualTo(cellA)

        rig.areas.value = listOf(areaA)
        runCurrent()
        assertThat(rig.activeCell).isNull()
    }

    @Test
    fun `a lift in an unknown area holds in every area`() = runTest {
        val rig = Rig(this, initialMarks = listOf(mark(cellA)), initialAreas = emptyList())
        rig.applyBlock()
        rig.registration(0, RegistrationState.State.STATE_NO_SERVICE)

        assertThat(rig.ledger.state.suppressions.single().area).isNull()
        rig.areas.value = listOf(areaB)
        runCurrent()

        assertThat(rig.activeCell).isNull()
    }

    @Test
    fun `when the area is unknown a lift of any area holds`() = runTest {
        val rig = Rig(this, initialMarks = listOf(mark(cellA)), initialAreas = listOf(areaA))
        rig.applyBlock()
        rig.registration(0, RegistrationState.State.STATE_NO_SERVICE)

        rig.areas.value = emptyList()
        runCurrent()

        assertThat(rig.activeCell).isNull()
    }

    @Test
    fun `a lift records every key of the area, the GPS area and the tower area`() = runTest {
        val gps = requireNotNull(AreaKey.gps(12.97, 77.59))
        val rig = Rig(this, initialMarks = listOf(mark(cellA)), initialAreas = listOf(gps, areaA))
        rig.applyBlock()

        rig.registration(0, RegistrationState.State.STATE_NO_SERVICE)

        assertThat(rig.ledger.state.suppressions.map { it.area }).containsExactly(gps.text, areaA.text)
        // The tower area alone still matches after the GPS fix is lost.
        rig.areas.value = listOf(areaA)
        runCurrent()
        assertThat(rig.activeCell).isNull()
    }

    // ---- app kill ----

    @Test
    fun `after a kill before the change ran the watch restores and the block is applied later`() = runTest {
        val ledger = FakeLedger()
        val first = Rig(this, ledger = ledger, initialMarks = listOf(mark(cellA)))
        first.change(0, EnforcementEvent.Phase.PHASE_BEGIN)
        first.kill()
        assertThat(ledger.state.watches).containsExactly(BlockWatch(0, cellA, BlockPhase.PENDING, applied = false))

        // The phone says the block is not in force. The watch goes, and a later loss lifts nothing.
        val second = Rig(this, ledger = ledger, probe = FakeProbe(false), initialMarks = listOf(mark(cellA)))
        second.registration(0, RegistrationState.State.STATE_NO_SERVICE)

        assertThat(ledger.state.watches).isEmpty()
        assertThat(second.notices.log).isEmpty()
        assertThat(second.activeCell).isEqualTo(cellA)
    }

    @Test
    fun `after a kill with the block in force the watch continues and a loss of service lifts it`() = runTest {
        val ledger = FakeLedger()
        val first = Rig(this, ledger = ledger, initialMarks = listOf(mark(cellA)), initialAreas = listOf(areaA))
        // The block applied in the phone, and the app died before it saw the applied event.
        first.change(0, EnforcementEvent.Phase.PHASE_BEGIN)
        first.kill()

        val second = Rig(this, ledger = ledger, probe = FakeProbe(true), initialMarks = listOf(mark(cellA)), initialAreas = listOf(areaA))
        second.registration(0, RegistrationState.State.STATE_NO_SERVICE)

        assertThat(second.activeCell).isNull()
        assertThat(second.notices.log).containsExactly("lifted:0:$cellA")
        assertThat(ledger.state.suppressions.single().cellKey).isEqualTo(cellA)
    }

    @Test
    fun `after a kill a probe that cannot read keeps the saved watch as it was`() = runTest {
        val ledger = FakeLedger(
            AutoBlockLedgerState(watches = listOf(BlockWatch(0, cellA, BlockPhase.PENDING, applied = true))),
        )

        val rig = Rig(this, ledger = ledger, probe = FakeProbe(null), initialMarks = listOf(mark(cellA)))
        rig.registration(0, RegistrationState.State.STATE_NO_SERVICE)

        assertThat(rig.notices.log).containsExactly("lifted:0:$cellA")
    }

    @Test
    fun `a held watch survives a kill and a later loss of service keeps the block`() = runTest {
        val ledger = FakeLedger(
            AutoBlockLedgerState(watches = listOf(BlockWatch(0, cellA, BlockPhase.HELD, applied = true))),
        )

        val rig = Rig(this, ledger = ledger, initialMarks = listOf(mark(cellA)))
        rig.registration(0, RegistrationState.State.STATE_NO_SERVICE)

        assertThat(rig.activeCell).isEqualTo(cellA)
        assertThat(rig.notices.log).isEmpty()
    }

    @Test
    fun `a block in force at start that the start-up pass ends and applies again gets no second notice and keeps its phase`() = runTest {
        val ledger = FakeLedger(
            AutoBlockLedgerState(watches = listOf(BlockWatch(0, cellA, BlockPhase.HELD, applied = true))),
        )
        val rig = Rig(this, ledger = ledger, initialMarks = listOf(mark(cellA)))

        rig.change(0, EnforcementEvent.Phase.PHASE_REVERTED)
        assertThat(rig.ledger.state.watches).isEmpty()
        rig.applyBlock()

        assertThat(rig.notices.log).isEmpty()
        assertThat(rig.ledger.state.watches).containsExactly(BlockWatch(0, cellA, BlockPhase.HELD, applied = true))
    }

    @Test
    fun `the applied event of a block that the ledger holds changes nothing, and a later block is a new one`() = runTest {
        val ledger = FakeLedger(
            AutoBlockLedgerState(watches = listOf(BlockWatch(0, cellA, BlockPhase.PENDING, applied = true))),
        )
        val rig = Rig(this, ledger = ledger, initialMarks = listOf(mark(cellA)))

        rig.change(0, EnforcementEvent.Phase.PHASE_APPLIED)
        assertThat(rig.notices.log).isEmpty()

        // The user turns the avoidance off and on again later: that block is a new one.
        rig.change(0, EnforcementEvent.Phase.PHASE_REVERTED)
        rig.applyBlock()

        assertThat(rig.notices.log).containsExactly("blocked:0:$cellA")
    }

    @Test
    fun `a saved lift survives a kill and the block does not come back`() = runTest {
        val ledger = FakeLedger(
            AutoBlockLedgerState(
                suppressions = listOf(BlockSuppression(cellA, areaA.text, 10L, SuppressionReason.NO_SERVICE_LIFT)),
            ),
        )

        val rig = Rig(this, ledger = ledger, initialMarks = listOf(mark(cellA)), initialAreas = listOf(areaA))

        assertThat(rig.activeCell).isNull()
    }

    @Test
    fun `a saved watch of a block that is no longer wanted is dropped`() = runTest {
        val ledger = FakeLedger(
            AutoBlockLedgerState(watches = listOf(BlockWatch(0, cellB, BlockPhase.PENDING, applied = true))),
        )

        val rig = Rig(this, ledger = ledger, initialMarks = listOf(mark(cellA)))

        assertThat(rig.ledger.state.watches).isEmpty()
    }

    // ---- restore everything ----

    @Test
    fun `restore everything ends the app blocks and the app does not block them again here`() = runTest {
        val rig = Rig(this, initialMarks = listOf(mark(cellA), mark(cellB, at = 2_000L)), initialAreas = listOf(areaA))
        rig.applyBlock()

        val release = async { rig.coordinator.releaseAll() }
        runCurrent()
        release.await()

        assertThat(rig.coordinator.blocks.value).isEmpty()
        assertThat(rig.activeCell).isNull()
        assertThat(rig.ledger.state.watches).isEmpty()
        assertThat(rig.ledger.state.suppressions.map { it.reason }.toSet())
            .containsExactly(SuppressionReason.RESTORE_EVERYTHING)
        assertThat(rig.ledger.state.suppressions.map { it.cellKey }).containsExactly(cellA, cellB)

        // The marks stay and new evidence stores them again. Nothing blocks here.
        rig.marks.value = listOf(mark(cellA, at = 9_000L))
        runCurrent()
        assertThat(rig.activeCell).isNull()

        // In another area the app may block the tower again.
        rig.areas.value = listOf(areaB)
        runCurrent()
        assertThat(rig.activeCell).isEqualTo(cellA)
    }

    @Test
    fun `restore everything leaves the mark of the user alone`() = runTest {
        val rig = Rig(this, initialMarks = listOf(mark(cellA)))
        rig.user.value = setOf(cellB)
        runCurrent()

        val release = async { rig.coordinator.releaseAll() }
        runCurrent()
        release.await()

        // The user's tower is not in the app records at all.
        assertThat(rig.ledger.state.suppressions.map { it.cellKey }).containsExactly(cellA)
        assertThat(rig.user.value).containsExactly(cellB)
    }

    @Test
    fun `a release before the coordinator runs returns at once`() = runTest {
        val coordinator = AutoBlockCoordinator(
            FakeEventBus(capacity = 8),
            MutableStateFlow(emptyList()),
            MutableStateFlow(emptySet()),
            MutableStateFlow(emptyList()),
            AutoBlockLedger.NONE,
            FakeNotices(),
        )

        coordinator.releaseAll()
    }

    @Test
    fun `a release after the coordinator stopped returns at once`() = runTest {
        val rig = Rig(this, initialMarks = listOf(mark(cellA)))
        rig.kill()

        rig.coordinator.releaseAll()
    }

    @Test
    fun `a second start while running is refused`() = runTest {
        val rig = Rig(this)

        val failed = try {
            rig.coordinator.start(backgroundScope)
            false
        } catch (e: IllegalStateException) {
            true
        }

        assertThat(failed).isTrue()
    }

    private companion object {
        const val WALL_MS = 1_700_000_000_000L
    }
}
