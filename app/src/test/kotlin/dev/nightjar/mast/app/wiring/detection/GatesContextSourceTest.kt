package dev.nightjar.mast.app.wiring.detection

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import dev.nightjar.mast.context.gates.ContextAnalyzerSource
import dev.nightjar.mast.context.gates.EventHistories
import dev.nightjar.mast.context.state.ContextRecords
import dev.nightjar.mast.core.api.event.BusStats
import dev.nightjar.mast.core.api.event.EventBus
import dev.nightjar.mast.core.api.event.EventFilter
import dev.nightjar.mast.core.api.service.platform.Clock
import dev.nightjar.mast.dal.api.model.Plmn
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.detection.dsl.GuardCompileResult
import dev.nightjar.mast.detection.dsl.GuardCompiler
import dev.nightjar.mast.detection.dsl.GuardContext
import dev.nightjar.mast.detection.dsl.GuardEvaluator
import dev.nightjar.mast.detection.dsl.GuardValue
import dev.nightjar.mast.replay.pipeline.detection.ContextFieldTable
import dev.nightjar.mast.replay.pipeline.detection.ContractEventFields
import dev.nightjar.mast.replay.pipeline.detection.GatesContextSource
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import nightjar.contract.v1.CellKey
import nightjar.contract.v1.CellObserved
import nightjar.contract.v1.Confidence
import nightjar.contract.v1.EnforcementEvent
import nightjar.contract.v1.NetType
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.Source
import org.junit.Test

class GatesContextSourceTest {
    private val sim0 = SimSlot(0)
    private val sim1 = SimSlot(1)
    private val records = ContextRecords(listOf(sim0, sim1))
    private val clock = FakeClock(T0)
    private val gates = ContextAnalyzerSource(records, EventHistories(records.slots), clock)
        .also { it.markHistoryLost() }
    private val fields = ContractEventFields()
    private val table = ContextFieldTable(fields)
    private val source = GatesContextSource(gates, fields, table)
    private val schema = fields.schema(emptySet(), table.types)
    private val evaluator = GuardEvaluator()
    private var seq = 0L

    private fun context(event: NormalizedEvent? = null, sim: SimSlot = sim0): GuardContext =
        source.guardContext(event, sim, source.simContext(sim))

    private fun result(text: String, context: GuardContext, eventTypes: Set<String> = emptySet()): Boolean? {
        val compiled = GuardCompiler.condition(text, schema, eventTypes)
        check(compiled is GuardCompileResult.Ok) { "The guard did not compile: $text: $compiled" }
        return evaluator.evaluate(compiled.value, context).value
    }

    private fun event(atNs: Long, sim: Int = 0) = NormalizedEvent(
        seq = ++seq,
        ts_elapsed_ns = atNs,
        sim = sim,
        source = Source.SOURCE_OTA,
        confidence = Confidence.CONFIDENCE_HIGH,
        backend = "qualcomm",
        enforcement_event = EnforcementEvent(),
    )

    private fun servingCell(atNs: Long) = NormalizedEvent(
        seq = ++seq,
        ts_elapsed_ns = atNs,
        sim = 0,
        source = Source.SOURCE_OTA,
        confidence = Confidence.CONFIDENCE_HIGH,
        backend = "qualcomm",
        cell_observed = CellObserved(
            cell = CellKey(
                net_type = NetType.NET_TYPE_LTE,
                mcc = "001",
                mnc = "01",
                tac_or_lac = 4660,
                cell_id = 256L,
                pci = 17,
                arfcn = 1300,
                band = "B3",
            ),
            serving = true,
            registered = true,
            rsrp = -95,
            sinr = 12,
            rsrq = Int.MIN_VALUE,
            rssi = Int.MIN_VALUE,
        ),
    )

    @Test
    fun `nothing known never passes a guard or its negation`() {
        val pairs = listOf(
            "homeNetwork()" to "!homeNetwork()",
            "roaming()" to "!roaming()",
            "recentLongDisconnect(10)" to "!recentLongDisconnect(10)",
            "selfInducedNetTypeChange(60)" to "!selfInducedNetTypeChange(60)",
            "securityState() == AS_SECURE" to "securityState() != AS_SECURE",
            "ctx.tac > 0" to "ctx.tac <= 0",
            "ctx.band == 'B3'" to "ctx.band != 'B3'",
            "ctx.net_type == LTE" to "ctx.net_type != LTE",
            "ctx.cell.pci == 17" to "ctx.cell.pci != 17",
            "homePlmn(ctx.cell)" to "!homePlmn(ctx.cell)",
            "seen(EnforcementEvent)" to "!seen(EnforcementEvent)",
            "count(EnforcementEvent, 10m) > 0" to "count(EnforcementEvent, 10m) == 0",
        )
        for (sim in listOf(sim0, sim1, SimSlot.DEVICE)) {
            val known = context(sim = sim)
            for ((positive, negative) in pairs) {
                assertWithMessage("$positive on $sim").that(result(positive, known)).isNull()
                assertWithMessage("$negative on $sim").that(result(negative, known)).isNull()
            }
        }
    }

    @Test
    fun `functions that lower a warning read false when they do not know`() {
        val known = context()
        assertThat(result("twoGNormalHere()", known)).isFalse()
        assertThat(result("familiarArea()", known)).isFalse()
        assertThat(result("attachWindow()", known)).isFalse()
    }

    @Test
    fun `a guard cannot ask for the emergency state`() {
        // The runner decides this for an analyzer, with one flag, so the guard language has no such function.
        val compiled = GuardCompiler.condition("inEmergency()", schema, emptySet())
        assertThat(compiled).isNotInstanceOf(GuardCompileResult.Ok::class.java)
    }

    @Test
    fun `seen and count read the history that the scheduler bus fed`() = runTest {
        val first = event(T0 + 6 * MINUTE_NS)
        val second = event(T0 + 7 * MINUTE_NS)
        val checked = event(T0 + 10 * MINUTE_NS)
        val bus = HistoryFeedingBus(ListBus(listOf(first, second, checked)), gates::observe)
        assertThat(bus.events().toList()).containsExactly(first, second, checked).inOrder()

        clock.nowNs = T0 + 10 * MINUTE_NS
        val atChecked = context(checked)
        // The checked event is not its own history.
        assertThat(result("count(EnforcementEvent, 5m) == 2", atChecked)).isTrue()
        assertThat(result("seen(EnforcementEvent, 5m)", atChecked)).isTrue()
        // A window that reaches back before the process started is unknown for count, but an
        // event seen inside it still answers seen.
        assertThat(result("count(EnforcementEvent, 20m) >= 0", atChecked)).isNull()
        assertThat(result("seen(EnforcementEvent, 20m)", atChecked)).isTrue()
        // The other SIM had none of these events after the start.
        assertThat(result("count(EnforcementEvent, 5m) == 0", context(sim = sim1))).isTrue()
        assertThat(result("seen(EnforcementEvent, 20m)", context(sim = sim1))).isNull()
    }

    @Test
    fun `a failing history never stops the event`() = runTest {
        val events = listOf(event(T0 + MINUTE_NS), event(T0 + 2 * MINUTE_NS))
        val bus = HistoryFeedingBus(ListBus(events)) { throw IllegalStateException("synthetic history failure") }
        assertThat(bus.events().toList()).containsExactlyElementsIn(events).inOrder()
    }

    @Test
    fun `context fields and homePlmn read the SIM context`() {
        records.apply(servingCell(T0 + MINUTE_NS))
        clock.nowNs = T0 + MINUTE_NS + SECOND_NS
        assertThat(result("ctx.band == 'B3' && ctx.tac == 4660 && ctx.arfcn == 1300", context())).isTrue()
        assertThat(result("ctx.net_type == LTE && ctx.cell.pci == 17", context())).isTrue()
        assertThat(result("ctx.serving_plmn == '001-01' && ctx.rsrp_dbm == -95", context())).isTrue()
        // Not set in the context: unknown, never a default.
        assertThat(result("ctx.security_state == AS_SECURE", context())).isNull()
        assertThat(result("ctx.registration_state != REGISTERED_HOME", context())).isNull()

        // The home network is not known yet.
        assertThat(result("homePlmn(ctx.cell)", context())).isNull()
        records.setHomePlmn(sim0, Plmn("001", "01"))
        assertThat(result("homePlmn(ctx.cell)", context())).isTrue()
        val cellEvent = servingCell(T0 + MINUTE_NS + SECOND_NS)
        assertThat(result("homePlmn(event.cell)", context(cellEvent), setOf("CellObserved"))).isTrue()
        records.setHomePlmn(sim0, Plmn("001", "02"))
        assertThat(result("homePlmn(ctx.cell)", context())).isFalse()
        assertThat(result("homePlmn(event.cell)", context(cellEvent), setOf("CellObserved"))).isFalse()
    }

    @Test
    fun `event fields read the event and unknown paths stay unknown`() {
        val known = context(event(T0 + MINUTE_NS))
        assertThat(known.eventField(listOf("no_such_field"))).isEqualTo(GuardValue.Unknown)
        assertThat(context(null).eventField(listOf("action"))).isEqualTo(GuardValue.Unknown)
        assertThat(known.contextField(listOf("no_such_field"))).isEqualTo(GuardValue.Unknown)
        assertThat(known.contextField(listOf("cell", "pci", "extra"))).isEqualTo(GuardValue.Unknown)
        assertThat(known.contextField(emptyList())).isEqualTo(GuardValue.Unknown)
    }

    @Test
    fun `the schema types each context field`() {
        assertThat(table.types.keys).containsAtLeast(
            listOf("net_type"),
            listOf("serving_plmn"),
            listOf("tac"),
            listOf("band"),
            listOf("security_state"),
            listOf("registration_state"),
            listOf("cell"),
            listOf("cell", "pci"),
            listOf("cell", "mcc"),
        )
        // Values the snapshot cannot mark as unknown are not fields.
        assertThat(table.types.keys).containsNoneOf(listOf("roaming"), listOf("emergency_state"))
    }

    private class FakeClock(var nowNs: Long) : Clock {
        override fun elapsedNs(): Long = nowNs
        override fun wallMs(): Long = BASE_WALL_MS + nowNs / NANOS_PER_MS
    }

    private class ListBus(private val list: List<NormalizedEvent>) : EventBus {
        override suspend fun publish(events: List<NormalizedEvent>) = Unit
        override fun tryPublish(event: NormalizedEvent): Boolean = false
        override fun events(filter: EventFilter): Flow<NormalizedEvent> = list.asFlow()
        override val stats: StateFlow<BusStats> = MutableStateFlow(BusStats(0, 0, 0, 0))
    }

    private companion object {
        const val SECOND_NS = 1_000_000_000L
        const val MINUTE_NS = 60 * SECOND_NS
        const val NANOS_PER_MS = 1_000_000L
        const val BASE_WALL_MS = 1_700_000_000_000L

        // Two hours after boot: past the attach window after boot.
        const val T0 = 120 * MINUTE_NS
    }
}
