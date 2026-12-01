package dev.nightjar.mast.context.gates

import dev.nightjar.mast.context.state.AttachTrigger
import dev.nightjar.mast.context.state.ContextRecord
import dev.nightjar.mast.context.state.freshOrNull
import dev.nightjar.mast.core.api.analyzer.descriptor.EventTypeNames
import dev.nightjar.mast.core.api.model.detection.TwoGPresence
import nightjar.contract.v1.SecurityState

/** The attach that is still inside the attach window, with its age. */
data class AttachInWindow(val trigger: AttachTrigger, val ageNs: Long)

/**
 * The context functions of one SIM at one time, as analyzer rules call them: `homeNetwork()`,
 * `roaming()`, `recentLongDisconnect(minutes)`, `twoGNormalHere()`,
 * `familiarArea()`, `securityState()`, `selfInducedNetTypeChange(seconds)`, `attachWindow()`,
 * `seen(Type, window)` and `count(Type, window)`.
 *
 * Unknown never reads as safe:
 * - A function that can only answer from the context returns null when the context does not know.
 * - `twoGNormalHere()`, `familiarArea()` and `attachWindow()` return false when they do not know,
 *   because a true answer lowers a warning. So an unknown value never removes a warning.
 *
 * Each call reads only memory and returns at once.
 *
 * @param record the context record of the SIM, or null when it is not known.
 * @param nowNs the time of the checked event, or of the timer tick, in elapsed nanoseconds.
 * @param history the event history of the SIM, or null when the phone has no such SIM.
 * @param currentSeq the sequence number of the checked event, or null for a timer tick. That event
 *   is not part of its own history.
 */
class ContextFunctions(
    private val record: ContextRecord?,
    val nowNs: Long,
    private val history: EventHistory?,
    private val currentSeq: Long? = null,
) {
    /** True when the SIM is on its home network. Null when the home or serving network is not known. */
    fun homeNetwork(): Boolean? {
        val home = record?.homePlmn ?: return null
        val serving = record.servingPlmn.freshOrNull(nowNs) ?: return null
        return serving == home
    }

    /** True when the SIM is roaming. Null when it is not known. */
    fun roaming(): Boolean? = record?.roaming.freshOrNull(nowNs)

    /**
     * True when the SIM came back from a long disconnection (at least 30 minutes) within [minutes]
     * before now. Null when the record has no events yet, or [minutes] is not 1 to
     * [GateTiming.MAX_FUNCTION_MINUTES].
     */
    fun recentLongDisconnect(minutes: Long): Boolean? {
        if (minutes !in 1..GateTiming.MAX_FUNCTION_MINUTES) return null
        val known = record?.takeIf { it.lastEventNs != null } ?: return null
        val end = known.lastLongDisconnect?.endNs ?: return false
        // A reconnection that the context saw a little after the checked event still counts.
        return (nowNs - end) in -GateTiming.CLOCK_SKEW_NS..minutes * GateTiming.MINUTE_NS
    }

    /**
     * True when the phone learned that 2G is normal for the serving network at this place. A
     * network that is not learned, or an unknown presence, is false.
     */
    fun twoGNormalHere(): Boolean = record?.twoGPresence.freshOrNull(nowNs) == TwoGPresence.TWO_G_NORMAL_HERE

    /** True when the phone knows this area from its own history. Unknown is false. */
    fun familiarArea(): Boolean = record?.familiarity.freshOrNull(nowNs)?.familiarArea == true

    /** True in the attach window. See [attachInWindow]. */
    fun attachWindow(): Boolean = attachInWindow() != null

    /**
     * The attach that puts now in the attach window: within [GateTiming.ATTACH_WINDOW_NS] after
     * boot, airplane mode off, a SIM insert or a modem restart. Null when now is not in the window,
     * or when the context does not know of an attach.
     */
    fun attachInWindow(): AttachInWindow? {
        if (nowNs in 0..GateTiming.ATTACH_WINDOW_NS) return AttachInWindow(AttachTrigger.BOOT, nowNs)
        val attach = record?.lastAttachTrigger?.takeIf { !it.stale } ?: return null
        val age = nowNs - attach.atNs
        // An attach that the context saw a little after the checked event still counts.
        return if (age in -GateTiming.CLOCK_SKEW_NS..GateTiming.ATTACH_WINDOW_NS) {
            AttachInWindow(attach.value, age.coerceAtLeast(0L))
        } else {
            null
        }
    }

    /** The security state of the radio link. Null when it is not known. */
    fun securityState(): SecurityState? = record?.securityState.freshOrNull(nowNs)

    /**
     * True when the user or NightJar changed the allowed network types within [seconds] before
     * now. Null when the record has no events yet, or [seconds] is negative or too large.
     */
    fun selfInducedNetTypeChange(seconds: Long): Boolean? {
        if (seconds !in 0..GateTiming.MAX_FUNCTION_MINUTES * SECONDS_PER_MINUTE) return null
        val known = record?.takeIf { it.lastEventNs != null } ?: return null
        return known.selfInducedNetTypeChange(seconds * GateTiming.SECOND_NS, nowNs)
    }

    /**
     * `seen(Type[, window])`: an event of [eventType] (a body name such as `EnforcementEvent`)
     * occurred within [windowNs] before now, or at any time when [windowNs] is null. See
     * [EventHistory.seen]. Null for an unknown type name or a lost history.
     */
    fun seen(eventType: String, windowNs: Long?): Boolean? {
        val type = EventTypeNames.typeOf(eventType) ?: return null
        return history?.seen(type, windowNs, nowNs, currentSeq)
    }

    /**
     * `count(Type, window)`: the number of events of [eventType] within [windowNs] before now. See
     * [EventHistory.count]. Null for an unknown type name or a lost history.
     */
    fun count(eventType: String, windowNs: Long): Long? {
        val type = EventTypeNames.typeOf(eventType) ?: return null
        return history?.count(type, windowNs, nowNs, currentSeq)
    }

    private companion object {
        const val SECONDS_PER_MINUTE: Long = 60L
    }
}
