package dev.nightjar.mast.app.wiring.hook

import dev.nightjar.mast.R
import dev.nightjar.mast.dal.api.provider.extra.HookDecision
import dev.nightjar.mast.dal.api.provider.extra.HookDecisionRequest
import dev.nightjar.mast.dal.api.provider.extra.HookPolicyKind
import nightjar.contract.v1.NormalizedEvent

/**
 * What a hook told the app about a held operation, from the generic event in the confirm request.
 * Every value is already masked by the hook. A value that is missing or not plain is null.
 */
data class HookPromptDetails(
    /** The eSIM operation: `download` or `switch`. */
    val operation: String? = null,
) {
    /** The one short value that the prompt shows, or null when the hook sent none. */
    fun subject(kind: HookPolicyKind): String? = when (kind) {
        HookPolicyKind.ESIM -> operation
    }

    companion object {
        /** The longest value that a prompt keeps. */
        const val MAX_VALUE_CHARS: Int = 40

        private val PLAIN = Regex("[A-Za-z0-9*#+._ -]{1,$MAX_VALUE_CHARS}")

        /** The details in [bytes] (an encoded [NormalizedEvent]). Bytes that do not decode give empty details. */
        fun parse(bytes: ByteArray): HookPromptDetails {
            if (bytes.isEmpty()) return HookPromptDetails()
            val fields = try {
                NormalizedEvent.ADAPTER.decode(bytes).generic_event?.fields.orEmpty()
            } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
                return HookPromptDetails()
            }
            fun plain(key: String): String? = fields[key]?.takeIf { PLAIN.matches(it) }
            return HookPromptDetails(
                operation = plain("operation"),
            )
        }
    }
}

/** One held operation that waits for the user. [request] is the contract request; the answer names its id. */
data class HookPrompt(
    val request: HookDecisionRequest,
    val details: HookPromptDetails,
) {
    /** The words of the prompt. */
    val wording: HookPromptWording get() = HookPromptWording.of(request.kind, details)
}

/** The resources of one prompt: title, the sentence about the operation and the value that fills it. */
data class HookPromptWording(val titleRes: Int, val bodyRes: Int, val subject: String?) {
    companion object {
        /** The words for a prompt of [kind] with [details]. */
        fun of(kind: HookPolicyKind, details: HookPromptDetails): HookPromptWording {
            val subject = details.subject(kind)
            return when (kind) {
                HookPolicyKind.ESIM -> HookPromptWording(
                    R.string.hook_prompt_esim_title,
                    when (details.operation) {
                        "download" -> R.string.hook_prompt_esim_download
                        "switch" -> R.string.hook_prompt_esim_switch
                        else -> R.string.hook_prompt_esim_other
                    },
                    subject,
                )
            }
        }
    }
}

/** Shows prompts to the user. The link calls it from the binder thread; an implementation must not block. */
interface HookPromptSink {
    /** Shows [prompt]. Answer through [HookHubLink.answer]. */
    fun show(prompt: HookPrompt)

    /** Removes the prompt [requestId], because it was answered or its time ran out. */
    fun dismiss(requestId: Long)
}

/**
 * The [HookPromptSink] that tells the user. Without a way to show the prompt (notifications are off
 * or the channel is blocked) the held operation is allowed at once: a hook that waits for an answer
 * that nobody can give only delays the phone.
 *
 * @param poster Shows and removes the system notification. Returns false when it cannot show it.
 * @param answer Sends the decision to the held operation.
 */
class HookPromptNotifier(
    private val poster: HookPromptPoster,
    private val answer: (requestId: Long, decision: HookDecision) -> Unit,
) : HookPromptSink {
    override fun show(prompt: HookPrompt) {
        val shown = try {
            poster.post(prompt)
        } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
            false
        }
        if (!shown) answer(prompt.request.requestId, HookDecision.ALLOW)
    }

    override fun dismiss(requestId: Long) {
        try {
            poster.cancel(requestId)
        } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
            // The notification stays until it times out by itself. Nothing else depends on it.
        }
    }
}

/** The system side of [HookPromptNotifier]. */
interface HookPromptPoster {
    /** Shows the prompt as a heads-up notification with Allow and Block. False when it cannot. */
    fun post(prompt: HookPrompt): Boolean

    /** Removes the notification of [requestId]. */
    fun cancel(requestId: Long)
}
