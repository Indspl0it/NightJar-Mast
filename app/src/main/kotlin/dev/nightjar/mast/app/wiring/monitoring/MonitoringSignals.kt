package dev.nightjar.mast.app.wiring.monitoring

import android.app.ForegroundServiceStartNotAllowedException
import android.content.Context
import android.content.Intent
import dev.nightjar.mast.core.api.security.NjLog
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow

/**
 * The events that other parts of the app send to [MonitoringServiceController].
 *
 * Each signal keeps at most one waiting value: two wakes before the controller reads are the same
 * wake. A signal that comes before the controller starts is lost, which is fine, because the
 * controller always tries once when it reads the monitoring setting.
 */
class MonitoringSignals {
    private val mutableWakes = MutableSharedFlow<Unit>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    private val mutableFailures = MutableSharedFlow<Unit>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    private val mutableStops = MutableSharedFlow<Unit>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    /** One value for each event that can change the outcome of a refused service start. */
    val wakes: Flow<Unit> = mutableWakes.asSharedFlow()

    /** One value when the service started but could not enter the foreground. */
    val serviceFailures: Flow<Unit> = mutableFailures.asSharedFlow()

    /** One value when the service ended while the process lives (its `onDestroy`). */
    val serviceStops: Flow<Unit> = mutableStops.asSharedFlow()

    /** The service ended (the app or the system stopped it). Never blocks. */
    fun serviceStopped() {
        mutableStops.tryEmit(Unit)
    }

    /** The app has an event after which a refused service start can work. Never blocks. */
    fun wake() {
        mutableWakes.tryEmit(Unit)
    }

    /** The service could not enter the foreground. Never blocks. */
    fun serviceFailed() {
        mutableFailures.tryEmit(Unit)
    }
}

/** The real calls on [MonitoringService]. */
class AndroidMonitoringForegroundPort(private val context: Context) : MonitoringForegroundPort {

    private fun intent() = Intent(context, MonitoringService::class.java)

    override fun start(): StartOutcome = try {
        context.startForegroundService(intent())
        StartOutcome.STARTED
    } catch (e: ForegroundServiceStartNotAllowedException) {
        // The app has no right to start a foreground service from the background now.
        NjLog.w(TAG, "The system did not allow the monitoring service to start from the background.")
        StartOutcome.REFUSED
    } catch (e: SecurityException) {
        NjLog.w(TAG, "The system refused the monitoring service: a permission is missing.")
        StartOutcome.REFUSED
    } catch (e: IllegalStateException) {
        // For example "app is in background" on a path that has no exemption.
        NjLog.w(TAG, "The system refused the monitoring service start.")
        StartOutcome.REFUSED
    }

    override fun stop() {
        try {
            context.stopService(intent())
        } catch (e: RuntimeException) {
            NjLog.w(TAG, "The monitoring service stop failed.")
        }
    }

    private companion object {
        const val TAG = "NightJarMonitoring"
    }
}
