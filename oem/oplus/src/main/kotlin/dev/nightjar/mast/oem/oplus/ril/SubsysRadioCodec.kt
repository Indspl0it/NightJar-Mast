package dev.nightjar.mast.oem.oplus.ril

import java.nio.ByteBuffer

/**
 * The status of one hook answer, as the app reads it from the hook link. The app maps the numeric
 * status of the hook link to this list, so the codec needs no hook type.
 */
enum class HookAnswerStatus {
    OK,
    UNSUPPORTED,
    INVALID,
    BUSY,
    NOT_REGISTERED,
    NOT_SENT,
    TOO_MANY_PENDING,
    FAILED,
    TIMEOUT,
    CONNECTION_LOST,

    /** A status that this list does not know. The call may have run. */
    UNKNOWN,
}

/**
 * The OPLUS codec of the subsys radio channel: the argument order of each `ISubsysRadio` method and
 * the reply of each hook answer. It holds no hook type and no app type. The app glue only sends the
 * bytes and maps the numeric hook status.
 */
object SubsysRadioCodec {
    /** The reason of a method that is not on the allow-list. */
    const val REASON_NOT_ALLOWED: String = "not_allow_listed"

    /** The reason of arguments that the hook cannot carry. */
    const val REASON_INVALID: String = "invalid_arguments"

    /** The reason of a phone where no hook runs in the subsystem process. */
    const val REASON_NO_HOOK: String = "no_subsys_hook"

    /**
     * The value of the bar time slot of `setBarCellOpt(rat, pci, arfcn, barTime)`. The proxy method
     * has the slot, but the firmware does not send it to the service: the radio HAL keeps its own
     * bar time. The value is 0 because it carries no meaning.
     */
    const val PROXY_BAR_TIME_SLOT_MS: Long = 0L

    /** The argument values of [args] in the order of the service method. */
    fun argumentsOf(args: SubsysRadioArgs): List<Long> = when (args) {
        is SubsysRadioArgs.BarCell ->
            listOf(args.netCode.toLong(), args.pci.toLong(), args.arfcn.toLong(), PROXY_BAR_TIME_SLOT_MS)
        is SubsysRadioArgs.ResetBarCell -> listOf(args.netCode.toLong(), args.arfcn.toLong(), args.pci.toLong())
        is SubsysRadioArgs.LockCell -> listOf(
            args.netCode.toLong(),
            args.arfcn.toLong(),
            args.pci.toLong(),
            args.scs.toLong(),
            args.band.toLong(),
            args.enableGsm1900.toLong(),
            args.lockMode.toLong(),
            if (args.enforce) 1L else 0L,
        )
        is SubsysRadioArgs.UnlockCell -> listOf(args.netCode.toLong())
        is SubsysRadioArgs.SceneMode -> listOf(args.sceneId.toLong(), args.mode.toLong())
        is SubsysRadioArgs.SceneState -> listOf(args.sceneId.toLong())
    }

    /**
     * The reply for a hook answer with [status] and the result bytes [result].
     *
     * - OK with a 4-byte result code: [SubsysRadioReply.Answered]. OK with 8 bytes (a read): the
     *   result code and the read value. Any other OK size is [SubsysRadioReply.Failed].
     * - Unsupported, invalid, busy, not registered, not sent, too many pending:
     *   [SubsysRadioReply.NotSent]. Nothing ran.
     * - Failed, timeout, connection lost or an unknown status: [SubsysRadioReply.Failed]. The call
     *   may have reached the modem.
     */
    fun replyOf(status: HookAnswerStatus, result: ByteArray): SubsysRadioReply = when (status) {
        HookAnswerStatus.OK -> when (result.size) {
            Int.SIZE_BYTES -> SubsysRadioReply.Answered(ByteBuffer.wrap(result).int)
            2 * Int.SIZE_BYTES -> ByteBuffer.wrap(result).let { SubsysRadioReply.Answered(it.int, it.int) }
            else -> SubsysRadioReply.Failed("bad_result")
        }
        HookAnswerStatus.UNSUPPORTED -> SubsysRadioReply.NotSent(reasonWord(result, "unsupported"))
        HookAnswerStatus.INVALID -> SubsysRadioReply.NotSent(reasonWord(result, "invalid"))
        HookAnswerStatus.BUSY -> SubsysRadioReply.NotSent("busy")
        HookAnswerStatus.NOT_REGISTERED -> SubsysRadioReply.NotSent("not_registered")
        HookAnswerStatus.NOT_SENT -> SubsysRadioReply.NotSent("not_sent")
        HookAnswerStatus.TOO_MANY_PENDING -> SubsysRadioReply.NotSent("too_many_pending")
        HookAnswerStatus.FAILED -> SubsysRadioReply.Failed(reasonWord(result, "failed"))
        HookAnswerStatus.TIMEOUT -> SubsysRadioReply.Failed("timeout")
        HookAnswerStatus.CONNECTION_LOST -> SubsysRadioReply.Failed("connection_lost")
        HookAnswerStatus.UNKNOWN -> SubsysRadioReply.Failed("unknown_status")
    }

    // The hook sends a short fixed word. Anything else is replaced, so no free text travels on.
    private fun reasonWord(result: ByteArray, fallback: String): String {
        val text = result.toString(Charsets.UTF_8)
        return if (REASON_WORD.matches(text)) text else fallback
    }

    private val REASON_WORD = Regex("[a-z_]{1,64}")
}
