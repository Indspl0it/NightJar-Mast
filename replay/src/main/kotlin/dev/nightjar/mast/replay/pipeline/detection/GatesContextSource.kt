package dev.nightjar.mast.replay.pipeline.detection

import dev.nightjar.mast.context.gates.ContextAnalyzerSource
import dev.nightjar.mast.context.gates.ContextFunctions
import dev.nightjar.mast.core.api.analyzer.descriptor.FieldScope
import dev.nightjar.mast.core.api.model.detection.SimContext
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.detection.dsl.GuardContext
import dev.nightjar.mast.detection.dsl.GuardType
import dev.nightjar.mast.detection.dsl.GuardValue
import dev.nightjar.mast.detection.runtime.exec.AnalyzerContextSource
import nightjar.contract.v1.CellKey
import nightjar.contract.v1.NetType
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.RegistrationState
import nightjar.contract.v1.SecurityState
import kotlin.time.Duration

/**
 * The scheduler's context source, over the gate functions of the context module.
 *
 * - The SIM context and every context function come from [ContextAnalyzerSource]: the context
 *   records, the per-SIM event history (`seen`, `count`).
 * - `event.<path>` reads the contract message of the event ([ContractEventFields]).
 * - `ctx.<path>` reads the SIM context ([ContextFieldTable]).
 * - `homePlmn(tower)` compares the tower's network with the SIM's home network.
 *
 * Unknown never passes a guard: every value that is not known is null or [GuardValue.Unknown],
 * and the gate functions answer false only where false keeps a warning (see
 * [ContextFunctions]). An event tagged as emergency always reads as in emergency. Baselines are
 * not wired, so the baseline functions are unknown.
 */
class GatesContextSource(
    private val source: ContextAnalyzerSource,
    private val fields: ContractEventFields,
    private val table: ContextFieldTable,
) : AnalyzerContextSource {

    override fun simContext(sim: SimSlot): SimContext? = source.simContext(sim)

    override fun guardContext(event: NormalizedEvent?, sim: SimSlot, simContext: SimContext?): GuardContext =
        GatesGuardContext(event, source.functions(event, sim), simContext, fields, table)

    private class GatesGuardContext(
        private val event: NormalizedEvent?,
        private val functions: ContextFunctions,
        private val simContext: SimContext?,
        private val fields: ContractEventFields,
        private val table: ContextFieldTable,
    ) : GuardContext {
        override fun eventField(path: List<String>): GuardValue =
            event?.let { fields.read(it, path) } ?: GuardValue.Unknown

        override fun contextField(path: List<String>): GuardValue = table.read(simContext, path)

        override fun seen(eventType: String, window: Duration?): Boolean? {
            val windowNs = window?.let { nanosOrNull(it) ?: return null }
            return functions.seen(eventType, windowNs)
        }

        override fun count(eventType: String, window: Duration): Long? {
            val windowNs = nanosOrNull(window) ?: return null
            return functions.count(eventType, windowNs)
        }

        override fun homePlmn(scope: FieldScope, path: List<String>): Boolean? {
            val home = simContext?.homePlmn ?: return null
            val tower = when (scope) {
                FieldScope.EVENT -> event?.let { fields.messageAt(it, path) }
                FieldScope.CTX -> table.towerAt(simContext, path)
            } as? CellKey ?: return null
            if (tower.mcc.isEmpty() || tower.mnc.isEmpty()) return null
            return tower.mcc == home.mcc && tower.mnc == home.mnc
        }

        override fun homeNetwork(): Boolean? = functions.homeNetwork()

        override fun roaming(): Boolean? = functions.roaming()

        override fun recentLongDisconnect(minutes: Long): Boolean? = functions.recentLongDisconnect(minutes)

        override fun twoGNormalHere(): Boolean = functions.twoGNormalHere()

        override fun familiarArea(): Boolean = functions.familiarArea()

        override fun attachWindow(): Boolean = functions.attachWindow()

        override fun securityState(): GuardValue =
            GuardValue.ofProtoEnum(functions.securityState()?.name, SECURITY_STATE_PREFIX)

        override fun selfInducedNetTypeChange(seconds: Long): Boolean? = functions.selfInducedNetTypeChange(seconds)

        private fun nanosOrNull(window: Duration): Long? =
            if (window.isNegative() || window.isInfinite()) null else window.inWholeNanoseconds
    }

    private companion object {
        const val SECURITY_STATE_PREFIX = "SECURITY_STATE_"
    }
}

/**
 * The `ctx.` fields that guards can read, from the SIM context. Each path reads unknown when the
 * SIM context or the value is not known; a contract enum at its unspecified value reads unknown.
 *
 * Fields: `net_type`, `serving_plmn` (text `mcc-mnc`), `tac`, `arfcn`, `band`, `rsrp_dbm`,
 * `sinr_db`, `country_mcc`, `security_state`, `registration_state`, and `cell` with the fields of
 * the serving cell key (`cell.mcc`, `cell.cell_id` and so on; `cell` itself is a tower for
 * `homePlmn`). Roaming, the emergency state and 2G presence are not fields: their context
 * functions know when they are unknown, and the snapshot does not.
 */
class ContextFieldTable(private val fields: ContractEventFields) {

    private class Scalar(val type: GuardType, val read: (SimContext) -> GuardValue)

    private val scalars: Map<String, Scalar> = buildScalars()

    private fun buildScalars(): Map<String, Scalar> {
        val out = LinkedHashMap<String, Scalar>()
        out["serving_plmn"] = Scalar(GuardType.Text) { c -> text(c.servingPlmn?.let { "${it.mcc}-${it.mnc}" }) }
        out["tac"] = Scalar(GuardType.Number) { c -> GuardValue.ofNumber(c.tac?.toDouble()) }
        out["arfcn"] = Scalar(GuardType.Number) { c -> GuardValue.ofNumber(c.arfcn?.toDouble()) }
        out["band"] = Scalar(GuardType.Text) { c -> text(c.band) }
        out["rsrp_dbm"] = Scalar(GuardType.Number) { c -> GuardValue.ofNumber(c.rsrpDbm?.toDouble()) }
        out["sinr_db"] = Scalar(GuardType.Number) { c -> GuardValue.ofNumber(c.sinrDb) }
        out["country_mcc"] = Scalar(GuardType.Text) { c -> text(c.countryMcc) }
        fields.enumTypeOf(NetType::class.java)?.let { type ->
            out["net_type"] = Scalar(type) { c -> enumOrUnknown(c.netType) }
        }
        fields.enumTypeOf(SecurityState::class.java)?.let { type ->
            out["security_state"] = Scalar(type) { c -> enumOrUnknown(c.securityState) }
        }
        fields.enumTypeOf(RegistrationState.State::class.java)?.let { type ->
            out["registration_state"] = Scalar(type) { c -> enumOrUnknown(c.registrationState) }
        }
        return out
    }

    private fun enumOrUnknown(value: Enum<*>?): GuardValue = value?.let { fields.enumValueOf(it) } ?: GuardValue.Unknown

    private val cellTypes: Map<List<String>, GuardType> = fields.messageTypes(CellKey::class.java)

    /** The type of each `ctx.` path, for the guard schema. */
    val types: Map<List<String>, GuardType> = buildMap {
        for ((name, scalar) in scalars) put(listOf(name), scalar.type)
        put(listOf(CELL), GuardType.Tower)
        for ((path, type) in cellTypes) put(listOf(CELL) + path, type)
    }

    /** The value of `ctx.<path>` in [context]. */
    fun read(context: SimContext?, path: List<String>): GuardValue {
        if (context == null || path.isEmpty()) return GuardValue.Unknown
        val head = path.first()
        if (head == CELL) {
            val cell = context.cellKey ?: return GuardValue.Unknown
            return fields.readFrom(cell, path.drop(1))
        }
        if (path.size != 1) return GuardValue.Unknown
        val reader = scalars[head]?.read ?: return GuardValue.Unknown
        return try {
            reader(context)
        } catch (_: RuntimeException) {
            GuardValue.Unknown
        }
    }

    /** The tower at `ctx.<path>`: only `ctx.cell`, the serving cell. */
    fun towerAt(context: SimContext?, path: List<String>): CellKey? =
        if (path == listOf(CELL)) context?.cellKey else null

    private companion object {
        const val CELL = "cell"

        fun text(value: String?): GuardValue = value?.takeIf { it.isNotEmpty() }?.let { GuardValue.Text(it) } ?: GuardValue.Unknown
    }
}
