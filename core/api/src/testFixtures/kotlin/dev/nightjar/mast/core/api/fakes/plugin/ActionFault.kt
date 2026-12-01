package dev.nightjar.mast.core.api.fakes.plugin

import dev.nightjar.mast.core.api.action.CanonicalValue
import dev.nightjar.mast.dal.api.plugin.RefuseReason

/**
 * One step of an action, named as the method of
 * [dev.nightjar.mast.core.api.action.ActionPlugin] that runs it.
 *
 * @property method The name of the interface method.
 */
public enum class ActionStep(public val method: String) {
    /** Reads the current value. */
    OBSERVE("observe"),

    /** Makes the plan. */
    PLAN("plan"),

    /** Runs the checks before a change. */
    PREFLIGHT("preflight"),

    /** Writes the new value. */
    APPLY("apply"),

    /** Reads the value back after the change. */
    VERIFY("verify"),

    /** Writes the previous value back. */
    REVERT("revert"),
    ;

    /** Step lookup by method name. */
    public companion object {
        /** Returns the step for [method], or null when no step has that method name. */
        public fun of(method: String): ActionStep? = entries.firstOrNull { it.method == method }
    }
}

/**
 * A failure that a test injects into one step of [FakeActionPlugin].
 *
 * Each fault is valid only for the steps in [steps]. [FakeActionPlugin.failNext] refuses another
 * step at once, so that a test cannot inject a fault that has no meaning.
 */
public sealed interface ActionFault {
    /** The steps that accept this fault. */
    public val steps: Set<ActionStep>

    /**
     * The step fails and nothing is written:
     * - observe gives an unknown state, plan gives an unknown outcome and verify gives an unknown
     *   result.
     * - preflight refuses with [RefuseReason.NOT_AVAILABLE].
     * - apply and revert fail.
     *
     * @property detail The detail text of the result.
     */
    public data class Fail(public val detail: String = "failed by the fake") : ActionFault {
        override val steps: Set<ActionStep> get() = ActionStep.entries.toSet()
    }

    /**
     * A safety check refuses the step and nothing is written.
     *
     * @property reason The refuse reason.
     * @property detail The detail text of the result.
     */
    public data class Refuse(
        public val reason: RefuseReason,
        public val detail: String = "refused by the fake",
    ) : ActionFault {
        override val steps: Set<ActionStep> get() = CHECKED_STEPS
    }

    /** The device or backend does not support the step. Nothing is written. */
    public data object Unsupported : ActionFault {
        override val steps: Set<ActionStep> get() = CHECKED_STEPS
    }

    /**
     * The step throws [error]. In apply and revert the write throws after it started, so the
     * result is uncertain and the value does not change. In the other steps the exception reaches
     * the caller.
     *
     * @property error The exception to throw.
     */
    public data class Throw(public val error: RuntimeException) : ActionFault {
        override val steps: Set<ActionStep> get() = ActionStep.entries.toSet()
    }

    /**
     * The step suspends until the caller cancels it. In apply and revert the write timeout then
     * fires, the result is uncertain and the value does not change.
     */
    public data object Hang : ActionFault {
        override val steps: Set<ActionStep> get() = ActionStep.entries.toSet()
    }

    /**
     * The write changes the value and then gives no answer, so the write timeout fires and the
     * result is uncertain. The engine must verify the setting and revert it.
     */
    public data object WrittenNoAnswer : ActionFault {
        override val steps: Set<ActionStep> get() = WRITE_STEPS
    }

    /**
     * The write stores [readBack] instead of the requested value and reports it as the read-back.
     * The next verify then gives a mismatch.
     *
     * @property readBack The value that the setting gets, as lower-case hexadecimal bytes.
     */
    public data class ReadBackDiffers(public val readBack: String) : ActionFault {
        init {
            require(CanonicalValue.isHexBytes(readBack)) { "The read-back value must be lower-case hexadecimal bytes." }
        }

        override val steps: Set<ActionStep> get() = WRITE_STEPS
    }
}

/** The steps that run safety checks. */
private val CHECKED_STEPS: Set<ActionStep> = setOf(ActionStep.PREFLIGHT, ActionStep.APPLY, ActionStep.REVERT)

/** The steps that write. */
private val WRITE_STEPS: Set<ActionStep> = setOf(ActionStep.APPLY, ActionStep.REVERT)
