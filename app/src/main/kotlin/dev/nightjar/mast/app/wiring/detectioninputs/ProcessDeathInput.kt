package dev.nightjar.mast.app.wiring.detectioninputs

import dev.nightjar.mast.app.wiring.resume.ResumeSignal
import dev.nightjar.mast.bridge.launcher.BridgeLauncher
import dev.nightjar.mast.dal.api.capability.Availability
import dev.nightjar.mast.dal.api.capability.AvailabilityStatus
import dev.nightjar.mast.dal.api.capability.CapabilityId
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import nightjar.contract.v1.Confidence
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.ProcessCrash
import nightjar.contract.v1.Source

/**
 * Crashes, ANRs and deaths of the telephony processes, from the system event log.
 *
 * DropBox has an entry only for a crash. A kill (by root, by the system or by an OEM process
 * killer) of the phone process writes no DropBox entry, but the activity manager always writes
 * `am_proc_died` to the event log. So this input keeps one root `logcat -b events -v epoch -T <mark>`
 * running with the tags `am_crash`, `am_anr` and `am_proc_died`, and reads its output line by line.
 * No root shell starts again while the stream runs. When the stream ends or does not start, it
 * starts again at the next resume event (app in the foreground, phone unlocked, bridge up), never
 * on a timer. A new stream starts at the time of the last line it saw, so no line is lost or sent
 * twice.
 *
 * - Only telephony processes give an event: the phone process (`com.android.phone`), an IMS
 *   service (a package name part that starts with `ims`). Other processes die all the time and
 *   are not sent.
 * - `am_crash` gives kind JAVA_EXCEPTION with the exception class, or NATIVE_SIGNAL with the signal
 *   text when the exception is "Native crash". `am_anr` gives kind ANR.
 * - `am_proc_died` gives kind UNSPECIFIED with [DIED] as the text: the process ended, the cause is
 *   not known. When a crash or an ANR of the same process ID came first, the death is not sent
 *   again.
 * - The first stream starts at the start time of this input, so old lines are not sent. Deaths
 *   while the app is not running are not seen.
 * - Events use the device slot (-1) and HIGH confidence: the activity manager writes these lines.
 *
 * Claim: available while a stream runs (its root shell printed [START_MARK]), not verified before
 * that and while no stream runs (no root, or the stream ended).
 */
internal object ProcessDeathInput {
    val CAPABILITY: CapabilityId = CapabilityId("obs.process.crash")

    /** The first line of the root script: it shows that the root shell runs. */
    const val START_MARK: String = "NJ_EVENT_LOG_STREAM"

    /** The most lines that one [read] call takes. */
    const val MAX_LINES: Int = 500

    /** The most process IDs kept to drop a death that follows a crash or an ANR. */
    const val MAX_REPORTED_PIDS: Int = 64

    /** The text of a process death without a known cause. */
    const val DIED: String = "process_died"

    private const val TAG_DIED = "am_proc_died"
    private const val TAG_CRASH = "am_crash"
    private const val TAG_ANR = "am_anr"
    private const val NATIVE_CRASH = "Native crash"
    private const val PHONE = "com.android.phone"
    private const val MAX_TEXT = 128
    private const val MS_PER_S = 1_000L
    private const val NANOS_PER_MS = 1_000_000L
    private const val SEQ_PER_MS = 1_000L
    private const val SEQ_OFFSET = 900L
    private const val DEVICE_SIM = -1

    // Field positions in the event log lines.
    private const val PID_FIELD = 1
    private const val NAME_FIELD = 2
    private const val EXCEPTION_FIELD = 4
    private const val MESSAGE_FIELD = 5
    private const val MIN_FIELDS = 3

    private val LINE = Regex(
        """^\s*(\d{1,12})\.(\d{3})\s+\d+\s+\d+\s+I\s+(am_proc_died|am_crash|am_anr)\s*:\s*\[(.*)]\s*$""",
    )
    private val PROCESS = Regex("""[A-Za-z0-9_.:]{1,128}""")

    /** What the last read showed, for the claim. */
    enum class Seen { NOTHING, READ, FAILED }

    fun availability(seen: Seen): Availability = when (seen) {
        Seen.READ -> probed(CAPABILITY, AvailabilityStatus.AVAILABLE)
        Seen.NOTHING, Seen.FAILED -> notVerified()
    }

    /** One parsed event log line. */
    data class LogLine(val wallMs: Long, val tag: String, val pid: Int, val name: String, val fields: List<String>)

    /**
     * The root script that streams the event log from wall time [markMs]. Only digits are added.
     * `exec` puts logcat in the place of the shell, so it ends at its next write after the stream
     * is closed.
     */
    fun script(markMs: Long): String {
        val mark = markMs.coerceAtLeast(0L)
        val seconds = mark / MS_PER_S
        val millis = (mark % MS_PER_S).toString().padStart(3, '0')
        return "echo $START_MARK\n" +
            "exec logcat -b events -v epoch -T $seconds.$millis -s $TAG_DIED:I $TAG_CRASH:I $TAG_ANR:I\n"
    }

    /** The line, or null when it is not one of the three tags or a field is not valid. */
    fun parse(line: String): LogLine? {
        val match = LINE.matchEntire(line) ?: return null
        val (seconds, millis, tag, body) = match.destructured
        val wall = seconds.toLongOrNull()?.takeIf { it <= Long.MAX_VALUE / MS_PER_S - 1 } ?: return null
        val fields = body.split(',').map { it.trim() }
        if (fields.size < MIN_FIELDS) return null
        val pid = fields[PID_FIELD].toIntOrNull()?.takeIf { it > 0 } ?: return null
        val name = fields[NAME_FIELD].takeIf { PROCESS.matches(it) } ?: return null
        return LogLine(wall * MS_PER_S + millis.toLong(), tag, pid, name, fields)
    }

    /** The telephony process of [name], or null when it is not one. */
    fun processOf(name: String): ProcessCrash.Process? {
        val base = name.substringBefore(':')
        return when {
            base == PHONE -> ProcessCrash.Process.PROCESS_PHONE
            base.split('.').drop(1).any { it.lowercase().startsWith("ims") } -> ProcessCrash.Process.PROCESS_IMS
            else -> null
        }
    }

    /** The crash body of [line], or null when the process is not a telephony process. */
    fun crashOf(line: LogLine): ProcessCrash? {
        val process = processOf(line.name) ?: return null
        val (kind, text) = when (line.tag) {
            TAG_CRASH -> {
                val exception = line.fields.getOrNull(EXCEPTION_FIELD).orEmpty()
                if (exception == NATIVE_CRASH) {
                    ProcessCrash.Kind.KIND_NATIVE_SIGNAL to line.fields.getOrNull(MESSAGE_FIELD).orEmpty()
                } else {
                    ProcessCrash.Kind.KIND_JAVA_EXCEPTION to exception
                }
            }
            TAG_ANR -> ProcessCrash.Kind.KIND_ANR to ""
            else -> ProcessCrash.Kind.KIND_UNSPECIFIED to DIED
        }
        return ProcessCrash(
            process = process,
            package_ = line.name.substringBefore(':'),
            pid = line.pid,
            kind = kind,
            signal_or_class = text.take(MAX_TEXT),
        )
    }

    /** The event for [crash] logged at [eventMs], seen at wall time [nowMs] and elapsed time [nowNs]. */
    fun event(crash: ProcessCrash, eventMs: Long, nowMs: Long, nowNs: Long, seq: Long): NormalizedEvent {
        val ageMs = (nowMs - eventMs).coerceIn(0L, (nowNs / NANOS_PER_MS).coerceAtLeast(0L))
        return NormalizedEvent(
            seq = seq,
            ts_elapsed_ns = (nowNs - ageMs * NANOS_PER_MS).coerceAtLeast(0L),
            sim = DEVICE_SIM,
            source = Source.SOURCE_APP,
            confidence = Confidence.CONFIDENCE_HIGH,
            backend = AppInputClaims.BACKEND,
            ts_wall_ms = eventMs,
            process_crash = crash,
        )
    }

    /**
     * The state between two polls: the time of the last line, the lines at that time (a new read
     * starts at that time again, so they come again), and the process IDs already reported.
     */
    data class Cursor(val markMs: Long, val atMark: Set<String>, val reported: List<Int>)

    /**
     * The crashes in the output [stdout] of one read after [cursor], with the next cursor. Lines
     * come in time order. A line at the mark time that the last read already had is skipped.
     */
    fun read(stdout: String, cursor: Cursor): Pair<List<Pair<ProcessCrash, Long>>, Cursor> {
        var mark = cursor.markMs
        var atMark = cursor.atMark.toMutableSet()
        val reported = ArrayDeque(cursor.reported)
        val crashes = mutableListOf<Pair<ProcessCrash, Long>>()
        for (raw in stdout.lineSequence().take(MAX_LINES)) {
            val line = parse(raw) ?: continue
            val key = raw.trim()
            if (line.wallMs < mark || (line.wallMs == mark && key in atMark)) continue
            if (line.wallMs > mark) {
                mark = line.wallMs
                atMark = mutableSetOf()
            }
            atMark += key
            val crash = crashOf(line) ?: continue
            if (line.tag == TAG_DIED && line.pid in reported) continue
            if (line.tag != TAG_DIED) {
                reported.addLast(line.pid)
                while (reported.size > MAX_REPORTED_PIDS) reported.removeFirst()
            }
            crashes += crash to line.wallMs
        }
        return crashes to Cursor(mark, atMark, reported.toList())
    }

    /**
     * Streams the event log through [shell] and emits an event for each new telephony crash or
     * death. The blocking reads run on [io]. [seen] receives the stream state for the claim.
     * A stream that ended or did not start is opened again at the next [resume] event.
     */
    fun events(
        shell: BridgeLauncher.RootStreamShell,
        io: CoroutineDispatcher,
        wallMs: () -> Long,
        elapsedNs: () -> Long,
        seen: (Seen) -> Unit,
        resume: ResumeSignal,
    ): Flow<NormalizedEvent> = channelFlow {
        var cursor = Cursor(wallMs(), emptySet(), emptyList())
        var lastSeq = 0L
        while (true) {
            val generation = resume.generation.value
            val stream = withContext(io) { safeOpen(shell, script(cursor.markMs)) }
            if (stream == null) {
                seen(Seen.FAILED)
                resume.awaitAfter(generation)
                continue
            }
            val reader = launch(io) {
                while (true) {
                    val raw = safeRead(stream) ?: break
                    if (raw.trim() == START_MARK) {
                        seen(Seen.READ)
                        continue
                    }
                    val (crashes, next) = read(raw, cursor)
                    cursor = next
                    for ((crash, atMs) in crashes) {
                        val now = wallMs()
                        val base = if (now > (Long.MAX_VALUE - SEQ_OFFSET) / SEQ_PER_MS) {
                            Long.MAX_VALUE
                        } else {
                            now * SEQ_PER_MS + SEQ_OFFSET
                        }
                        lastSeq = if (lastSeq == Long.MAX_VALUE) lastSeq else maxOf(lastSeq + 1, base)
                        send(event(crash, atMs, now, elapsedNs(), lastSeq))
                    }
                }
            }
            try {
                reader.join()
            } finally {
                // Also on cancel: closing ends the root process and unblocks the read.
                stream.close()
            }
            seen(Seen.FAILED)
            resume.awaitAfter(generation)
        }
    }

    /** The next line; a failure counts as the end of the stream. */
    private fun safeRead(stream: BridgeLauncher.RootStream): String? = try {
        stream.readLine()
    } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
        null
    }

    /** Opens the stream; a failure counts as a shell that did not start. */
    private fun safeOpen(shell: BridgeLauncher.RootStreamShell, script: String): BridgeLauncher.RootStream? = try {
        shell.open(script)
    } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
        null
    }
}
