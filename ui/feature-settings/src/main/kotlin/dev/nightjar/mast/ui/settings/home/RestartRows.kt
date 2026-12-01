package dev.nightjar.mast.ui.settings.home

import dev.nightjar.mast.core.api.service.control.RestartActions
import dev.nightjar.mast.core.api.service.control.RestartOutcome
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** The restarts that the Settings screen offers. */
enum class RestartAction {
    /** Stop and start the modem processor. */
    MODEM,

    /** Stop the phone service. The system starts it again. */
    PHONE_SERVICE,
}

/** Why a restart row cannot be tapped now. */
enum class RestartBlock {
    /** The other restart runs now. */
    OTHER_RUNNING,
}

/**
 * The state of one restart row.
 *
 * @property running true while this restart runs.
 * @property block why the row cannot be tapped, or null when it can.
 * @property last the result of the last run of this restart in this screen, or null.
 */
data class RestartRowState(
    val running: Boolean = false,
    val block: RestartBlock? = null,
    val last: RestartOutcome? = null,
)

/**
 * The restart rows of the Settings screen.
 *
 * @property available false when this build has no restart actions. Then the rows are hidden.
 */
data class RestartUiState(
    val available: Boolean = false,
    val modem: RestartRowState = RestartRowState(),
    val phoneService: RestartRowState = RestartRowState(),
) {
    fun row(action: RestartAction): RestartRowState = when (action) {
        RestartAction.MODEM -> modem
        RestartAction.PHONE_SERVICE -> phoneService
    }
}

/**
 * Runs the restarts for the Settings screen and gives the state of their rows.
 *
 * - A restart starts at once on a tap. It does not wait for a call.
 * - One restart runs at a time. A tap while the other restart runs does nothing.
 * - A failure of the actions shows as [RestartOutcome.FAILED].
 */
class RestartRows(
    private val actions: RestartActions?,
    private val scope: CoroutineScope,
) {
    private val running = MutableStateFlow<RestartAction?>(null)
    private val last = MutableStateFlow<Map<RestartAction, RestartOutcome>>(emptyMap())

    /** The state of the rows. */
    val state: Flow<RestartUiState> = if (actions == null) {
        flowOf(RestartUiState())
    } else {
        combine(running, last) { now, results ->
            RestartUiState(
                available = true,
                modem = rowOf(RestartAction.MODEM, now, results),
                phoneService = rowOf(RestartAction.PHONE_SERVICE, now, results),
            )
        }
    }

    /** Starts [action] when no other restart runs. */
    fun restart(action: RestartAction) {
        val restarts = actions ?: return
        if (!running.compareAndSet(null, action)) return
        scope.launch {
            val outcome = try {
                when (action) {
                    RestartAction.MODEM -> restarts.restartModem()
                    RestartAction.PHONE_SERVICE -> restarts.restartPhoneProcess()
                }
            } catch (e: CancellationException) {
                running.value = null
                throw e
            } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
                RestartOutcome.FAILED
            }
            last.update { it + (action to outcome) }
            running.value = null
        }
    }

    companion object {
        /** The row state of [action] for the restart [now] that runs. */
        fun rowOf(
            action: RestartAction,
            now: RestartAction?,
            results: Map<RestartAction, RestartOutcome>,
        ): RestartRowState = RestartRowState(
            running = now == action,
            block = when {
                now == action -> null
                now != null -> RestartBlock.OTHER_RUNNING
                else -> null
            },
            last = results[action],
        )
    }
}
