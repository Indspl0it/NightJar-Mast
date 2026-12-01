package dev.nightjar.mast.core.api.security

import java.util.concurrent.atomic.AtomicLong

/**
 * The redacting logger. All app code logs through it. A lint rule rejects `android.util.Log`,
 * `println` and `print` in any other class.
 *
 * When [maskIdentifiers] is true (the default), every run of [MIN_RUN] or more ASCII digits in
 * the tag, the message and the throwable text gets [Masking.MASK_CHAR] in place of its middle
 * [MASKED_DIGITS] digits. That covers IMSI, IMEI, ICCID and phone numbers, also 10-digit numbers
 * without `+`. Runs longer than [MAX_SINGLE_MASK_RUN] get more masked groups, so no
 * [MIN_RUN]-digit stretch of the input stays visible. The app sets the flag from the setting
 * "Mask identifiers in logs". When the flag is false, local logs are not masked (for debugging).
 *
 * Log times are ISO-8601 text, so a timestamp is never a long digit run. Export redaction is a
 * separate step with its own default.
 *
 * The [sink] writes the finished line. The app installs a sink that writes to logcat. The default
 * sink writes to standard error, for JVM tests and tools. A sink that throws never crashes the
 * caller: the line is dropped and [droppedLines] counts it.
 *
 * All members are thread-safe.
 *
 * @since apiLevel 1
 */
public object NjLog {

    /** Log priorities, in the logcat order. */
    public enum class Level { VERBOSE, DEBUG, INFO, WARN, ERROR, ASSERT }

    /** Writes one finished, already redacted log line. */
    public fun interface Sink {
        /**
         * Writes [message] with [tag] at [level]. The message includes the throwable text, if
         * any. Implementations must not add identifiers of their own.
         */
        public fun write(level: Level, tag: String, message: String)
    }

    /** The shortest digit run that the logger masks. */
    public const val MIN_RUN: Int = 10

    /** The count of digits that one masked group hides. */
    public const val MASKED_DIGITS: Int = 5

    /** The longest run that gets one centred masked group. Longer runs get more groups. */
    public const val MAX_SINGLE_MASK_RUN: Int = 2 * (MIN_RUN - 1) + MASKED_DIGITS

    /** The default sink: standard error, one line per call. */
    public val STDERR_SINK: Sink = Sink { level, tag, message ->
        System.err.println("${level.name.first()}/$tag: $message")
    }

    /** True: mask digit runs before they reach the sink. Default true. */
    @Volatile
    public var maskIdentifiers: Boolean = true

    /** The destination of the log lines. */
    @Volatile
    public var sink: Sink = STDERR_SINK

    private val dropped = AtomicLong()

    /** The count of lines that the sink failed to write since the process started. */
    public val droppedLines: Long get() = dropped.get()

    public fun v(tag: String, message: String, throwable: Throwable? = null): Unit =
        log(Level.VERBOSE, tag, message, throwable)

    public fun d(tag: String, message: String, throwable: Throwable? = null): Unit =
        log(Level.DEBUG, tag, message, throwable)

    public fun i(tag: String, message: String, throwable: Throwable? = null): Unit =
        log(Level.INFO, tag, message, throwable)

    public fun w(tag: String, message: String, throwable: Throwable? = null): Unit =
        log(Level.WARN, tag, message, throwable)

    public fun e(tag: String, message: String, throwable: Throwable? = null): Unit =
        log(Level.ERROR, tag, message, throwable)

    /** Logs one line. It never throws. */
    public fun log(level: Level, tag: String, message: String, throwable: Throwable? = null) {
        val mask = maskIdentifiers
        val full = if (throwable == null) message else message + "\n" + throwableText(throwable)
        val outTag = if (mask) redact(tag) else tag
        val outMessage = if (mask) redact(full) else full
        try {
            sink.write(level, outTag, outMessage)
        } catch (e: Exception) {
            dropped.incrementAndGet()
        }
    }

    /**
     * Returns [text] with every run of [MIN_RUN] or more ASCII digits masked.
     *
     * A run of up to [MAX_SINGLE_MASK_RUN] digits gets one group of [MASKED_DIGITS] mask
     * characters in its middle, so each visible side has at most `MIN_RUN - 1` digits. A longer
     * run gets a masked group after every `MIN_RUN - 1` visible digits. The output never contains
     * [MIN_RUN] digits in a row. Text without such a run is returned unchanged.
     */
    public fun redact(text: String): String {
        var out: StringBuilder? = null
        var copied = 0
        var i = 0
        val n = text.length
        while (i < n) {
            if (!text[i].isAsciiDigit()) {
                i++
                continue
            }
            val start = i
            while (i < n && text[i].isAsciiDigit()) i++
            val runLength = i - start
            if (runLength < MIN_RUN) continue
            val builder = out ?: StringBuilder(n).also { out = it }
            builder.append(text, copied, start)
            appendMaskedRun(builder, text, start, runLength)
            copied = i
        }
        val result = out ?: return text
        result.append(text, copied, n)
        return result.toString()
    }

    private fun appendMaskedRun(out: StringBuilder, text: String, start: Int, length: Int) {
        if (length <= MAX_SINGLE_MASK_RUN) {
            val maskStart = (length - MASKED_DIGITS) / 2
            for (k in 0 until length) {
                val inMask = k >= maskStart && k < maskStart + MASKED_DIGITS
                out.append(if (inMask) Masking.MASK_CHAR else text[start + k])
            }
            return
        }
        val period = MIN_RUN - 1 + MASKED_DIGITS
        for (k in 0 until length) {
            val inMask = k % period >= MIN_RUN - 1
            out.append(if (inMask) Masking.MASK_CHAR else text[start + k])
        }
    }

    private fun throwableText(throwable: Throwable): String = try {
        throwable.stackTraceToString().trimEnd()
    } catch (e: Exception) {
        throwable.javaClass.name
    }

    private fun Char.isAsciiDigit(): Boolean = this in '0'..'9'
}
