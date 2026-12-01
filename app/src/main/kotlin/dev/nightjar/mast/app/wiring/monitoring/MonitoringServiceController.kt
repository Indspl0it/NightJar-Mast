package dev.nightjar.mast.app.wiring.monitoring

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean

/** What the system said to a request to start the monitoring foreground service. */
enum class StartOutcome {
    /** The system accepted the start. The service then enters the foreground by itself. */
    STARTED,

    /** The system refused the start, for example because the app has no start right in the background. */
    REFUSED,
}

/** The calls that [MonitoringServiceController] makes on the monitoring foreground service. */
interface MonitoringForegroundPort {
    /** Asks the system to start the service. Never throws: a refusal is [StartOutcome.REFUSED]. */
    fun start(): StartOutcome

    /** Stops the service. Does nothing when it is not running. Never throws. */
    fun stop()
}

/** Where the monitoring foreground service stands. */
enum class MonitoringServiceState {
    /** The controller has made no decision yet. Nothing is reported. */
    NOT_DECIDED,

    /** Monitoring is switched off, so the service does not run. */
    OFF,

    /** Monitoring is on and the system accepted the start. */
    RUNNING,

    /** Monitoring is on, but the system refused the start. The next wake event tries once. */
    REFUSED,

    /**
     * Monitoring is on, the service ran, and then it ended while the process lived (the system
     * stopped it). The next wake event starts it again once.
     */
    STOPPED,
}

/**
 * Keeps the monitoring foreground service in step with the monitoring setting.
 *
 * The service does no work. It only keeps the app process in the foreground state, so Android does
 * not freeze it while the screen is closed and the event pipeline goes on running.
 *
 * Everything is driven by events, with no timer and no retry loop:
 * - The monitoring setting turns on: the controller starts the service. It turns off: the
 *   controller stops the service at once.
 * - A start that the system refuses (Android 12 and later refuse a foreground service start from
 *   the background unless an exemption applies) sets [MonitoringServiceState.REFUSED]. It does not
 *   try again by itself. The next wake event tries once. A wake event is one that can change the
 *   outcome: the app comes to the foreground, the root bridge wakes the app after a modem restart.
 * - A service that starts but cannot enter the foreground reports that ([serviceFailed]). The
 *   effect is the same as a refused start.
 * - A service that ends while it should run (its `onDestroy`, [serviceStopped]) sets
 *   [MonitoringServiceState.STOPPED]; the next wake event starts it again once. The end of a
 *   service that monitoring switched off, or that never entered the foreground, changes nothing.
 * - A wake event while the service runs, or while monitoring is off, does nothing.
 *
 * All events go through one collector, so a setting change and a wake never run at the same time.
 *
 * @param monitoringOn the monitoring setting. An error in this flow keeps the last value, or "on"
 *   when no value came yet (the default of the setting).
 * @param wakes one value for each event that can change the outcome of a refused start.
 * @param serviceFailed one value when the service could not enter the foreground.
 * @param port the calls on the service.
 * @param serviceStopped one value when the service ended while the process lived.
 */
class MonitoringServiceController(
    private val monitoringOn: Flow<Boolean>,
    private val wakes: Flow<Unit>,
    private val serviceFailed: Flow<Unit>,
    private val port: MonitoringForegroundPort,
    private val serviceStopped: Flow<Unit> = emptyFlow(),
) {
    private sealed interface Event {
        data class Setting(val on: Boolean) : Event
        data object Wake : Event
        data object ServiceFailed : Event
        data object ServiceStopped : Event
    }

    private val started = AtomicBoolean(false)
    private val mutableState = MutableStateFlow(MonitoringServiceState.NOT_DECIDED)

    /** The state of the service. It changes only on an event. */
    val state: StateFlow<MonitoringServiceState> = mutableState.asStateFlow()

    /** Starts the controller in [scope]. Returns null when it was started before. */
    fun start(scope: CoroutineScope): Job? {
        if (!started.compareAndSet(false, true)) return null
        return scope.launch {
            var wanted = false
            merge(
                settingEvents(),
                wakes.map { Event.Wake },
                serviceFailed.map { Event.ServiceFailed },
                serviceStopped.map { Event.ServiceStopped },
            ).collect { event ->
                when (event) {
                    is Event.Setting -> {
                        wanted = event.on
                        if (wanted) attemptStart() else switchOff()
                    }
                    Event.Wake -> if (wanted && mutableState.value != MonitoringServiceState.RUNNING) attemptStart()
                    Event.ServiceFailed -> if (wanted) mutableState.value = MonitoringServiceState.REFUSED
                    Event.ServiceStopped ->
                        if (wanted && mutableState.value == MonitoringServiceState.RUNNING) {
                            mutableState.value = MonitoringServiceState.STOPPED
                        }
                }
            }
        }
    }

    private fun settingEvents(): Flow<Event> {
        var last: Boolean? = null
        return monitoringOn
            .onEach { last = it }
            .catch { error ->
                if (error is CancellationException) throw error
                emit(last ?: DEFAULT_ON)
            }
            .distinctUntilChanged()
            .map { Event.Setting(it) }
    }

    private fun attemptStart() {
        val outcome = try {
            port.start()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            StartOutcome.REFUSED
        }
        mutableState.value = when (outcome) {
            StartOutcome.STARTED -> MonitoringServiceState.RUNNING
            StartOutcome.REFUSED -> MonitoringServiceState.REFUSED
        }
    }

    private fun switchOff() {
        try {
            port.stop()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // The port never throws. A stop that fails still leaves monitoring switched off.
        }
        mutableState.value = MonitoringServiceState.OFF
    }

    private companion object {
        /** The default of the monitoring setting. */
        const val DEFAULT_ON = true
    }
}
