package dev.nightjar.mast.quality.tests.smoke

import android.os.Bundle
import androidx.test.platform.app.InstrumentationRegistry

/** The checks of the device smoke suite, in run order. [wire] is the name in the report. */
enum class SmokeCheck(val wire: String) {
    APP_START("app_start"),
    BRIDGE_STARTED("bridge_started"),
    HELLO("hello"),
    FIRST_EVENT_BATCH("first_event_batch"),
    TIER("tier"),
    SCREENS("screens"),
    NO_CRASH("no_crash"),
    NO_WRITE("no_write"),
}

/** The result of one check. Only [PASS] counts as passed: a check that could not judge never reads as safe. */
enum class SmokeOutcome(val wire: String) {
    PASS("pass"),
    FAIL("fail"),
    NOT_JUDGED("not_judged"),
}

/** One check result. [detail] says what was seen, in plain words, without identifiers. */
data class SmokeResult(val check: SmokeCheck, val outcome: SmokeOutcome, val detail: String)

/**
 * Sends each result as an instrumentation status, so that `am instrument -r` prints it and the
 * host report writer can read it. One status per check, with the keys [KEY_CHECK],
 * [KEY_OUTCOME] and [KEY_DETAIL], and the status code [STATUS_CODE].
 */
internal object SmokeReporter {
    const val KEY_CHECK: String = "nj_smoke_check"
    const val KEY_OUTCOME: String = "nj_smoke_outcome"
    const val KEY_DETAIL: String = "nj_smoke_detail"

    /** A code that the test runner does not use for its own test status lines. */
    const val STATUS_CODE: Int = 100

    /** Longest detail text. A longer text is cut. */
    const val MAX_DETAIL_CHARS: Int = 300

    fun report(result: SmokeResult) {
        val bundle = Bundle().apply {
            putString(KEY_CHECK, result.check.wire)
            putString(KEY_OUTCOME, result.outcome.wire)
            putString(KEY_DETAIL, clean(result.detail))
        }
        InstrumentationRegistry.getInstrumentation().sendStatus(STATUS_CODE, bundle)
    }

    /** One line, no control characters, at most [MAX_DETAIL_CHARS] characters. */
    fun clean(text: String): String {
        val oneLine = text.map { if (it.isISOControl()) ' ' else it }.joinToString("").trim()
        return if (oneLine.length <= MAX_DETAIL_CHARS) oneLine else oneLine.take(MAX_DETAIL_CHARS - 3) + "..."
    }
}
