package dev.nightjar.mast.dal.registry.probe.checks

import dev.nightjar.mast.dal.api.model.CommandOutcome
import dev.nightjar.mast.dal.api.model.MaskSet
import dev.nightjar.mast.dal.api.provider.ModemCommand
import dev.nightjar.mast.dal.api.provider.ModemCommandChannel
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.takeWhile
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * The result of one over-the-air log mode check.
 *
 * @property mode The mode.
 * @property evidence A short technical text. It never contains an identifier.
 * @property framesSeen The frames that the check read, at most [OtaLogModeCheck.MAX_FRAMES].
 * @property plaintextFrames The plain radio or network message frames.
 * @property encryptedFrames The encrypted containers that hold a radio or network message.
 * @property masksRestored True when the log mask restore succeeded, false when it failed, null
 *   when no restore was needed because no mask was applied.
 */
data class OtaLogResult(
    val mode: OtaLogMode,
    val evidence: String,
    val framesSeen: Int = 0,
    val plaintextFrames: Int = 0,
    val encryptedFrames: Int = 0,
    val masksRestored: Boolean? = null,
)

/**
 * Finds out whether the modem log shows radio and network messages in plain text.
 *
 * It applies the `standard` mask set, listens up to [listenWindow] and restores the masks, also on
 * cancellation and on errors. A plain LTE radio, LTE network or 5G radio message frame
 * ([PLAINTEXT_CODES]) gives [OtaLogMode.PLAINTEXT] at once. Only encrypted containers with radio
 * or network message codes ([RADIO_NETWORK_CODES]) give [OtaLogMode.ENCRYPTED]. Neither gives
 * [OtaLogMode.UNKNOWN], which consumers treat as encrypted and which [recheckUntilKnown] checks
 * again at the next trigger event.
 *
 * Only one check runs at a time, so two mask sets never mix. The check sends only the mask set
 * and the mask restore commands.
 */
internal class OtaLogModeCheck(
    private val channel: ModemCommandChannel,
    private val sources: ProbeSources,
    val listenWindow: Duration = DEFAULT_LISTEN_WINDOW,
    val commandTimeout: Duration = DEFAULT_COMMAND_TIMEOUT,
) {
    private val mutex = Mutex()

    init {
        require(listenWindow.isPositive() && listenWindow.isFinite()) { "listenWindow must be positive: $listenWindow" }
        require(commandTimeout.isPositive() && commandTimeout.isFinite()) {
            "commandTimeout must be positive: $commandTimeout"
        }
    }

    /** The longest time one [run] can take: mask set, listen window and mask restore. */
    val maxDuration: Duration
        get() = commandTimeout + listenWindow + commandTimeout

    /** Runs one check and sends its commands through [probeChannel]. */
    suspend fun run(probeChannel: ProbeChannel = ProbeChannel(channel)): OtaLogResult = mutex.withLock {
        val applied = try {
            probeChannel.execute(ModemCommand.ApplyMaskSet(STANDARD_MASK_SET), commandTimeout)
        } catch (e: CancellationException) {
            // The caller was cancelled while the mask set was in flight. A part of the masks may
            // be applied, so restore them before the cancellation goes on.
            withContext(NonCancellable) { restore(probeChannel) }
            throw e
        }
        if (applied !is CommandOutcome.Success) {
            // A timeout or a failure can leave a part of the masks applied. Restore them then.
            // A refusal or an unsupported command applied nothing.
            val mayHaveApplied = applied is CommandOutcome.Timeout || applied is CommandOutcome.Failed
            val restored = if (mayHaveApplied) restore(probeChannel) else null
            return@withLock OtaLogResult(
                mode = OtaLogMode.UNKNOWN,
                evidence = Evidence.cleanOr(
                    "standard mask set ${describeOutcome(applied)}${restoreText(restored)}",
                    "standard mask set not applied",
                ),
                masksRestored = restored,
            )
        }
        val tally = FrameTally()
        try {
            listen(tally)
        } catch (e: Throwable) {
            // listen keeps ordinary errors, so this is a cancellation or a fatal error. The masks
            // are restored first, also when the caller is cancelled.
            withContext(NonCancellable) { restore(probeChannel) }
            throw e
        }
        val restored = withContext(NonCancellable) { restore(probeChannel) }
        tally.result(restored)
    }

    /**
     * Runs the check now, then once for each element of [triggers] (events that bring modem log
     * traffic, for example a cell change or a screen on), until it gives a known mode or
     * [maxAttempts] checks have run. There is no timer. [onAttempt] gets each result. Returns the
     * first known result, or the last unknown result. With no trigger, only the first check runs.
     */
    suspend fun recheckUntilKnown(
        triggers: Flow<Unit> = emptyFlow(),
        maxAttempts: Int = MAX_RECHECKS,
        onAttempt: (OtaLogResult) -> Unit = {},
    ): OtaLogResult {
        require(maxAttempts in 1..MAX_RECHECKS) { "maxAttempts must be from 1 to $MAX_RECHECKS: $maxAttempts" }
        var last = OtaLogResult(OtaLogMode.UNKNOWN, "no check ran")

        suspend fun attempt(): Boolean {
            last = run()
            onAttempt(last)
            return last.mode != OtaLogMode.UNKNOWN
        }

        if (attempt() || maxAttempts == 1) return last
        triggers.take(maxAttempts - 1).firstOrNull { attempt() }
        return last
    }

    private suspend fun listen(tally: FrameTally) {
        try {
            val finished = withTimeoutOrNull(listenWindow) {
                sources.otaLogFrames().takeWhile { tally.add(it) }.collect()
                true
            }
            if (finished == true && !tally.stoppedEarly) tally.note = "log stream ended before the window"
        } catch (e: TimeoutCancellationException) {
            currentCoroutineContext().ensureActive()
            tally.note = "log stream timed out"
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            tally.note = "log stream failed (${Evidence.errorName(e)})"
        }
    }

    private suspend fun restore(probeChannel: ProbeChannel): Boolean =
        probeChannel.execute(ModemCommand.RestoreMasks, commandTimeout) is CommandOutcome.Success

    private fun restoreText(restored: Boolean?): String = when (restored) {
        null -> ""
        true -> ", masks restored"
        false -> ", mask restore failed"
    }

    /** Counts frames for one check. Only the collecting coroutine touches it. */
    private inner class FrameTally {
        var framesSeen = 0
        var plaintext = 0
        var encrypted = 0
        var invalid = 0
        var stoppedEarly = false
        var note: String? = null

        /** Counts [frame]. Returns false when listening can stop. */
        fun add(frame: OtaLogFrame): Boolean {
            framesSeen = framesSeen.saturatingInc()
            if (frame.logCode !in 0..MAX_LOG_CODE) {
                invalid = invalid.saturatingInc()
            } else if (!frame.wrapped && frame.logCode in PLAINTEXT_CODES) {
                plaintext = plaintext.saturatingInc()
                stoppedEarly = true
                return false
            } else if (frame.wrapped && frame.logCode in RADIO_NETWORK_CODES) {
                encrypted = encrypted.saturatingInc()
            }
            if (framesSeen >= MAX_FRAMES) {
                stoppedEarly = true
                note = "frame budget of $MAX_FRAMES reached"
                return false
            }
            return true
        }

        fun result(restored: Boolean): OtaLogResult {
            val mode = when {
                plaintext > 0 -> OtaLogMode.PLAINTEXT
                encrypted > 0 -> OtaLogMode.ENCRYPTED
                else -> OtaLogMode.UNKNOWN
            }
            val parts = buildList {
                add("mode ${mode.key}")
                add("$framesSeen frames")
                add("$plaintext plain")
                add("$encrypted encrypted")
                if (invalid > 0) add("$invalid invalid")
                note?.let(::add)
                add(if (restored) "masks restored" else "mask restore failed")
            }
            return OtaLogResult(
                mode = mode,
                evidence = Evidence.cleanOr(parts.joinToString(", "), "mode ${mode.key}"),
                framesSeen = framesSeen,
                plaintextFrames = plaintext,
                encryptedFrames = encrypted,
                masksRestored = restored,
            )
        }
    }

    companion object {
        /** The mask set that the check applies. */
        val STANDARD_MASK_SET: MaskSet = MaskSet("standard")

        /** LTE radio messages, LTE network messages and 5G radio messages, in plain text. */
        val PLAINTEXT_CODES: Set<Int> = setOf(0xB0C0, 0xB0EC, 0xB821)

        /**
         * Radio and network message codes. An encrypted container with one of these codes counts
         * as evidence of encrypted logs: LTE radio, LTE session and mobility messages in both
         * directions, 5G radio, 5G mobility messages in both directions.
         */
        val RADIO_NETWORK_CODES: Set<Int> =
            setOf(0xB0C0, 0xB0E2, 0xB0E3, 0xB0EC, 0xB0ED, 0xB821, 0xB80A, 0xB80B)

        /** The largest log code. */
        const val MAX_LOG_CODE: Int = 0xFFFF

        /** The most frames that one check reads. */
        const val MAX_FRAMES: Int = 100_000

        /** The most background checks, whatever the interval. */
        const val MAX_RECHECKS: Int = 6

        val DEFAULT_LISTEN_WINDOW: Duration = 10.seconds
        val DEFAULT_COMMAND_TIMEOUT: Duration = 2.seconds
    }
}
