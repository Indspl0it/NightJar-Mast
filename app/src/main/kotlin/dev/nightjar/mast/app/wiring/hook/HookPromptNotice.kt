package dev.nightjar.mast.app.wiring.hook

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import dev.nightjar.mast.R
import dev.nightjar.mast.app.wiring.receiver.runUntilDone
import dev.nightjar.mast.app.wiring.startup.AppStartScope
import dev.nightjar.mast.dal.api.provider.extra.HookDecision
import kotlinx.coroutines.CoroutineScope

/**
 * Shows each held operation as a heads-up notification with Allow and Block.
 *
 * - The channel has high importance, so the notification appears over the screen. It has no full
 *   screen intent: it never takes over the display or a call screen.
 * - The notification ends at the hook timeout by itself ([Notification.Builder.setTimeoutAfter]),
 *   and the link removes it when the prompt is answered.
 * - The buttons send an explicit broadcast to [HookPromptReceiver]. Only this app can reach it.
 * - A locked screen shows no detail (public version).
 */
class AndroidHookPromptPoster(
    private val context: Context,
    private val smallIcon: Int,
) : HookPromptPoster {
    private val manager: NotificationManager = context.getSystemService(NotificationManager::class.java)

    init {
        require(smallIcon != 0) { "The prompt notice needs a small icon resource." }
        manager.createNotificationChannel(
            NotificationChannel(
                CHANNEL,
                context.getString(R.string.hook_prompt_channel_name),
                NotificationManager.IMPORTANCE_HIGH,
            ).apply { description = context.getString(R.string.hook_prompt_channel_description) },
        )
    }

    override fun post(prompt: HookPrompt): Boolean {
        if (!manager.areNotificationsEnabled()) return false
        val channel = manager.getNotificationChannel(CHANNEL) ?: return false
        if (channel.importance == NotificationManager.IMPORTANCE_NONE) return false
        manager.notify(TAG, idOf(prompt.request.requestId), build(prompt))
        return true
    }

    override fun cancel(requestId: Long) = manager.cancel(TAG, idOf(requestId))

    private fun build(prompt: HookPrompt): Notification {
        val wording = prompt.wording
        val requestId = prompt.request.requestId
        val body = context.getString(wording.bodyRes, wording.subject.orEmpty())
        val text = body + " " + context.getString(R.string.hook_prompt_default_note)
        val allow = action(requestId, HookDecision.ALLOW, R.string.hook_prompt_allow)
        val block = action(requestId, HookDecision.BLOCK, R.string.hook_prompt_block)
        val publicVersion = Notification.Builder(context, CHANNEL)
            .setSmallIcon(smallIcon)
            .setContentTitle(context.getString(wording.titleRes))
            .setContentText(context.getString(R.string.hook_prompt_public_text))
            .build()
        val builder = Notification.Builder(context, CHANNEL)
            .setSmallIcon(smallIcon)
            .setLocalOnly(true)
            .setAutoCancel(false)
            .setOnlyAlertOnce(true)
            .setShowWhen(true)
            .setCategory(Notification.CATEGORY_STATUS)
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .setPublicVersion(publicVersion)
            .setTimeoutAfter(HookHubLink.CONFIRM_TIMEOUT_MS - HOOK_START_MARGIN_MS)
            .setContentTitle(context.getString(wording.titleRes))
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .addAction(allow)
            .addAction(block)
        context.packageManager.getLaunchIntentForPackage(context.packageName)?.let { launch ->
            builder.setContentIntent(
                PendingIntent.getActivity(context, 0, launch, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT),
            )
        }
        return builder.build()
    }

    private fun action(requestId: Long, decision: HookDecision, label: Int): Notification.Action {
        val intent = Intent(context, HookPromptReceiver::class.java)
            .setAction(HookPromptReceiver.ACTION_ANSWER)
            .putExtra(HookPromptReceiver.EXTRA_REQUEST_ID, requestId)
            .putExtra(HookPromptReceiver.EXTRA_DECISION, decision.name)
        val pending = PendingIntent.getBroadcast(
            context,
            codeOf(requestId, decision),
            intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return Notification.Action.Builder(null, context.getString(label), pending).build()
    }

    companion object {
        /** The channel of the held operations. The ID stays as it is: Android keeps the user's channel settings by it. */
        const val CHANNEL: String = "nj_hook_prompt"

        /** The notification tag. */
        const val TAG: String = "nj.hook.prompt"

        /** Negative request codes, apart from the replay and incident codes. Two codes per prompt. */
        private const val REQUEST_BASE: Int = -73_000_000

        internal fun idOf(requestId: Long): Int = (requestId % ID_RANGE).toInt()

        internal fun codeOf(requestId: Long, decision: HookDecision): Int =
            REQUEST_BASE - idOf(requestId) * 2 - if (decision == HookDecision.ALLOW) 0 else 1

        private const val ID_RANGE: Long = 1_000_000L
    }
}

/**
 * Receives the Allow and Block buttons of a prompt notice. It sends the answer to the held operation
 * in the app scope and removes the notice. It is not exported. A broadcast with another action, no
 * request ID or an unknown decision does nothing.
 */
class HookPromptReceiver : BroadcastReceiver() {

    /** The dependencies of the receiver. */
    @EntryPoint
    @InstallIn(SingletonComponent::class)
    interface Dependencies {
        fun hookHubLink(): HookHubLink

        @AppStartScope
        fun scope(): CoroutineScope
    }

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION_ANSWER) return
        val requestId = intent.getLongExtra(EXTRA_REQUEST_ID, 0L)
        if (requestId <= 0L) return
        val decision = HookDecision.entries.firstOrNull { it.name == intent.getStringExtra(EXTRA_DECISION) } ?: return
        val deps = EntryPointAccessors.fromApplication(context.applicationContext, Dependencies::class.java)
        val link = deps.hookHubLink()
        // The answer is a binder call to the hooked process, so it leaves the receiver thread. The
        // broadcast stays open until it ends, so Android does not freeze the process first.
        runUntilDone(deps.scope(), "NjHookPrompt", "the prompt answer") { link.answer(requestId, decision) }
    }

    companion object {
        /** The action of both buttons. */
        const val ACTION_ANSWER: String = "dev.nightjar.mast.action.ANSWER_HOOK_PROMPT"

        /** The request ID extra. */
        const val EXTRA_REQUEST_ID: String = "request_id"

        /** The decision extra: the name of a [HookDecision]. */
        const val EXTRA_DECISION: String = "decision"
    }
}

/** The hook counts its time-out from its own request, which is earlier than the app's prompt. The system ends the notification this much sooner. */
private const val HOOK_START_MARGIN_MS: Long = 5_000L
