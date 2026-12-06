package dev.nightjar.mast.app.wiring.towers

import dev.nightjar.mast.context.state.ContextRecord
import dev.nightjar.mast.context.state.ContextRecords
import dev.nightjar.mast.dal.api.model.SimInfo
import dev.nightjar.mast.dal.api.plugin.SimSlot
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import javax.inject.Provider

/**
 * The operators that each SIM uses, so a tower block reaches only the SIMs that can be served by that
 * tower. A tower belongs to one operator (its PLMN text `<mcc>-<mnc>`). A block that turns 2G off on a
 * SIM of another operator changes that SIM for no reason.
 */
interface SimOperators {
    /**
     * True when [sim] uses the operator [plmn] now, as its home network or its serving network. False
     * when the SIM uses another operator or when its operator is not known yet.
     */
    fun uses(sim: SimSlot, plmn: String): Boolean

    /**
     * The operators of each SIM (by SIM index), now and after each change. It always emits a first value. A change of an operator can
     * make a block reach a SIM, or stop reaching it, so the app runs the reconciler again then.
     */
    val operators: Flow<Map<Int, Set<String>>>

    /**
     * True while the operator of [sim] is not known yet and the SIM may still report it. A SIM is
     * pending when no operator is known, it has not reported a registration state, and it is in the
     * phone (or the SIM list was not read yet). A SIM that is not in the phone is never pending,
     * and a SIM that reported a registration state with no operator stops being pending: its
     * operator is then unknown for real and the SIM must not hold a block for ever.
     */
    fun isPending(sim: SimSlot): Boolean

    /**
     * The SIMs (by SIM index) that are pending now, and after each change. It always emits a first
     * value. When a SIM leaves this set, the app runs the reconciler again, so a block that was held
     * is checked against the operator that became known.
     */
    val pending: Flow<Set<Int>>

    companion object {
        /** Every SIM matches every operator. For a source that has no SIM data. */
        val ANY: SimOperators = object : SimOperators {
            override fun uses(sim: SimSlot, plmn: String): Boolean = true
            override val operators: Flow<Map<Int, Set<String>>> = flowOf(emptyMap())
            override fun isPending(sim: SimSlot): Boolean = false
            override val pending: Flow<Set<Int>> = flowOf(emptySet())
        }
    }
}

/**
 * Reads the operators from the context records: the home PLMN of the SIM card and the PLMN that
 * serves the SIM. The last serving PLMN counts even when it is old: it still says which operator the
 * SIM uses. The records are taken as a [Provider], so they are built when the first value is read.
 *
 * [simInfos] is the SIM list of the SIM provider. It says which SIMs are in the phone. An empty list
 * means that the list was not read yet. It is taken as a function, so it is read when first needed.
 */
class ContextSimOperators(
    private val records: Provider<ContextRecords>,
    private val simInfos: () -> StateFlow<List<SimInfo>> = { MutableStateFlow(emptyList()) },
) : SimOperators {
    override fun uses(sim: SimSlot, plmn: String): Boolean {
        val record = records.get().record(sim)?.value ?: return false
        return plmn in operatorsOf(record)
    }

    override fun isPending(sim: SimSlot): Boolean {
        val record = records.get().record(sim)?.value ?: return false
        return pendingIn(record, simInfos().value)
    }

    override val pending: Flow<Set<Int>> = flow {
        val all = records.get()
        val flows = all.slots.mapNotNull { all.record(it) }
        if (flows.isEmpty()) {
            emit(emptySet())
            return@flow
        }
        val states = combine(flows) { items -> items.toList() }
        emitAll(
            combine(simInfos(), states) { infos, items ->
                items.filter { pendingIn(it, infos) }.map { it.sim.index }.toSet()
            }.distinctUntilChanged(),
        )
    }

    override val operators: Flow<Map<Int, Set<String>>> = flow {
        val all = records.get()
        val flows = all.slots.mapNotNull { slot -> all.record(slot)?.map { slot.index to operatorsOf(it) } }
        if (flows.isEmpty()) {
            emit(emptyMap())
            return@flow
        }
        emitAll(combine(flows) { pairs -> pairs.toMap() }.distinctUntilChanged())
    }

    private companion object {
        /** True when [record] has no operator, has not reported a state, and its SIM may still report. */
        fun pendingIn(record: ContextRecord, infos: List<SimInfo>): Boolean {
            if (operatorsOf(record).isNotEmpty()) return false
            if (record.registrationState != null) return false
            // An empty list is not read yet: the SIM may be in the phone. A read list names the SIMs.
            return infos.isEmpty() || infos.any { it.slot == record.sim && it.present }
        }

        fun operatorsOf(record: ContextRecord): Set<String> =
            listOfNotNull(record.homePlmn?.toString(), record.servingPlmn?.value?.toString()).toSet()
    }
}
