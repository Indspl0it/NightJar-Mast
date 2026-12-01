package dev.nightjar.mast.app.wiring.alerts

import android.annotation.SuppressLint
import android.app.Notification
import android.app.PendingIntent
import android.content.Context
import dev.nightjar.mast.R
import dev.nightjar.mast.alerts.channel.AlertChannelId
import dev.nightjar.mast.alerts.route.RouteBackstack
import dev.nightjar.mast.alerts.route.RouteIntents
import dev.nightjar.mast.alerts.system.NoticeSink
import dev.nightjar.mast.alerts.system.SelfAlertGate
import dev.nightjar.mast.alerts.system.SelfAlertKind
import dev.nightjar.mast.alerts.system.SystemNotice
import dev.nightjar.mast.core.api.nav.Route
import dev.nightjar.mast.enforcement.runtime.ChangeNotice
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Shows the notice "<change> failed" for each failed protective change of the enforcement
 * runtime. Without this, a change that failed left no trace for the user.
 *
 * The notice itself is a [SystemNotice.ChangeFailed]: one per feature and SIM, on the silent
 * protection channel, the tap and the "Open Protect" button open Protect. It offers no retry and no
 * undo, and NightJar writes nothing back.
 *
 * @param notices The failed changes, as the runtime reports them.
 * @param post Shows one notice. A post that throws is counted in [failedPosts] and the next notice
 *   still shows.
 */
internal class ChangeFailedNotices(
    private val notices: Flow<ChangeNotice>,
    private val post: (ChangeNotice) -> Unit,
) {
    private val started = AtomicBoolean(false)
    private val failures = AtomicLong(0L)

    /** Posts that threw. */
    val failedPosts: Long get() = failures.get()

    /** Starts in [scope]. A second call does nothing and returns null. */
    fun start(scope: CoroutineScope): Job? {
        if (!started.compareAndSet(false, true)) return null
        return scope.launch {
            notices.collect { notice ->
                try {
                    post(notice)
                } catch (e: CancellationException) {
                    throw e
                } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
                    failures.incrementAndGet()
                }
            }
        }
    }

    companion object {
        /** The log tag. */
        const val TAG: String = "NightJarChangeNotice"

        /** The feature ID of a notice whose feature ID the system notices refuse. */
        const val UNKNOWN_FEATURE: String = "unknown"

        /**
         * The system notice of [notice]: its feature and its SIM. A feature ID that is not a plain
         * lower-case ID maps to [UNKNOWN_FEATURE], so the notice still shows with the general words.
         */
        fun noticeOf(notice: ChangeNotice): SystemNotice.ChangeFailed = try {
            SystemNotice.ChangeFailed(notice.featureId, setOf(notice.sim))
        } catch (e: IllegalArgumentException) {
            SystemNotice.ChangeFailed(UNKNOWN_FEATURE, setOf(notice.sim))
        }
    }
}

/**
 * Shows one quiet notice for each change that ran without a saved old value ("old value not
 * saved"). The change itself was made: this tells the user that Restore everything cannot put that
 * setting back.
 *
 * @param events One name for each such change ([dev.nightjar.mast.enforcement.snapshot.UnsavedPriors.events]).
 * @param post Shows the notice. A post that throws is counted in [failedPosts].
 */
internal class UnsavedPriorNotices(
    private val events: Flow<String>,
    private val post: (String) -> Unit,
) {
    private val started = AtomicBoolean(false)
    private val failures = AtomicLong(0L)

    /** Posts that threw. */
    val failedPosts: Long get() = failures.get()

    /** Starts in [scope]. A second call does nothing and returns null. */
    fun start(scope: CoroutineScope): Job? {
        if (!started.compareAndSet(false, true)) return null
        return scope.launch {
            events.collect { what ->
                try {
                    post(what)
                } catch (e: CancellationException) {
                    throw e
                } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
                    failures.incrementAndGet()
                }
            }
        }
    }
}

/** Builds and posts the notification "old setting not saved". One notification replaces the last. */
internal class UnsavedPriorNotifier(
    private val context: Context,
    private val sink: NoticeSink,
    private val smallIcon: Int,
    private val gate: SelfAlertGate = SelfAlertGate.ALLOW_ALL,
) {
    init {
        require(smallIcon != 0) { "The unsaved notice needs a small icon resource." }
    }

    /** Posts the notification. Does nothing when the channel is blocked. */
    fun post(what: String) {
        if (!gate.allows(SelfAlertKind.PROTECTION_CHANGES) || !sink.canPost(CHANNEL)) return
        sink.notify(TAG, NOTIFICATION_ID, build(what))
    }

    /** Builds the notification without posting it. */
    fun build(what: String): Notification {
        val name = featureName(context, what)
        val text = if (name == null) {
            context.getString(R.string.change_unsaved_text)
        } else {
            context.getString(R.string.change_unsaved_text_feature, name)
        }
        val tap = PendingIntent.getActivity(
            context,
            REQUEST_CODE,
            RouteIntents.open(context, Route.Protect, RouteBackstack.NONE),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return Notification.Builder(context, CHANNEL)
            .setSmallIcon(smallIcon)
            .setLocalOnly(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setAutoCancel(true)
            .setContentIntent(tap)
            .setContentTitle(context.getString(R.string.change_unsaved_title))
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .build()
    }

    companion object {
        const val TAG: String = "nj_change_unsaved"

        /** The channel: silent, for protective actions. */
        const val CHANNEL: String = AlertChannelId.PROTECTION

        private const val NOTIFICATION_ID: Int = 1
        private const val REQUEST_CODE: Int = -1_000_002

        /**
         * The name of the feature (`feature_<id>_title`), or null when the feature has no name. The
         * notice then says it in general words.
         */
        @SuppressLint("DiscouragedApi")
        fun featureName(context: Context, featureId: String): String? {
            val id = context.resources.getIdentifier("feature_${featureId}_title", "string", context.packageName)
            return if (id == 0) null else context.getString(id)
        }
    }
}
