package dev.nightjar.mast.core.api.action

import dev.nightjar.mast.dal.api.plugin.ControlResult
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration

/**
 * Runs the provider write of [ActionPlugin.apply] with the rules that every apply follows.
 *
 * - The write runs in [NonCancellable], so a cancelled caller cannot stop a write half way. When
 *   the caller is cancelled, the write still finishes and the caller then gets a
 *   [CancellationException]. The journal transaction stays open, and recovery verifies it.
 * - No answer within [timeout] gives [ApplyResult.Uncertain].
 * - An exception from [write] gives [ApplyResult.Uncertain], because the request may have been
 *   sent. Errors (for example out of memory) are not caught.
 *
 * @throws IllegalArgumentException when [timeout] is not positive and finite.
 * @since apiLevel 1
 */
public suspend fun guardedApply(timeout: Duration, write: suspend () -> ControlResult): ApplyResult =
    when (val outcome = guardedCall(timeout, write)) {
        is CallOutcome.Answered -> ApplyResult.of(outcome.result)
        is CallOutcome.NoAnswer -> ApplyResult.Uncertain(outcome.detail)
    }

/**
 * Runs the provider write of [ActionPlugin.revert] with the same rules as [guardedApply]. No
 * answer or an exception gives [RevertResult.Uncertain].
 *
 * @throws IllegalArgumentException when [timeout] is not positive and finite.
 * @since apiLevel 1
 */
public suspend fun guardedRevert(timeout: Duration, write: suspend () -> ControlResult): RevertResult =
    when (val outcome = guardedCall(timeout, write)) {
        is CallOutcome.Answered -> RevertResult.of(outcome.result)
        is CallOutcome.NoAnswer -> RevertResult.Uncertain(outcome.detail)
    }

private sealed interface CallOutcome {
    data class Answered(val result: ControlResult) : CallOutcome
    data class NoAnswer(val detail: String) : CallOutcome
}

@Suppress("TooGenericExceptionCaught")
private suspend fun guardedCall(timeout: Duration, write: suspend () -> ControlResult): CallOutcome {
    require(timeout.isPositive() && timeout.isFinite()) { "The write timeout must be positive and finite: $timeout" }
    return withContext(NonCancellable) {
        try {
            val result = withTimeoutOrNull(timeout) { write() }
            if (result == null) {
                CallOutcome.NoAnswer("No answer within $timeout.")
            } else {
                CallOutcome.Answered(result)
            }
        } catch (e: CancellationException) {
            CallOutcome.NoAnswer("The write was cancelled after it started: ${e::class.simpleName}")
        } catch (e: Exception) {
            CallOutcome.NoAnswer("The write ended with an error after it started: ${e::class.simpleName}")
        }
    }
}
