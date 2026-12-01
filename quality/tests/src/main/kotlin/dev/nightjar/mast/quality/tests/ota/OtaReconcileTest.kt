package dev.nightjar.mast.quality.tests.ota

import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.nightjar.mast.core.api.action.ActionPlugin
import dev.nightjar.mast.core.api.action.ActualState
import dev.nightjar.mast.core.api.action.ApplyResult
import dev.nightjar.mast.core.api.action.ChangeKind
import dev.nightjar.mast.core.api.action.DesiredState
import dev.nightjar.mast.core.api.action.Plan
import dev.nightjar.mast.core.api.action.PlanOutcome
import dev.nightjar.mast.core.api.action.PreflightResult
import dev.nightjar.mast.core.api.action.RevertResult
import dev.nightjar.mast.core.api.action.Target
import dev.nightjar.mast.core.api.action.VerifyResult
import dev.nightjar.mast.core.api.event.BusStats
import dev.nightjar.mast.core.api.event.EventBus
import dev.nightjar.mast.core.api.event.EventFilter
import dev.nightjar.mast.core.api.model.entity.JournalRecord
import dev.nightjar.mast.core.api.model.policy.DesiredStateEntry
import dev.nightjar.mast.core.api.model.policy.JournalState
import dev.nightjar.mast.core.api.service.detection.BlindSpot
import dev.nightjar.mast.core.api.service.detection.HealthRegistry
import dev.nightjar.mast.core.api.service.detection.PipelineHealth
import dev.nightjar.mast.dal.api.plugin.PluginMeta
import dev.nightjar.mast.dal.api.plugin.RefuseReason
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.dal.api.plugin.TxnId
import dev.nightjar.mast.enforcement.runtime.AndroidEnforcementLog
import dev.nightjar.mast.enforcement.runtime.EnforcementRequest
import dev.nightjar.mast.enforcement.runtime.EnforcementRuntime
import dev.nightjar.mast.enforcement.runtime.TransactionOutcome
import dev.nightjar.mast.policy.reconcile.diff.DiffReconciler
import dev.nightjar.mast.policy.reconcile.diff.DriftLedger
import dev.nightjar.mast.policy.reconcile.diff.DriftSnapshot
import dev.nightjar.mast.policy.reconcile.diff.DriftStateStore
import dev.nightjar.mast.policy.reconcile.diff.ExecutionResult
import dev.nightjar.mast.policy.reconcile.diff.PlanExecutor
import dev.nightjar.mast.policy.reconcile.diff.SkipReason
import dev.nightjar.mast.policy.reconcile.schedule.BuildMarker
import dev.nightjar.mast.policy.reconcile.schedule.BuildMarkerStore
import dev.nightjar.mast.policy.reconcile.schedule.OtaTriggerSource
import dev.nightjar.mast.policy.reconcile.schedule.TriggerCause
import java.io.IOException
import java.util.Collections
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import nightjar.contract.v1.EnforcementEvent
import nightjar.contract.v1.ModemBuildInfo
import nightjar.contract.v1.NormalizedEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * A system update resets modem settings that NightJar applied before it.
 *
 * Part 1, the update is seen: the real OTA trigger source compares the build fingerprint and the
 * modem build ID with the stored ones. A change of either asks for a reconcile pass with the cause
 * `ota`. The first start, with nothing stored, only stores the values.
 *
 * Part 2, the settings are checked again: the real reconciler runs that pass over three modem
 * settings that NightJar had committed before the update, with the real enforcement runtime behind
 * it. The update reset two of them:
 * - every setting is read again,
 * - each difference gives one drift event on the bus, with the trigger `ota`,
 * - a reset setting whose preflight passes is applied again through a journalled transaction,
 * - a reset setting whose preflight refuses (for example a profile that no longer matches) is not
 *   applied, and its value stays as the update left it,
 * - the setting that the update did not reset gives no drift and no change.
 *
 * Everything runs in the test process on in-memory settings. Nothing touches the phone settings or
 * the modem, so the test needs no lab device. The modem write itself is covered by the guarded
 * writer tests on the lab device.
 */
@RunWith(AndroidJUnit4::class)
class OtaReconcileTest {

    @Test
    fun aNewBuildFingerprintAsksForAnOtaPass() = runBlocking {
        val markers = MemoryMarkers(BuildMarker(fingerprint = OLD_BUILD, extBuildId = OLD_MODEM))
        val triggers = OtaTriggerSource({ NEW_BUILD }, markers, BuildBus(emptyList())).triggers().toList()

        assertEquals(listOf(TriggerCause.OTA), triggers.map { it.cause })
        assertEquals(NEW_BUILD, markers.stored?.fingerprint)
        assertEquals("The modem build ID must stay.", OLD_MODEM, markers.stored?.extBuildId)
    }

    @Test
    fun aNewModemBuildIdAsksForAnOtaPass() = runBlocking {
        val markers = MemoryMarkers(BuildMarker(fingerprint = OLD_BUILD, extBuildId = OLD_MODEM))
        val bus = BuildBus(listOf(OLD_MODEM, "", NEW_MODEM, NEW_MODEM))
        val triggers = OtaTriggerSource({ OLD_BUILD }, markers, bus).triggers().toList()

        // The same ID and an empty ID ask for nothing; the new ID asks once, its repeat does not.
        assertEquals(listOf(TriggerCause.OTA), triggers.map { it.cause })
        assertEquals(NEW_MODEM, markers.stored?.extBuildId)
    }

    @Test
    fun theSameBuildAndTheFirstStartAskForNoOtaPass() = runBlocking {
        val same = MemoryMarkers(BuildMarker(fingerprint = OLD_BUILD, extBuildId = OLD_MODEM))
        assertTrue(OtaTriggerSource({ OLD_BUILD }, same, BuildBus(listOf(OLD_MODEM))).triggers().toList().isEmpty())

        val first = MemoryMarkers(null)
        assertTrue(OtaTriggerSource({ NEW_BUILD }, first, BuildBus(listOf(NEW_MODEM))).triggers().toList().isEmpty())
        assertEquals(BuildMarker(fingerprint = NEW_BUILD, extBuildId = NEW_MODEM), first.stored)

        // An unreadable fingerprint is not a change.
        val unknown = MemoryMarkers(BuildMarker(fingerprint = OLD_BUILD, extBuildId = OLD_MODEM))
        assertTrue(OtaTriggerSource({ null }, unknown, BuildBus(emptyList())).triggers().toList().isEmpty())
    }

    @Test
    fun aMarkerThatCannotBeStoredStillAsksForThePass() = runBlocking {
        val markers = MemoryMarkers(BuildMarker(fingerprint = OLD_BUILD, extBuildId = OLD_MODEM))
        markers.broken = true
        val triggers = OtaTriggerSource({ NEW_BUILD }, markers, BuildBus(emptyList())).triggers().toList()
        assertEquals(listOf(TriggerCause.OTA), triggers.map { it.cause })
    }

    @Test
    fun afterAnUpdateEverySettingIsReadEachDriftIsReportedAndOnlyCheckedSettingsAreApplied() = runBlocking {
        val setup = Setup()
        // NightJar applied all three settings before the update.
        setup.commitBefore(setup.reset)
        setup.commitBefore(setup.refused)
        setup.commitBefore(setup.kept)
        // The update resets two of them to the stock value.
        setup.reset.value = STOCK
        setup.refused.value = STOCK

        val report = setup.reconciler.reconcile(SIM, setOf(TriggerCause.OTA))

        assertEquals(
            "Every setting must be read again.",
            setup.actions.map { it.meta.id }.sorted(),
            report.observed.sorted(),
        )
        val driftFeatures = report.drifts.map { it.report.target.featureId }.sorted()
        assertEquals(listOf(setup.refused.featureId, setup.reset.featureId).sorted(), driftFeatures)
        report.drifts.forEach { drift ->
            assertEquals(setOf(TriggerCause.OTA), drift.trigger)
            assertEquals(APPLIED, drift.report.desired)
            assertEquals(STOCK, drift.report.actual.value)
            assertTrue("A first drift must not hold the feature.", !drift.held)
        }
        // On the bus each difference is one info enforcement event of phase drift.
        val busDrifts = setup.bus.published.mapNotNull { it.enforcement_event }
            .filter { it.phase == EnforcementEvent.Phase.PHASE_DRIFT }
        assertEquals("Each difference gives one drift event on the bus.", 2, busDrifts.size)
        assertEquals(driftFeatures, busDrifts.map { it.feature_id }.sorted())
        busDrifts.forEach { event -> assertTrue("A drift event names its transaction.", event.txn_id != 0L) }

        // The checked setting is applied again through the journal.
        assertEquals(ExecutionResult.Committed, report.executed[setup.reset.meta.id])
        assertEquals(APPLIED, setup.reset.value)
        val reapply = setup.journal.all().last { it.actionId == setup.reset.meta.id }
        assertEquals(JournalState.COMMITTED, reapply.state)
        assertEquals("source:level:guard", reapply.trigger)

        // The refused setting is not applied: its preflight runs before any journal record.
        assertEquals(SkipReason.PREFLIGHT, report.skipped[setup.refused.meta.id])
        assertEquals(STOCK, setup.refused.value)
        assertEquals("The refused setting was written.", 0, setup.refused.applies)
        assertEquals(1, setup.journal.all().count { it.actionId == setup.refused.meta.id })

        // The setting that the update kept: no drift, no change.
        assertTrue(setup.kept.meta.id !in report.executed)
        assertTrue(setup.kept.meta.id !in report.skipped)
        assertEquals(0, setup.kept.applies)
    }

    @Test
    fun aSecondPassAfterTheReapplyFindsNoDrift() = runBlocking {
        val setup = Setup()
        setup.commitBefore(setup.reset)
        setup.reset.value = STOCK
        setup.reconciler.reconcile(SIM, setOf(TriggerCause.OTA))

        val again = setup.reconciler.reconcile(SIM, setOf(TriggerCause.OTA))

        assertTrue("The reapplied setting drifted again: ${again.drifts}", again.drifts.none {
            it.report.target.featureId == setup.reset.featureId
        })
        assertTrue(setup.reset.meta.id !in again.executed)
        assertEquals(1, setup.reset.applies)
    }

    @Test
    fun anUnreadableSettingAfterTheUpdateIsNotADriftAndGoesToTheRuntime() = runBlocking {
        val setup = Setup()
        setup.commitBefore(setup.reset)
        setup.reset.readable = false

        val report = setup.reconciler.reconcile(SIM, setOf(TriggerCause.OTA))

        assertTrue(report.drifts.isEmpty())
        // The runtime applies it without an old value and the user is told.
        assertTrue(setup.reset.meta.id in report.executed)
        assertEquals(null, report.skipped[setup.reset.meta.id])
    }

    /**
     * The reconciler, the runtime and three modem settings on SIM 1. The modem restart tests use
     * it too.
     */
    internal class Setup {
        val clocks = TestClocks()
        val journal = MemoryJournal()
        val policy = MemoryPolicyStore()
        val bus = QuietBus()
        val reset = ModemSetting("quality_ota_reset", preflightReady = true)
        val refused = ModemSetting("quality_ota_refused", preflightReady = false)
        val kept = ModemSetting("quality_ota_kept", preflightReady = true)
        val actions: List<ModemSetting> = listOf(reset, refused, kept)
        val runtime = EnforcementRuntime(
            journal, emptySet(), bus, clocks, AndroidEnforcementLog(),
        )
        val reconciler = DiffReconciler(
            actions.toSet(),
            policy,
            journal,
            { _, entry -> entry.value },
            RuntimeExecutor(runtime),
            DriftLedger(MemoryDrifts()),
            QuietHealth(),
            bus,
            clocks,
        )

        init {
            runBlocking {
                policy.replaceDesired(
                    actions.map { DesiredStateEntry(SIM, it.featureId, APPLIED, "level:guard", clocks.wallMs()) },
                )
            }
        }

        /** Runs the change of [setting] to the applied value before the update, through the runtime. */
        suspend fun commitBefore(setting: ModemSetting) {
            val wasReady = setting.preflightReady
            setting.preflightReady = true
            val outcome = runtime.execute(
                EnforcementRequest(setting, DesiredState(Target(setting.featureId, SIM), APPLIED, "policy"), "policy"),
            )
            setting.preflightReady = wasReady
            check(outcome is TransactionOutcome.Committed) { "The setup change did not commit: $outcome" }
            setting.applies = 0
        }
    }

    /** The executor that the app binds: the runtime's execute call, with its outcome mapped. */
    private class RuntimeExecutor(private val runtime: EnforcementRuntime) : PlanExecutor {
        override suspend fun execute(action: ActionPlugin, desired: DesiredState, trigger: String): ExecutionResult =
            when (val outcome = runtime.execute(EnforcementRequest(action, desired, trigger))) {
                TransactionOutcome.NoChange -> ExecutionResult.NoChange
                is TransactionOutcome.NotStarted -> ExecutionResult.NotStarted(outcome.reason)
                is TransactionOutcome.Aborted -> ExecutionResult.Aborted(outcome.reason)
                is TransactionOutcome.Committed -> ExecutionResult.Committed
                is TransactionOutcome.Failed -> ExecutionResult.Failed(outcome.reason)
                // An open record is not a result the reconciler can act on: nothing is known.
                is TransactionOutcome.Unresolved -> ExecutionResult.NotStarted(outcome.reason)
            }
    }

    /**
     * One in-memory modem setting with the rules of a guarded write: apply writes and reads back,
     * revert checks the expected-previous value. The preflight passes or refuses as set.
     */
    internal class ModemSetting(override val featureId: String, @Volatile var preflightReady: Boolean) : ActionPlugin {
        override val meta: PluginMeta = PluginMeta("${featureId}_action", 1, 1..1, emptySet(), emptySet())
        override val signallingCost: Boolean = false

        @Volatile
        var value: String = STOCK

        @Volatile
        var readable: Boolean = true

        @Volatile
        var applies: Int = 0

        override suspend fun changeKind(desired: DesiredState): ChangeKind = ChangeKind(MECHANISM)

        override suspend fun observe(target: Target): ActualState =
            if (readable) ActualState(target, value) else ActualState.unknown(target)

        override suspend fun plan(desired: DesiredState, actual: ActualState): PlanOutcome =
            PlanOutcome.of(desired, actual, MECHANISM)

        override suspend fun preflight(plan: Plan): PreflightResult =
            if (preflightReady) {
                PreflightResult.Ready
            } else {
                PreflightResult.Refused(RefuseReason.NOT_ALLOW_LISTED, "The profile does not match this build.")
            }

        override suspend fun apply(plan: Plan, txn: TxnId): ApplyResult {
            applies += 1
            value = plan.newValue
            return ApplyResult.Applied(value)
        }

        override suspend fun verify(plan: Plan): VerifyResult = VerifyResult.of(plan, observe(plan.target))

        override suspend fun revert(record: JournalRecord): RevertResult {
            val target = Target(record.featureId, record.sim ?: SimSlot.DEVICE)
            RevertResult.precheck(record, observe(target))?.let { return it }
            val previous = record.prevValue ?: return RevertResult.Failed("The record has no previous value.")
            value = previous
            return RevertResult.Reverted(previous)
        }
    }

    /** The stored build marker. When [broken] is true, a save fails like a full disk. */
    private class MemoryMarkers(initial: BuildMarker?) : BuildMarkerStore {
        @Volatile
        var stored: BuildMarker? = initial

        @Volatile
        var broken: Boolean = false

        override suspend fun load(): BuildMarker? = stored

        override suspend fun save(marker: BuildMarker) {
            if (broken) throw IOException("The test marker cannot be stored.")
            stored = marker
        }
    }

    /** A bus that gives the modem build information events of [ids], then ends. */
    private class BuildBus(private val ids: List<String>) : EventBus {
        override suspend fun publish(events: List<NormalizedEvent>) = Unit

        override fun tryPublish(event: NormalizedEvent): Boolean = true

        override fun events(filter: EventFilter): Flow<NormalizedEvent> =
            ids.map { NormalizedEvent(sim = -1, modem_build_info = ModemBuildInfo(ext_build_id = it)) }.asFlow()

        override val stats: StateFlow<BusStats> =
            MutableStateFlow(BusStats(published = 0L, dropped = 0L, reorderWindowMs = 0L, lagMs = 0L)).asStateFlow()
    }

    private class MemoryDrifts : DriftStateStore {
        @Volatile
        private var snapshot: DriftSnapshot? = null

        override suspend fun load(): DriftSnapshot? = snapshot

        override suspend fun save(snapshot: DriftSnapshot) {
            this.snapshot = snapshot
        }
    }

    private class QuietHealth : HealthRegistry {
        val reports: MutableList<Pair<String, PipelineHealth>> = Collections.synchronizedList(mutableListOf())

        override fun report(component: String, health: PipelineHealth) {
            reports += component to health
        }

        override val statuses: StateFlow<Map<String, PipelineHealth>> = MutableStateFlow(emptyMap())

        override val blindSpots: StateFlow<List<BlindSpot>> = MutableStateFlow(emptyList())
    }

    internal companion object {
        val SIM = SimSlot(0)
        const val STOCK = "00"
        const val APPLIED = "01"
        const val MECHANISM = "nv_item"
        const val OLD_BUILD = "test/quality/device:16/BUILD.1/1:user/release-keys"
        const val NEW_BUILD = "test/quality/device:16/BUILD.2/2:user/release-keys"
        const val OLD_MODEM = "MPSS.TEST.1.0-00001"
        const val NEW_MODEM = "MPSS.TEST.1.0-00002"
    }
}
