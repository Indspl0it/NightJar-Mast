package dev.nightjar.mast.policy.lockdown.session

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.security.NjLog
import dev.nightjar.mast.core.api.fakes.plugin.FakeEventBus
import dev.nightjar.mast.core.api.fakes.store.FakePolicyStateStore
import dev.nightjar.mast.core.api.feature.Cost
import dev.nightjar.mast.core.api.feature.CostImpact
import dev.nightjar.mast.core.api.feature.FeatureCategory
import dev.nightjar.mast.core.api.feature.FeatureDescriptor
import dev.nightjar.mast.core.api.feature.FeatureDescriptorSource
import dev.nightjar.mast.core.api.feature.FeatureKind
import dev.nightjar.mast.core.api.feature.FeatureStatus
import dev.nightjar.mast.core.api.feature.PresetValue
import dev.nightjar.mast.core.api.feature.Presets
import dev.nightjar.mast.core.api.feature.Revert
import dev.nightjar.mast.core.api.feature.RevertType
import dev.nightjar.mast.core.api.feature.Shield
import dev.nightjar.mast.core.api.feature.ShieldGroup
import dev.nightjar.mast.core.api.feature.StringRef
import dev.nightjar.mast.core.api.model.policy.ActiveLockdown
import dev.nightjar.mast.core.api.model.policy.DesiredStateEntry
import dev.nightjar.mast.core.api.model.policy.Level
import dev.nightjar.mast.core.api.model.policy.LockdownEnd
import dev.nightjar.mast.core.api.model.policy.PolicyState
import dev.nightjar.mast.core.api.store.PolicyStateStore
import dev.nightjar.mast.dal.api.capability.AvailabilityStatus
import dev.nightjar.mast.dal.api.capability.CapabilityId
import dev.nightjar.mast.dal.api.capability.CapabilityRequirement
import dev.nightjar.mast.dal.api.capability.InstallLevel
import dev.nightjar.mast.core.api.service.control.CallContext
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.policy.merge.MergeInputs
import dev.nightjar.mast.policy.merge.PolicyClock
import dev.nightjar.mast.policy.merge.PolicyStateRepository
import dev.nightjar.mast.policy.model.PresetCondition
import dev.nightjar.mast.policy.model.PresetParser
import dev.nightjar.mast.policy.model.PresetSet
import dev.nightjar.mast.policy.model.PresetSetResult
import dev.nightjar.mast.policy.reconcile.diff.ExecutionResult
import dev.nightjar.mast.policy.reconcile.diff.RunReport
import dev.nightjar.mast.policy.reconcile.diff.SkipReason
import dev.nightjar.mast.policy.reconcile.schedule.SimRoster
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class LockdownSessionManagerTest {

    private val presets: PresetSet = run {
        fun text(level: String) = File("src/main/assets/presets/$level.json").readText()
        (PresetParser.parseSet(text("watch"), text("guard"), text("lockdown")) as PresetSetResult.Ok).presets
    }

    private val sim0 = SimSlot(0)
    private val sim1 = SimSlot(1)
    private val base = 1_700_000_000_000L
    private val hour = 60L * 60L * 1_000L

    /** Every capability that a preset entry or condition names. */
    private val allCapabilities: Set<CapabilityId> = presets.keys.flatMap { key ->
        listOf(presets.guard, presets.lockdown, presets.watch).flatMap { preset ->
            val entry = preset.entry(key) ?: return@flatMap emptyList<CapabilityId>()
            entry.capabilities + entry.conditions.filterIsInstance<PresetCondition.Capability>().map { it.id }
        }
    }.toSet()

    private class Port(
        val presetSet: PresetSet,
        var availability: Map<CapabilityId, AvailabilityStatus>,
        var place: String? = null,
        var failInputs: Boolean = false,
    ) : LockdownPolicyPort {
        override suspend fun presets(): PresetSet = presetSet

        override suspend fun inputs(sim: SimSlot, nowMs: Long): MergeInputs {
            if (failInputs) throw IOException("capability registry not ready")
            return MergeInputs(
                sim = sim,
                level = Level.GUARD,
                availability = availability,
                installLevels = InstallLevel.entries.toSet(),
                nowMs = nowMs,
            )
        }

        override suspend fun currentPlaceKey(): String? = place
    }

    private class Runner : LockdownRunner {
        val calls = mutableListOf<SimSlot>()
        var report: (SimSlot) -> RunReport = { RunReport(it, emptyList(), emptyMap(), emptyMap(), emptyList()) }

        /** When set, a pass waits for it, so a test holds a pass open. */
        var gate: CompletableDeferred<Unit>? = null

        override suspend fun run(sim: SimSlot): RunReport {
            calls += sim
            gate?.await()
            return report(sim)
        }
    }

    /** A store whose writes fail while [failWrites] is true. */
    private class FlakyStore(private val inner: FakePolicyStateStore = FakePolicyStateStore()) : PolicyStateStore {
        var failWrites = false

        override suspend fun get(sim: SimSlot): PolicyState? = inner.get(sim)

        override suspend fun put(state: PolicyState) {
            if (failWrites) throw IOException("disk full")
            inner.put(state)
        }

        override fun observe(): Flow<List<PolicyState>> = inner.observe()

        override suspend fun desired(): List<DesiredStateEntry> = inner.desired()

        override suspend fun replaceDesired(entries: List<DesiredStateEntry>) {
            if (failWrites) throw IOException("disk full")
            inner.replaceDesired(entries)
        }
    }

    private fun descriptor(id: String, impact: CostImpact) = FeatureDescriptor(
        id = id,
        kind = FeatureKind.ENFORCEMENT,
        category = FeatureCategory.NET_TYPE_CIPHER_POLICY,
        title = StringRef("@string/policy_test_title_$id"),
        summary = StringRef("@string/policy_test_summary"),
        requires = CapabilityRequirement(all = setOf(CapabilityId("ctl.radio.power"))),
        minInstallLevel = InstallLevel.L1,
        status = FeatureStatus.PROVEN,
        perSim = true,
        cost = Cost(StringRef("@string/policy_test_cost_$id"), impact),
        revert = Revert(RevertType.AUTOMATIC, StringRef("@string/policy_test_revert")),
        presets = Presets(PresetValue.Off, PresetValue.On, PresetValue.On),
        shield = Shield(visible = true, group = ShieldGroup.COMMON, order = 0),
        actionIds = listOf("${id}_action"),
    )

    private inner class Setup(scope: TestScope, roster: List<SimSlot> = listOf(sim0, sim1)) {
        val store = FlakyStore()
        val clock = object : PolicyClock {
            override fun wallMs(): Long = base + scope.testScheduler.currentTime
            override fun elapsedNs(): Long = scope.testScheduler.currentTime * 1_000_000L
        }
        val repository = PolicyStateRepository(store, FakeEventBus(), clock)
        val port = Port(presets, allCapabilities.associateWith { AvailabilityStatus.AVAILABLE })
        val runner = Runner()
        val descriptors = presets.keys.filter { it != MISSING_DESCRIPTOR }.map {
            descriptor(it, if (it == "telemetry_firewall") CostImpact.NONE else CostImpact.COVERAGE_LOSS)
        }
        val manager = LockdownSessionManager(
            repository = repository,
            port = port,
            descriptors = object : FeatureDescriptorSource {
                override suspend fun descriptors(): List<FeatureDescriptor> = descriptors
            },
            runner = runner,
            roster = SimRoster { roster },
            clock = clock,
        )

        suspend fun desired(sim: SimSlot, key: String): DesiredStateEntry? = repository.desired(sim).firstOrNull { it.featureId == key }
    }

    // Preview.

    @Test
    fun thePreviewListsTheChangesWithTheirCostAndChangesNothing() = runTest {
        val setup = Setup(this)

        val preview = setup.manager.preview(sim0)!!

        val stops = preview.stops.associateBy { it.featureId }
        assertThat(stops.keys).contains("block_3g")
        assertThat(stops.getValue("block_3g").costText).isEqualTo(StringRef("@string/policy_test_cost_block_3g"))
        assertThat(stops.getValue("block_3g").before).isEqualTo("off")
        assertThat(stops.getValue("block_3g").after).isEqualTo("on")
        assertThat(preview.keepsWorking.map { it.featureId }).containsExactly("telemetry_firewall")
        // block_2g is on at Guard and at Lockdown, so it is no line.
        assertThat(stops.keys).doesNotContain("block_2g")
        assertThat(setup.store.get(sim0)).isNull()
        assertThat(setup.runner.calls).isEmpty()
    }

    @Test
    fun aFeatureThatResolvesUnavailableIsNoLine() = runTest {
        val setup = Setup(this)
        setup.port.availability = setup.port.availability - CapabilityId("ctl.net_type.disable_3g")

        val preview = setup.manager.preview(sim0)!!

        assertThat(preview.stops.map { it.featureId }).doesNotContain("block_3g")
    }

    @Test
    fun aChangedFeatureWithoutDescriptorIsCountedAsDropped() = runTest {
        val setup = Setup(this)

        val preview = setup.manager.preview(sim0)!!

        assertThat((preview.stops + preview.keepsWorking).map { it.featureId }).doesNotContain(MISSING_DESCRIPTOR)
        assertThat(preview.dropped).isEqualTo(1)
    }

    @Test
    fun anUnreadablePolicyGivesNoPreview() = runTest {
        val setup = Setup(this)
        setup.port.failInputs = true

        assertThat(setup.manager.preview(sim0)).isNull()
        assertThat(setup.manager.preview(SimSlot.DEVICE)).isNull()
    }

    // Start for one hour.

    @Test
    fun aOneHourLockdownStartsAppliesAndReportsEachItem() = runTest {
        val setup = Setup(this)
        setup.runner.report = { sim ->
            RunReport(
                sim = sim,
                observed = listOf("block_3g_action", "supl_xtra_control_action", "disable_log_upload_action"),
                executed = mapOf(
                    "block_3g_action" to ExecutionResult.Committed,
                    "supl_xtra_control_action" to ExecutionResult.Aborted("expected_previous: the value moved."),
                    "disable_log_upload_action" to ExecutionResult.Failed("verify mismatch"),
                ),
                skipped = emptyMap(),
                drifts = emptyList(),
            )
        }

        val result = setup.manager.start(sim0, LockdownEnd.ONE_HOUR).single()

        assertThat(result.outcome).isEqualTo(LockdownOutcome.STARTED)
        assertThat(result.session).isEqualTo(ActiveLockdown.oneHour(base))
        assertThat(result.session!!.untilMs).isEqualTo(base + hour)
        val items = result.items.associateBy { it.featureId }
        assertThat(items.getValue("block_3g").status).isEqualTo(LockdownItemStatus.APPLIED)
        assertThat(items.getValue("supl_xtra_control").status).isEqualTo(LockdownItemStatus.FAILED)
        assertThat(items.getValue("disable_log_upload").status).isEqualTo(LockdownItemStatus.FAILED)
        assertThat(items.getValue("disable_log_upload").detail).isEqualTo("verify mismatch")
        assertThat(items.getValue(MISSING_DESCRIPTOR).status).isEqualTo(LockdownItemStatus.PENDING)
        assertThat(setup.runner.calls).containsExactly(sim0)
        assertThat(setup.store.get(sim0)!!.lockdown).isEqualTo(ActiveLockdown.oneHour(base))
        assertThat(setup.store.get(sim0)!!.level).isEqualTo(Level.GUARD)
        assertThat(setup.desired(sim0, "block_3g")!!.value).isEqualTo("on")
        assertThat(setup.desired(sim0, "block_3g")!!.source).isEqualTo("lockdown")
        assertThat(setup.manager.sessions.value).containsExactly(sim0, ActiveLockdown.oneHour(base))
    }

    @Test
    fun aChangeThatTheCallRuleSkippedWaitsForTheEndOfTheCall() = runTest {
        val setup = Setup(this)
        setup.runner.report = { sim ->
            RunReport(
                sim = sim,
                observed = listOf("block_3g_action"),
                executed = mapOf("block_3g_action" to ExecutionResult.NotStarted(CallContext.NO_CHANGE_DURING_CALL)),
                skipped = emptyMap(),
                drifts = emptyList(),
            )
        }

        val result = setup.manager.start(sim0, LockdownEnd.ONE_HOUR).single()

        val item = result.items.single { it.featureId == "block_3g" }
        assertThat(item.status).isEqualTo(LockdownItemStatus.WAITING)
        assertThat(item.reasonKey).isEqualTo(LockdownReasons.WAITING_CALL)
    }

    @Test
    fun theSessionEndsAfterSixtyMinutesAndThePreviousDesiredStateReturns() = runTest {
        val setup = Setup(this)
        setup.manager.restore()
        setup.manager.start(sim0, LockdownEnd.ONE_HOUR)
        runCurrent()

        // The exact alarm calls expireDue at the end time. No timer runs in the manager.
        advanceTimeBy(hour - 1)
        runCurrent()
        assertThat(setup.manager.expireDue(base + hour - 1)).isFalse()
        assertThat(setup.manager.sessions.value).containsKey(sim0)

        advanceTimeBy(1)
        runCurrent()
        assertThat(setup.manager.expireDue(base + hour)).isTrue()
        assertThat(setup.manager.sessions.value).isEmpty()
        assertThat(setup.store.get(sim0)!!.lockdown).isNull()
        assertThat(setup.desired(sim0, "block_3g")!!.value).isEqualTo("off")
        assertThat(setup.desired(sim0, "block_3g")!!.source).isEqualTo("preset")
        assertThat(setup.runner.calls).containsExactly(sim0, sim0)
    }

    @Test
    fun aSecondStartReplacesTheEndCondition() = runTest {
        val setup = Setup(this)
        setup.manager.start(sim0, LockdownEnd.ONE_HOUR)

        val result = setup.manager.start(sim0, LockdownEnd.UNTIL_STOPPED).single()

        assertThat(result.outcome).isEqualTo(LockdownOutcome.REPLACED)
        assertThat(result.session!!.end).isEqualTo(LockdownEnd.UNTIL_STOPPED)
        // Lockdown was already in force, so no item changed.
        assertThat(result.items).isEmpty()
    }

    @Test
    fun startIfNoneKeepsAnActiveLockdownAndItsEndCondition() = runTest {
        val setup = Setup(this)
        setup.manager.start(sim0, LockdownEnd.UNTIL_STOPPED)
        val runs = setup.runner.calls.size

        val result = setup.manager.startIfNone(sim0, LockdownEnd.ONE_HOUR).single()

        assertThat(result.outcome).isEqualTo(LockdownOutcome.ALREADY_ACTIVE)
        assertThat(result.session!!.end).isEqualTo(LockdownEnd.UNTIL_STOPPED)
        assertThat(result.items).isEmpty()
        assertThat(setup.manager.sessions.value[sim0]!!.end).isEqualTo(LockdownEnd.UNTIL_STOPPED)
        assertThat(setup.runner.calls).hasSize(runs)
    }

    @Test
    fun startIfNoneStartsWhenNoLockdownIsActive() = runTest {
        val setup = Setup(this)

        val result = setup.manager.startIfNone(sim0, LockdownEnd.ONE_HOUR).single()

        assertThat(result.outcome).isEqualTo(LockdownOutcome.STARTED)
        assertThat(result.session!!.end).isEqualTo(LockdownEnd.ONE_HOUR)
        assertThat(setup.manager.sessions.value[sim0]!!.end).isEqualTo(LockdownEnd.ONE_HOUR)
    }

    @Test
    fun startWithoutASimStartsEverySimOfTheRoster() = runTest {
        val setup = Setup(this)

        val results = setup.manager.start(null, LockdownEnd.UNTIL_STOPPED)

        assertThat(results.map { it.sim }).containsExactly(sim0, sim1).inOrder()
        assertThat(setup.manager.sessions.value.keys).containsExactly(sim0, sim1)
    }

    @Test
    fun aStoreFailureSavesNothingAndPublishesNoSession() = runTest {
        val setup = Setup(this)
        setup.store.failWrites = true

        val result = setup.manager.start(sim0, LockdownEnd.ONE_HOUR).single()

        assertThat(result.outcome).isEqualTo(LockdownOutcome.NOT_SAVED)
        assertThat(result.reasonKey).isEqualTo(LockdownReasons.NOT_SAVED)
        assertThat(setup.manager.sessions.value).isEmpty()
        assertThat(setup.runner.calls).isEmpty()
    }

    @Test
    fun unreadableMergeInputsSaveNothing() = runTest {
        val setup = Setup(this)
        setup.port.failInputs = true

        val result = setup.manager.start(sim0, LockdownEnd.ONE_HOUR).single()

        assertThat(result.outcome).isEqualTo(LockdownOutcome.NOT_SAVED)
        assertThat(setup.store.get(sim0)).isNull()
    }

    @Test
    fun aFailingRunLeavesTheSessionActiveWithPendingItems() = runTest {
        val setup = Setup(this)
        setup.runner.report = { throw IllegalStateException("runtime not bound") }

        val result = setup.manager.start(sim0, LockdownEnd.ONE_HOUR).single()

        assertThat(result.outcome).isEqualTo(LockdownOutcome.STARTED)
        assertThat(result.items.map { it.status }.toSet()).containsExactly(LockdownItemStatus.PENDING)
    }

    // Until I stop and Here.

    @Test
    fun untilIStopSurvivesARestartAndNeverExpires() = runTest {
        val first = Setup(this)
        first.manager.start(sim0, LockdownEnd.UNTIL_STOPPED)
        val restarted = LockdownSessionManager(
            repository = first.repository,
            port = first.port,
            descriptors = object : FeatureDescriptorSource {
                override suspend fun descriptors(): List<FeatureDescriptor> = first.descriptors
            },
            runner = first.runner,
            roster = SimRoster { listOf(sim0, sim1) },
            clock = first.clock,
        )

        restarted.restore()
        advanceTimeBy(48 * hour)
        runCurrent()
        // The exact alarm calls expireDue at an end time. An "until I stop" session never has one.
        assertThat(restarted.expireDue(base + 48 * hour)).isFalse()

        assertThat(restarted.sessions.value.getValue(sim0).end).isEqualTo(LockdownEnd.UNTIL_STOPPED)
        assertThat(first.store.get(sim0)!!.lockdown!!.end).isEqualTo(LockdownEnd.UNTIL_STOPPED)
    }

    @Test
    fun aOneHourSessionThatEndedWhileThePhoneWasOffEndsAtRestore() = runTest {
        val setup = Setup(this)
        setup.store.put(PolicyState(sim0, Level.GUARD, ActiveLockdown.oneHour(base - 2 * hour), base - 2 * hour))

        setup.manager.restore()
        setup.manager.expireDue(base)
        runCurrent()

        assertThat(setup.manager.sessions.value).isEmpty()
        assertThat(setup.store.get(sim0)!!.lockdown).isNull()
    }

    @Test
    fun stopEndsTheSessionAndReturnsToThePreviousDesiredState() = runTest {
        val setup = Setup(this)
        setup.manager.start(sim0, LockdownEnd.UNTIL_STOPPED)

        val result = setup.manager.stop(sim0).single()

        assertThat(result.outcome).isEqualTo(LockdownOutcome.STOPPED)
        assertThat(result.session).isNull()
        assertThat(result.items.map { it.featureId }).contains("block_3g")
        assertThat(setup.manager.sessions.value).isEmpty()
        assertThat(setup.desired(sim0, "block_3g")!!.value).isEqualTo("off")
    }

    @Test
    fun stopWithoutAnActiveSessionReportsNotActive() = runTest {
        val setup = Setup(this)

        val result = setup.manager.stop(sim0).single()

        assertThat(result.outcome).isEqualTo(LockdownOutcome.NOT_ACTIVE)
        assertThat(setup.runner.calls).isEmpty()
    }

    @Test
    fun hereEndsWhenThePhoneLeavesThePlace() = runTest {
        val setup = Setup(this)
        setup.port.place = "place_home"
        val started = setup.manager.start(sim0, LockdownEnd.HERE).single()
        assertThat(started.session!!.placeKey).isEqualTo("place_home")

        assertThat(setup.manager.placeExited("place_other")).isEmpty()
        val ended = setup.manager.placeExited("place_home").single()

        assertThat(ended.outcome).isEqualTo(LockdownOutcome.STOPPED)
        assertThat(setup.manager.sessions.value).isEmpty()
    }

    @Test
    fun hereWithoutAKnownPlaceRunsUntilTheUserStopsIt() = runTest {
        val setup = Setup(this)
        setup.port.place = null

        val started = setup.manager.start(sim0, LockdownEnd.HERE).single()

        assertThat(started.session!!.end).isEqualTo(LockdownEnd.UNTIL_STOPPED)
    }

    // The pass of a SIM never holds the lock of the manager.

    private val logLines = mutableListOf<String>()
    private val savedSink = NjLog.sink

    @Before
    fun captureLog() {
        NjLog.sink = NjLog.Sink { _, tag, message -> logLines += "$tag $message" }
    }

    @After
    fun restoreLog() {
        NjLog.sink = savedSink
    }

    @Test
    fun aStartIsSavedAndPublishedBeforeItsPassRunsAndTheLockIsFreeWhileThePassRuns() = runTest {
        val setup = Setup(this)
        val gate = CompletableDeferred<Unit>()
        setup.runner.gate = gate

        val staged = setup.manager.stageStart(sim0, LockdownEnd.UNTIL_STOPPED)

        // Saved and published, and no pass has run.
        assertThat(setup.manager.sessions.value.keys).containsExactly(sim0)
        assertThat(setup.runner.calls).isEmpty()

        val finished = async { setup.manager.finish(staged) }
        runCurrent()
        assertThat(setup.runner.calls).containsExactly(sim0)

        // The pass is open. A change of the other SIM takes the lock at once.
        val other = setup.manager.stageStart(sim1, LockdownEnd.UNTIL_STOPPED)
        assertThat(other.single().ready).isNull()
        assertThat(setup.manager.sessions.value.keys).containsExactly(sim0, sim1)

        gate.complete(Unit)
        assertThat(finished.await().single().outcome).isEqualTo(LockdownOutcome.STARTED)
    }

    @Test
    fun aStartLogsItsCauseTheOutcomeTheLevelUnderItAndTheItemCounts() = runTest {
        val setup = Setup(this)

        setup.manager.start(sim0, LockdownEnd.UNTIL_STOPPED)

        assertThat(logLines).contains("LockdownSession lockdown start: sim=0 cause=user outcome=started level_under=guard")
        val items = logLines.single { it.startsWith("LockdownSession lockdown items: sim=0 ") }
        assertThat(items).contains("applied=0 failed=0 [] pending=")
    }

    @Test
    fun theLogNamesTheCauseOfEachWay() = runTest {
        val setup = Setup(this)
        setup.manager.startIfNone(sim0, LockdownEnd.ONE_HOUR)
        advanceTimeBy(hour + 1)
        setup.manager.expireDue(base + hour + 1)
        setup.port.place = "place_home"
        setup.manager.start(sim1, LockdownEnd.HERE)
        setup.manager.placeExited("place_home")

        assertThat(logLines.filter { it.contains("lockdown start:") || it.contains("lockdown stop:") }.map { it.substringAfter("cause=").substringBefore(" ") })
            .containsAtLeast("attack_rule", "expiry", "user", "place_exit")
    }

    @Test
    fun theFailedItemsOfAPassAreInTheResultAndTheLog() = runTest {
        val setup = Setup(this)
        setup.runner.report = { sim ->
            RunReport(
                sim,
                observed = emptyList(),
                executed = mapOf("block_3g_action" to ExecutionResult.Failed("write")),
                skipped = emptyMap(),
                drifts = emptyList(),
            )
        }

        val result = setup.manager.start(sim0, LockdownEnd.UNTIL_STOPPED).single()

        val failed = result.items.filter { it.status == LockdownItemStatus.FAILED }.map { it.featureId }
        assertThat(failed).contains("block_3g")
        assertThat(logLines.single { it.startsWith("LockdownSession lockdown items: sim=0 ") }).contains("block_3g")
    }

    @Test
    fun aSessionThatTheStoreNoLongerHasIsClearedAndLogged() = runTest {
        val setup = Setup(this)
        setup.manager.start(sim0, LockdownEnd.UNTIL_STOPPED)
        assertThat(setup.manager.sessions.value.keys).containsExactly(sim0)
        // Restore everything clears the stored Lockdown without the manager.
        setup.repository.commit(PolicyState(sim0, Level.WATCH, null, base), emptyList())

        setup.manager.clearWhereStoreHasNone()

        assertThat(setup.manager.sessions.value).isEmpty()
        assertThat(logLines).contains("LockdownSession lockdown cleared: sim=0 cause=restore")
    }

    @Test
    fun aSessionThatTheStoreStillHasIsKept() = runTest {
        val setup = Setup(this)
        setup.manager.start(sim0, LockdownEnd.UNTIL_STOPPED)

        setup.manager.clearWhereStoreHasNone()

        assertThat(setup.manager.sessions.value.keys).containsExactly(sim0)
    }

    private companion object {
        /** A preset feature that has no descriptor in these tests. */
        const val MISSING_DESCRIPTOR: String = "call_forwarding_watchdog"
    }
}
