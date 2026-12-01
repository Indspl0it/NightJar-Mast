package dev.nightjar.mast.ui.protect.shield

/**
 * Tells the shield sheet that a SIM may have no way to place a voice call: VoLTE is off and 2G is
 * blocked. The app binds it; until then the sheet shows no warning.
 */
fun interface ShieldVoicePath {
    /**
     * True when the sheet of [featureId] for the SIM [simIndex] (null for the whole phone) must warn
     * that calls may not work. It never throws, except for cancellation.
     */
    suspend fun noVoicePath(featureId: String, simIndex: Int?): Boolean
}
