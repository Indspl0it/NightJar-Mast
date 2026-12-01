package dev.nightjar.mast.alerts.post

import androidx.annotation.DrawableRes
import dev.nightjar.mast.alerts.R
import dev.nightjar.mast.core.api.model.detection.Verdict

/**
 * The monochrome status bar shape of an alert. The shape tells the verdict, so colour never
 * carries the meaning alone. The system tints the icon, so each drawable is one colour.
 */
enum class VerdictShape(@DrawableRes val drawable: Int) {
    /** The 12 point burst of Threat. */
    BURST(R.drawable.ic_verdict_likely),

    /** The rounded triangle of Suspicious. */
    TRIANGLE(R.drawable.ic_verdict_worth),

    /** The circle with a tick of Back to normal. */
    CIRCLE(R.drawable.ic_verdict_normal),

    /** The plain shield of an info alert, which is not a threat verdict. */
    SHIELD(R.drawable.nj_alert_small_icon),
    ;

    companion object {
        /** The shape of [verdict]. Null means back to normal. */
        fun of(verdict: Verdict?): VerdictShape = when (verdict) {
            Verdict.LIKELY_ATTACK -> BURST
            Verdict.WORTH_A_LOOK -> TRIANGLE
            Verdict.INFO -> SHIELD
            null -> CIRCLE
        }
    }
}
