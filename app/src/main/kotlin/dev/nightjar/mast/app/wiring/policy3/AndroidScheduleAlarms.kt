package dev.nightjar.mast.app.wiring.policy3

import android.app.AlarmManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Handler
import android.os.Looper
import dev.nightjar.mast.core.api.security.NjLog
import dev.nightjar.mast.policy.triggers.schedule.ScheduleAlarms
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.merge

/**
 * [ScheduleAlarms] from the platform.
 *
 * - [set] arms one alarm with a listener, so no broadcast receiver is exported. It is exact when
 *   the app may set exact alarms, else it has a window of [INEXACT_WINDOW_MS]. The schedule trigger
 *   runs no timer, so a late alarm delays a window by that much, and the trigger sets the alarm
 *   again at each wake-up.
 * - [wakeups] emits at the alarm and at each time, date or time zone change.
 */
class AndroidScheduleAlarms(private val context: Context) : ScheduleAlarms {
    private val manager: AlarmManager? = context.getSystemService(AlarmManager::class.java)
    private val handler = Handler(Looper.getMainLooper())
    private val alarmFired = MutableSharedFlow<Unit>(
        extraBufferCapacity = 1,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    private val listener = AlarmManager.OnAlarmListener { alarmFired.tryEmit(Unit) }

    override fun set(wallMs: Long?) {
        val alarms = manager ?: return
        try {
            alarms.cancel(listener)
            if (wallMs == null) return
            if (alarms.canScheduleExactAlarms()) {
                alarms.setExact(AlarmManager.RTC_WAKEUP, wallMs, TAG, listener, handler)
            } else {
                alarms.setWindow(AlarmManager.RTC_WAKEUP, wallMs, INEXACT_WINDOW_MS, TAG, listener, handler)
            }
        } catch (e: SecurityException) {
            NjLog.w(TAG, "The schedule alarm cannot be set; a window waits for the next time change.", e)
        } catch (e: IllegalArgumentException) {
            NjLog.w(TAG, "The schedule alarm time is not valid.", e)
        }
    }

    override val wakeups: Flow<Unit> = merge(alarmFired, clockChanges())

    private fun clockChanges(): Flow<Unit> = callbackFlow {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                trySend(Unit)
            }
        }
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_TIME_CHANGED)
            addAction(Intent.ACTION_DATE_CHANGED)
            addAction(Intent.ACTION_TIMEZONE_CHANGED)
        }
        context.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        awaitClose { context.unregisterReceiver(receiver) }
    }

    companion object {
        /** The window of an alarm when exact alarms are not allowed. */
        const val INEXACT_WINDOW_MS: Long = 60_000L

        private const val TAG = "NjScheduleAlarms"
    }
}
