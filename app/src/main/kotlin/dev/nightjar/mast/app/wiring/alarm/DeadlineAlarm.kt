package dev.nightjar.mast.app.wiring.alarm

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import dagger.Module
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.Multibinds
import dev.nightjar.mast.app.wiring.receiver.launchReceiverWork
import dev.nightjar.mast.app.wiring.startup.AppStartScope
import dev.nightjar.mast.core.api.security.NjLog
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * One wake-up at a known wall-clock time. It wakes the phone from idle, so a Lockdown or an
 * overlay ends on time while the phone sleeps.
 *
 * The user of an alarm arms it when the next end time changes, and waits for [fired] to count
 * above the value that it noted before it armed the alarm, so a fire between the arm and the wait
 * is not lost. The system moves a wall-clock alarm with the phone clock, so a clock change needs
 * no extra code.
 */
interface DeadlineAlarm {
    /** Arms the alarm for [wallMs], wall-clock milliseconds, or removes it for null. A new call replaces the old one. */
    fun set(wallMs: Long?)

    /** The number of times the alarm fired. */
    val fired: StateFlow<Long>
}

/**
 * [DeadlineAlarm] on [AlarmManager]. The alarm sends an explicit broadcast to
 * [DeadlineAlarmReceiver], which the manifest declares and does not export. So the alarm also
 * reaches the app after Android ended its process: the broadcast starts the process, and the
 * receiver runs the [DeadlineAlarmHandler] of the alarm. While the process runs, the receiver also
 * counts the alarm in [fired]. The alarm is exact (and runs in idle) when the app may set exact
 * alarms; else it has a window of [INEXACT_WINDOW_MS].
 *
 * @param tag The name of the alarm. It is part of the broadcast action, so each alarm has its own.
 *   One instance per tag; a second instance with the same tag replaces the first in the count.
 */
class AndroidDeadlineAlarm(context: Context, private val tag: String) : DeadlineAlarm {
    private val appContext: Context = context.applicationContext ?: context
    private val manager: AlarmManager? = appContext.getSystemService(AlarmManager::class.java)
    private val count = MutableStateFlow(0L)
    private val action = actionOf(tag)
    private val pending: PendingIntent = PendingIntent.getBroadcast(
        appContext,
        0,
        Intent(action).setClass(appContext, DeadlineAlarmReceiver::class.java),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    init {
        live[action] = this
    }

    override val fired: StateFlow<Long> = count.asStateFlow()

    override fun set(wallMs: Long?) {
        val alarms = manager ?: return
        try {
            alarms.cancel(pending)
            if (wallMs == null) return
            if (alarms.canScheduleExactAlarms()) {
                alarms.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, wallMs, pending)
            } else {
                alarms.setWindow(AlarmManager.RTC_WAKEUP, wallMs, INEXACT_WINDOW_MS, pending)
            }
        } catch (e: SecurityException) {
            NjLog.w(tag, "The alarm cannot be set.", e)
        } catch (e: IllegalArgumentException) {
            NjLog.w(tag, "The alarm time is not valid.", e)
        }
    }

    companion object {
        private const val ACTION_PREFIX = "dev.nightjar.mast.alarm."

        /** The window of an alarm when exact alarms are not allowed. */
        const val INEXACT_WINDOW_MS: Long = 60_000L

        /** The alarms of this process, by broadcast action. Bounded by the number of tags. */
        private val live = ConcurrentHashMap<String, AndroidDeadlineAlarm>()

        /** The broadcast action of the alarm [tag]. */
        fun actionOf(tag: String): String = "$ACTION_PREFIX$tag"

        /** The tag of [action], or null when it is no alarm action. */
        fun tagOf(action: String?): String? =
            action?.takeIf { it.startsWith(ACTION_PREFIX) }?.removePrefix(ACTION_PREFIX)?.takeIf { it.isNotEmpty() }

        /** Counts one fire of the alarm with [action], when its instance lives in this process. */
        internal fun countFire(action: String) {
            live[action]?.count?.update { it + 1L }
        }
    }
}

/**
 * The work of one alarm when it fires, also in a process that the alarm broadcast just started.
 * The app adds one per alarm tag with `@IntoMap @StringKey(tag)`.
 */
fun interface DeadlineAlarmHandler {
    /** Runs the work of the alarm. It must end: the broadcast stays open until it returns. */
    suspend fun onAlarm()
}

/**
 * Receives the broadcast of each [AndroidDeadlineAlarm]. Not exported: only the app's own pending
 * intent reaches it. The broadcast starts the app process when Android ended it, so a timed
 * Lockdown ends on time and the wake-up is not lost.
 *
 * It counts the fire for a running alarm, then runs the handler of the tag in the app scope and
 * keeps the broadcast open ([goAsync]) until the handler ends, so Android does not freeze the
 * process half way.
 */
class DeadlineAlarmReceiver : BroadcastReceiver() {

    /** The dependencies of the receiver. */
    @EntryPoint
    @InstallIn(SingletonComponent::class)
    interface Dependencies {
        fun handlers(): Map<String, @JvmSuppressWildcards DeadlineAlarmHandler>

        @AppStartScope
        fun scope(): CoroutineScope
    }

    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        val tag = AndroidDeadlineAlarm.tagOf(action) ?: return
        AndroidDeadlineAlarm.countFire(action)
        val deps = EntryPointAccessors.fromApplication(context.applicationContext, Dependencies::class.java)
        val result = goAsync()
        runHandler(tag, deps.handlers(), deps.scope()) { result.finish() }
    }

    companion object {
        private const val TAG: String = "NjDeadlineAlarm"

        /**
         * Runs the handler of [tag] in [scope] and calls [finish] once when it ends, also when it
         * throws or the scope is cancelled. A tag with no handler finishes at once.
         */
        fun runHandler(tag: String, handlers: Map<String, DeadlineAlarmHandler>, scope: CoroutineScope, finish: () -> Unit) {
            val handler = handlers[tag]
            if (handler == null) {
                finish()
                return
            }
            // finish also runs when the scope was cancelled before the work started.
            launchReceiverWork(scope, TAG, "the alarm $tag", finish) { handler.onAlarm() }
        }
    }
}

/** Declares the alarm handler map, so it exists with no entry. */
@Module
@InstallIn(SingletonComponent::class)
interface DeadlineAlarmModule {
    @Multibinds
    fun handlers(): Map<String, DeadlineAlarmHandler>
}
