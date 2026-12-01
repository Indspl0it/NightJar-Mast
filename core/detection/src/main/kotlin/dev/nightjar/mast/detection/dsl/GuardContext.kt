package dev.nightjar.mast.detection.dsl

import dev.nightjar.mast.core.api.analyzer.descriptor.FieldScope
import kotlin.time.Duration

/**
 * What a guard expression can read while the runtime evaluates it: the fields of the current
 * event, the analyzer context and the context functions.
 *
 * Every method returns null or [GuardValue.Unknown] when it does not know the answer. Every
 * default returns that, so an implementation overrides only what it knows. The evaluator catches
 * an exception from any method, counts it and uses an unknown value instead. Methods should
 * return quickly: the evaluator cannot stop a call that is running, it can only stop after it.
 */
interface GuardContext {
    /** The value of `event.<path>` in the current event. */
    fun eventField(path: List<String>): GuardValue = GuardValue.Unknown

    /** The value of `ctx.<path>`. */
    fun contextField(path: List<String>): GuardValue = GuardValue.Unknown

    /** `seen(Type[, window])`: an event of [eventType] occurred, within [window] when not null. */
    fun seen(eventType: String, window: Duration?): Boolean? = null

    /** `count(Type, window)`: the number of events of [eventType] within [window]. */
    fun count(eventType: String, window: Duration): Long? = null

    /** `homePlmn(tower)`: the tower in the field belongs to the home network of the SIM. */
    fun homePlmn(scope: FieldScope, path: List<String>): Boolean? = null

    /** `homeNetwork()`: the SIM is on its home network. */
    fun homeNetwork(): Boolean? = null

    /** `roaming()`: the SIM is roaming. */
    fun roaming(): Boolean? = null

    /** `recentLongDisconnect(minutes)`: the phone came back from a long disconnection within [minutes]. */
    fun recentLongDisconnect(minutes: Long): Boolean? = null

    /** `twoGNormalHere()`: the phone learned that 2G is normal in this area. */
    fun twoGNormalHere(): Boolean? = null

    /** `familiarArea()`: the phone knows this area from its own history. */
    fun familiarArea(): Boolean? = null

    /** `attachWindow()`: the phone is in the short window after it attached to the network. */
    fun attachWindow(): Boolean? = null

    /**
     * `securityState()`: the security state of the radio link, as a [GuardValue.Constant] with a
     * name of [GuardType.SECURITY_STATE] (use [GuardValue.ofProtoEnum]).
     */
    fun securityState(): GuardValue = GuardValue.Unknown

    /** `selfInducedNetTypeChange(seconds)`: NightJar changed the network type itself within [seconds]. */
    fun selfInducedNetTypeChange(seconds: Long): Boolean? = null

    /** `baseline(metric).tail(value)`: the tail probability of [value] under the baseline of [metric]. */
    fun baselineTail(metric: String, value: Double): Double? = null

    /** `baseline(metric).ratio(value)`: the ratio of [value] to the baseline of [metric]. */
    fun baselineRatio(metric: String, value: Double): Double? = null

    companion object {
        /** A context that knows nothing. Every guard that reads it is unknown. */
        val NOTHING_KNOWN: GuardContext = object : GuardContext {}
    }
}
