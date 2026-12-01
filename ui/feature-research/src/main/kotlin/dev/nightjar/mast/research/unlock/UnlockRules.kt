package dev.nightjar.mast.research.unlock

/** One condition for a research write, in the order the screen lists them. */
enum class UnlockCheck { RESEARCH_MODE }

/** Whether a condition holds. Only [MET] counts; [UNKNOWN] keeps writes closed. */
enum class CheckStatus { MET, NOT_MET, UNKNOWN }

/** Why a condition holds or not. The screen shows one sentence for each reason. */
enum class UnlockReason {
    RESEARCH_ON,
    RESEARCH_OFF,
    RESEARCH_UNKNOWN,
}

/** The result of one condition. */
data class CheckResult(val check: UnlockCheck, val status: CheckStatus, val reason: UnlockReason)

/**
 * The readings that the write conditions use. A null value means the source is missing or could
 * not be read.
 */
data class UnlockInputs(
    val researchMode: Boolean?,
)

/**
 * The write rules. Pure functions, so tests can check every case. A research write needs research
 * mode. Nothing else: no timer, no extra identity check and no
 * typed text.
 */
object UnlockRules {
    /** The result of each condition, in [UnlockCheck] order. */
    fun evaluate(inputs: UnlockInputs): List<CheckResult> = listOf(
        research(inputs.researchMode),
    )

    /** True when every result is met. An empty list never allows a write. */
    fun canWrite(results: List<CheckResult>): Boolean =
        results.size == UnlockCheck.entries.size && results.all { it.status == CheckStatus.MET }

    private fun research(on: Boolean?): CheckResult = when (on) {
        true -> CheckResult(UnlockCheck.RESEARCH_MODE, CheckStatus.MET, UnlockReason.RESEARCH_ON)
        false -> CheckResult(UnlockCheck.RESEARCH_MODE, CheckStatus.NOT_MET, UnlockReason.RESEARCH_OFF)
        null -> CheckResult(UnlockCheck.RESEARCH_MODE, CheckStatus.UNKNOWN, UnlockReason.RESEARCH_UNKNOWN)
    }
}
