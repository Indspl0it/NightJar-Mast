package dev.nightjar.mast.core.api.fakes.service

import dev.nightjar.mast.core.api.service.control.RestartActions
import dev.nightjar.mast.core.api.service.control.RestartOutcome

/**
 * A [RestartActions] that returns the outcome that the test sets and counts the calls. It runs no
 * command.
 *
 * @param outcome The outcome of every call until the test sets another one.
 */
public class FakeRestartActions(outcome: RestartOutcome = RestartOutcome.DONE) : RestartActions {
    /** The outcome of the next calls. */
    @Volatile public var outcome: RestartOutcome = outcome

    /** The number of [restartModem] calls. */
    @Volatile public var modemRestarts: Int = 0
        private set

    /** The number of [restartPhoneProcess] calls. */
    @Volatile public var phoneRestarts: Int = 0
        private set

    override suspend fun restartModem(): RestartOutcome {
        synchronized(this) { modemRestarts += 1 }
        return outcome
    }

    override suspend fun restartPhoneProcess(): RestartOutcome {
        synchronized(this) { phoneRestarts += 1 }
        return outcome
    }
}
