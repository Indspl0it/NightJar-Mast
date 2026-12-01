package dev.nightjar.mast.app.wiring.hook

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import androidx.annotation.StringRes
import dev.nightjar.mast.R
import nightjar.contract.v1.NormalizedEvent

/** The hook that reported an operation. */
enum class HookOutcomeKind(val eventType: String) {
    /** An eSIM profile change. */
    ESIM("esim_operation"),
}

/** What happened to the operation. */
enum class HookOutcomeClass {
    /** NightJar stopped the operation. */
    STOPPED,

    /** NightJar tried to stop or to run the operation and could not finish it. */
    NOT_COMPLETED,

    /** The app could not be reached to ask the user, so the hook refused the operation. */
    REFUSED_UNREACHABLE,
}

/** One report of a hook that asks the app to tell the user. The words come from [HookOutcomeWording]. */
data class HookOutcomeNote(
    val kind: HookOutcomeKind,
    val outcome: HookOutcomeClass,
) {
    companion object {
        private const val FIELD_NOTIFY = "notify_user"
        private const val FIELD_OUTCOME = "outcome"

        /** The note of a hook outcome event with `notify_user` true. Anything else gives null. */
        fun of(event: NormalizedEvent): HookOutcomeNote? {
            val generic = event.generic_event ?: return null
            val kind = HookOutcomeKind.entries.firstOrNull { it.eventType == generic.type } ?: return null
            if (generic.fields[FIELD_NOTIFY] != "true") return null
            val outcome = generic.fields[FIELD_OUTCOME].orEmpty()
            return HookOutcomeNote(kind, classOf(outcome))
        }

        /** The class of the wire [outcome] of the hook. An outcome that is not known counts as not completed. */
        fun classOf(outcome: String): HookOutcomeClass = when {
            outcome == "refused_unreachable" -> HookOutcomeClass.REFUSED_UNREACHABLE
            outcome.endsWith("_not_run") || outcome.endsWith("_not_ended") || outcome.endsWith("_not_sent") ->
                HookOutcomeClass.NOT_COMPLETED
            outcome in STOPPED_OUTCOMES -> HookOutcomeClass.STOPPED
            else -> HookOutcomeClass.NOT_COMPLETED
        }

        private val STOPPED_OUTCOMES = setOf(
            "denied", "timed_out_dropped",
        )
    }
}

/** The title and text of a notice. */
data class HookOutcomeWording(@StringRes val titleRes: Int, @StringRes val bodyRes: Int) {
    companion object {
        /** The words for [note]. */
        fun of(note: HookOutcomeNote): HookOutcomeWording = when (note.kind) {
            HookOutcomeKind.ESIM -> when (note.outcome) {
                HookOutcomeClass.STOPPED -> HookOutcomeWording(R.string.hook_notice_esim_stopped_title, R.string.hook_notice_esim_stopped_body)
                HookOutcomeClass.REFUSED_UNREACHABLE ->
                    HookOutcomeWording(R.string.hook_notice_esim_refused_title, R.string.hook_notice_esim_refused_body)
                HookOutcomeClass.NOT_COMPLETED ->
                    HookOutcomeWording(R.string.hook_notice_esim_failed_title, R.string.hook_notice_esim_failed_body)
            }
        }
    }
}

/** Shows one outcome notice. */
fun interface HookOutcomePoster {
    /** Shows [note]. Returns false when it cannot show (notifications off). It never throws. */
    fun post(note: HookOutcomeNote): Boolean
}

/**
 * Tells the user what a hook did when the hook asks for it. The notice is calm: low importance,
 * no sound, no buttons. One notice stays for each kind and outcome class, so a repeat replaces the
 * last notice and never fills the shade. A tap opens the app.
 */
class AndroidHookOutcomePoster(
    private val context: Context,
    private val smallIcon: Int,
) : HookOutcomePoster {
    private val manager: NotificationManager = context.getSystemService(NotificationManager::class.java)

    init {
        require(smallIcon != 0) { "The outcome notice needs a small icon resource." }
        manager.createNotificationChannel(
            NotificationChannel(
                CHANNEL,
                context.getString(R.string.hook_notice_channel_name),
                NotificationManager.IMPORTANCE_LOW,
            ).apply { description = context.getString(R.string.hook_notice_channel_description) },
        )
    }

    override fun post(note: HookOutcomeNote): Boolean = try {
        if (!manager.areNotificationsEnabled()) {
            false
        } else if ((manager.getNotificationChannel(CHANNEL)?.importance ?: NotificationManager.IMPORTANCE_NONE) ==
            NotificationManager.IMPORTANCE_NONE
        ) {
            false
        } else {
            manager.notify(TAG, idOf(note), build(note))
            true
        }
    } catch (e: SecurityException) {
        false
    }

    private fun build(note: HookOutcomeNote): Notification {
        val wording = HookOutcomeWording.of(note)
        val text = context.getString(wording.bodyRes)
        val builder = Notification.Builder(context, CHANNEL)
            .setSmallIcon(smallIcon)
            .setLocalOnly(true)
            .setAutoCancel(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(true)
            .setCategory(Notification.CATEGORY_STATUS)
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .setPublicVersion(
                Notification.Builder(context, CHANNEL)
                    .setSmallIcon(smallIcon)
                    .setContentTitle(context.getString(R.string.hook_notice_public_title))
                    .build(),
            )
            .setContentTitle(context.getString(wording.titleRes))
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
        context.packageManager.getLaunchIntentForPackage(context.packageName)?.let { launch ->
            builder.setContentIntent(
                PendingIntent.getActivity(context, 0, launch, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT),
            )
        }
        return builder.build()
    }

    companion object {
        /** The channel of the outcome notices. */
        const val CHANNEL: String = "nj_hook_notice"

        /** The notification tag. */
        const val TAG: String = "nj.hook.notice"

        /** The notification ID: one for each kind and class. */
        fun idOf(note: HookOutcomeNote): Int = note.kind.ordinal * HookOutcomeClass.entries.size + note.outcome.ordinal
    }
}
