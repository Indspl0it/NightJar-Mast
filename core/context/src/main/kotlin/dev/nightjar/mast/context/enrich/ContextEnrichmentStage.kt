package dev.nightjar.mast.context.enrich

import dev.nightjar.mast.context.state.ContextRecord
import dev.nightjar.mast.context.state.ContextRecords
import dev.nightjar.mast.context.state.ContextReducer
import dev.nightjar.mast.dal.api.plugin.SimSlot
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import nightjar.contract.v1.IdentityRequested
import nightjar.contract.v1.IntegrityAlg
import nightjar.contract.v1.Layer
import nightjar.contract.v1.NetType
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.RejectReceived
import nightjar.contract.v1.RrcEventObserved
import nightjar.contract.v1.SecurityModeObserved
import nightjar.contract.v1.SecurityState

/**
 * The ordered context stage. The event bus calls [process] for every event, in event order for
 * each SIM, before the analyzer runtime sees the event.
 *
 * For each event it does two things, in this order:
 * 1. It fills the protection fields that the producer leaves to the context service, from the
 *    security state of the SIM at that moment, which is the state before this event:
 *    - `IdentityRequested` with no `security_state` and `protected` not set: `security_state` gets
 *      the state, and `protected` is true when the state is `NAS_SECURE` or higher. Exception: on
 *      a new connection after idle, before that connection runs a security mode command, the
 *      secure state comes only from the kept NAS context. Only the message header (a producer
 *      that sets `protected`) can show that the request uses it, so an unmarked request is a
 *      plain message: `security_state` NONE and `protected` false.
 *    - `RejectReceived` with unknown protection: before NAS security it is `PROTECTION_UNPROTECTED`,
 *      because a message without a security context cannot have integrity protection. In a secure
 *      context it stays unknown: the modem also reports plain rejects that it then discards, and
 *      the producer cannot always say which, so a guess of "protected" would read safe.
 *    - `RedirectObserved` with `pre_security` not set: true when the state is below `AS_SECURE`,
 *      because a radio connection release is protected by access-stratum security.
 * 2. It applies the event to the context records.
 *
 * A field is filled only when the state is known for the message: the state is not unknown, not
 * stale from a restore, and a secure state was reached in the same radio family as the message
 * (see [SecurityFamily]). Otherwise the field stays as the producer sent it, which reads as
 * unknown or unsafe, never as safe. A field that the producer set is never changed.
 *
 * Thread safety: calls for one SIM must come in order from one thread at a time (the bus runs one
 * dispatcher per SIM). Calls for different SIMs may run at the same time.
 */
class ContextEnrichmentStage(private val records: ContextRecords) {

    /** The family in which the current secure state of each SIM slot was reached. In memory only. */
    private val families = ConcurrentHashMap<Int, SecurityFamily>()

    /**
     * The SIM slots whose secure state comes only from the NAS context kept over idle: the new
     * connection has run no security mode command yet. In memory only.
     */
    private val idleKept: MutableSet<Int> = ConcurrentHashMap.newKeySet()

    private val filled = AtomicLong()
    private val leftUnknown = AtomicLong()

    /** Events in which a field was filled from the context. */
    val filledCount: Long get() = filled.get()

    /** Events with a field for the context service that stayed unfilled, because the state was not known. */
    val unknownCount: Long get() = leftUnknown.get()

    /** Enriches [event], applies it to the records, and returns the enriched event for the analyzers. */
    fun process(event: NormalizedEvent): NormalizedEvent {
        val enriched = enrich(event)
        val slots = targetSlots(event.sim)
        val before = slots.associateWith { records.record(it)?.value?.securityState?.value }
        records.apply(enriched)
        for (slot in slots) {
            trackFamily(slot, before[slot], enriched)
            trackIdle(slot, before[slot], enriched)
        }
        return enriched
    }

    /**
     * Marks [slot] as "secure only by the NAS context kept over idle": an RRC connection release in
     * a secure state. The mark ends at the first security mode command that the new connection
     * runs (accepted, or with ciphering on), or when the state is no longer secure.
     */
    private fun trackIdle(slot: SimSlot, before: SecurityState?, event: NormalizedEvent) {
        val after = records.record(slot)?.value?.securityState?.value
        val smc = event.security_mode_observed
        when {
            after == null || !after.secure() -> idleKept.remove(slot.index)
            smc != null && (smc.accepted || smc.ciphering_on == true) -> idleKept.remove(slot.index)
            event.rrc_event_observed?.kind == RrcEventObserved.Kind.KIND_CONNECTION_RELEASE && before?.secure() == true ->
                idleKept.add(slot.index)
        }
    }

    /** The enriched copy of [event], or [event] itself when nothing is filled. It changes no record. */
    fun enrich(event: NormalizedEvent): NormalizedEvent {
        val identity = event.identity_requested
        val reject = event.reject_received
        val redirect = event.redirect_observed
        val wantsContext = (identity != null && identity.security_state == SecurityState.SECURITY_STATE_UNSPECIFIED &&
            !identity.protected_) ||
            (reject != null && reject.protection == RejectReceived.Protection.PROTECTION_UNSPECIFIED && !reject.protected_) ||
            (redirect != null && !redirect.pre_security)
        if (!wantsContext) return event

        val record = recordFor(event.sim)
        val out = when {
            identity != null -> {
                val state = stateFor(record, SecurityFamily.of(identity.layer, identity.net_type, record?.currentNetType()))
                val plainAfterIdle = state != null && state.secure() && record != null && record.sim.index in idleKept
                when {
                    state == null -> null
                    // Only the message header can show that a request on a new connection uses the
                    // NAS context kept over idle. The producer did not mark it protected, so it is
                    // a plain message: the state of this message is "no security".
                    plainAfterIdle -> event.copy(identity_requested = fillIdentity(identity, SecurityState.SECURITY_STATE_NONE))
                    else -> event.copy(identity_requested = fillIdentity(identity, state))
                }
            }
            reject != null -> {
                val state = stateFor(record, SecurityFamily.of(null, reject.net_type, record?.currentNetType()))
                when {
                    state == null -> null
                    state.secure() -> event // Known secure context: the reject protection stays unknown on purpose.
                    else -> event.copy(
                        reject_received = reject.copy(protection = RejectReceived.Protection.PROTECTION_UNPROTECTED),
                    )
                }
            }
            redirect != null -> {
                val state = stateFor(record, SecurityFamily.of(null, redirect.source_net_type, record?.currentNetType()))
                when (state) {
                    null -> null
                    // After access-stratum security the release is protected: false is already right.
                    SecurityState.SECURITY_STATE_AS_SECURE -> event
                    else -> event.copy(redirect_observed = redirect.copy(pre_security = true))
                }
            }
            else -> event
        }
        if (out == null) {
            leftUnknown.incrementAndGet()
            return event
        }
        if (out !== event) filled.incrementAndGet()
        return out
    }

    private fun fillIdentity(identity: IdentityRequested, state: SecurityState): IdentityRequested =
        identity.copy(security_state = state, protected_ = state.secure())

    /**
     * The security state of [record] for a message of [family], or null when it is not known for
     * that message. A state below `NAS_SECURE` holds for every family: nothing is established.
     */
    private fun stateFor(record: ContextRecord?, family: SecurityFamily?): SecurityState? {
        val stamped = record?.securityState ?: return null
        if (stamped.stale) return null
        val state = stamped.value
        if (!state.secure()) return state
        val reachedIn = families[record.sim.index] ?: return null
        return if (family != null && family == reachedIn) state else null
    }

    /**
     * Records the family in which the secure state of [slot] was reached. Only a command that
     * establishes security sets it: a 2G ciphering indication with ciphering on, or an accepted NAS
     * security mode command with a real integrity algorithm. An access-stratum command only raises
     * a state inside the family of the NAS command before it, so it keeps the family. A state below
     * `NAS_SECURE`, or an unknown state, clears it. [before] is the state before the event.
     */
    private fun trackFamily(slot: SimSlot, before: SecurityState?, event: NormalizedEvent) {
        val record = records.record(slot)?.value ?: return
        val after = record.securityState?.value
        if (after == null || !after.secure()) {
            families.remove(slot.index)
            return
        }
        val smc = event.security_mode_observed
        if (smc == null || !establishes(smc)) {
            // Secure before and after, with no new security: the family stays. A secure state that
            // appeared without an establishing command (for example from a restore) has no family.
            if (before == null || !before.secure()) families.remove(slot.index)
            return
        }
        val family = SecurityFamily.of(smc.layer, smc.net_type, record.currentNetType())
        if (family == null) {
            // A secure state of an unknown family is not usable for any message.
            families.remove(slot.index)
        } else {
            families[slot.index] = family
        }
    }

    private fun establishes(smc: SecurityModeObserved): Boolean = when {
        smc.layer in GERAN_LAYERS || smc.net_type == NetType.NET_TYPE_GSM -> smc.ciphering_on == true
        smc.layer == Layer.LAYER_NAS -> smc.accepted && smc.int_alg in REAL_INTEGRITY
        else -> false
    }

    private fun recordFor(sim: Int): ContextRecord? {
        val slots = records.slots
        val slot = if (sim == ContextReducer.DEVICE_SIM) {
            // A message without a SIM belongs to a SIM only on a phone with one SIM slot.
            slots.singleOrNull()
        } else {
            slots.firstOrNull { it.index == sim }
        } ?: return null
        return records.record(slot)?.value
    }

    private fun targetSlots(sim: Int): List<SimSlot> =
        if (sim == ContextReducer.DEVICE_SIM) records.slots else records.slots.filter { it.index == sim }

    private fun ContextRecord.currentNetType(): NetType? = netType?.takeUnless { it.stale }?.value

    private fun SecurityState.secure(): Boolean =
        this == SecurityState.SECURITY_STATE_NAS_SECURE || this == SecurityState.SECURITY_STATE_AS_SECURE

    private companion object {
        val GERAN_LAYERS = setOf(Layer.LAYER_GSM_RR, Layer.LAYER_GSM_MM, Layer.LAYER_GPRS_LLC)

        // The same set as the security state machine: null integrity (EIA0, NIA0) is not security.
        val REAL_INTEGRITY = setOf(
            IntegrityAlg.INTEGRITY_ALG_EIA1,
            IntegrityAlg.INTEGRITY_ALG_EIA2,
            IntegrityAlg.INTEGRITY_ALG_EIA3,
            IntegrityAlg.INTEGRITY_ALG_NIA1,
            IntegrityAlg.INTEGRITY_ALG_NIA2,
            IntegrityAlg.INTEGRITY_ALG_NIA3,
            IntegrityAlg.INTEGRITY_ALG_UIA1,
            IntegrityAlg.INTEGRITY_ALG_UIA2,
        )
    }
}
