package dev.nightjar.mast.ui.surface.tile

import dev.nightjar.mast.core.api.model.detection.Verdict
import dev.nightjar.mast.core.api.model.policy.Level
import dev.nightjar.mast.core.api.nav.Route
import dev.nightjar.mast.core.api.read.MonitoringState
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

private const val REQUEST_CODE_STATUS = 1
private const val REQUEST_CODE_LOCKDOWN = 2

/** The request code of the tile pending intent for [route]. Each route has its own. */
internal fun tileRequestCode(route: Route): Int =
    if (route is Route.LockdownSheet) REQUEST_CODE_LOCKDOWN else REQUEST_CODE_STATUS

/** The tile icon. Each one has its own shape, so colour never carries the meaning. */
internal enum class TileIcon {
    CIRCLE,
    TRIANGLE,
    BURST,

    /** An open ring with a bar: the verdict is not known. */
    UNKNOWN,
}

/** The verdict word that TalkBack reads for the tile. */
internal enum class TileWord {
    ALL_CLEAR,
    INFO,
    WORTH_A_LOOK,
    LIKELY_ATTACK,

    /**
     * No incident, but a NightJar part that must run reports a fault. Shown as "Limited", never
     * as a fault and not as a clear result. Data that this phone does not show never gives this word.
     */
    LIMITED,

    /** The verdict is not known. */
    NOT_KNOWN,
}

/** The tile subtitle. */
internal sealed interface TileSubtitle {
    /** The app gave no state yet. */
    data object NotKnown : TileSubtitle

    data object MonitoringOff : TileSubtitle

    /** The level and the verdict word, for example "Detect · Secure". The level is null when not known. */
    data class LevelAndVerdict(val level: Level?, val word: TileWord) : TileSubtitle
}

/**
 * What the tile shows and what a tap opens, for one surface state.
 *
 * @property active true while monitoring is on. The tile is then in the active state.
 * @property tapRoute the route that a tap opens: the lockdown sheet, or Status when the app gives no state.
 */
internal data class TileModel(
    val active: Boolean,
    val icon: TileIcon,
    val word: TileWord,
    val subtitle: TileSubtitle,
    val tapRoute: Route,
) {
    companion object {
        /** The model when the app gives no state. It never reads as safe and a tap opens Status. */
        val UNKNOWN: TileModel = TileModel(
            active = false,
            icon = TileIcon.UNKNOWN,
            word = TileWord.NOT_KNOWN,
            subtitle = TileSubtitle.NotKnown,
            tapRoute = Route.Status,
        )

        /**
         * The model of [state], or [UNKNOWN] when [state] is null.
         *
         * The icon follows the Status verdict, with one rule of the Status screen on top: a circle
         * ("Secure") shows only while monitoring is on and live. Without live monitoring, no
         * incident is not a clear result, so the tile shows the open ring.
         */
        fun from(state: SurfaceProtection?): TileModel {
            if (state == null) return UNKNOWN
            val (icon, word) = iconAndWord(state)
            return TileModel(
                active = state.monitoring == true,
                icon = icon,
                word = word,
                subtitle = subtitleOf(state, word),
                tapRoute = Route.LockdownSheet(),
            )
        }

        /** The models of [states], each change once. An error in [states] gives [UNKNOWN] and ends the flow. */
        fun follow(states: Flow<SurfaceProtection>): Flow<TileModel> =
            states.map { from(it) }
                .catch { emit(UNKNOWN) }
                .distinctUntilChanged()

        private fun iconAndWord(state: SurfaceProtection): Pair<TileIcon, TileWord> = when (state.shape) {
            SurfaceShape.BURST -> TileIcon.BURST to TileWord.LIKELY_ATTACK
            SurfaceShape.TRIANGLE ->
                TileIcon.TRIANGLE to if (state.verdict == Verdict.INFO) TileWord.INFO else TileWord.WORTH_A_LOOK
            SurfaceShape.UNKNOWN -> TileIcon.UNKNOWN to TileWord.NOT_KNOWN
            SurfaceShape.CIRCLE -> when {
                state.monitoring == true && state.health == MonitoringState.LIVE -> TileIcon.CIRCLE to TileWord.ALL_CLEAR
                state.monitoring == true && state.health == MonitoringState.DEGRADED -> TileIcon.UNKNOWN to TileWord.LIMITED
                else -> TileIcon.UNKNOWN to TileWord.NOT_KNOWN
            }
        }

        private fun subtitleOf(state: SurfaceProtection, word: TileWord): TileSubtitle = when (state.subtitle) {
            SurfaceSubtitle.MONITORING_OFF -> TileSubtitle.MonitoringOff
            SurfaceSubtitle.LOCKDOWN_ON -> TileSubtitle.LevelAndVerdict(Level.LOCKDOWN, word)
            SurfaceSubtitle.LEVEL_AND_TIER -> TileSubtitle.LevelAndVerdict(state.level, word)
        }
    }
}
