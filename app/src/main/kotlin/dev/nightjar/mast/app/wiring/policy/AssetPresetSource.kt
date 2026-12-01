package dev.nightjar.mast.app.wiring.policy

import dev.nightjar.mast.policy.merge.PresetSource
import dev.nightjar.mast.policy.model.PresetParser
import dev.nightjar.mast.policy.model.PresetSet
import dev.nightjar.mast.policy.model.PresetSetResult

/**
 * The bundled presets (`assets/presets/<level>.json`). They are read once, at the first call.
 * A file that is missing or not valid gives no presets: the policy then commits nothing and never
 * guesses a value. [lastError] says why.
 *
 * @param read Gives the text of one asset path, or null when it cannot be read.
 */
class AssetPresetSource(private val read: (String) -> String?) : PresetSource {
    private val loaded: PresetSetResult by lazy(LazyThreadSafetyMode.SYNCHRONIZED) { load() }

    /** Why no presets are available, or null when they loaded. */
    val lastError: String? get() = (loaded as? PresetSetResult.Invalid)?.reason

    override fun presets(): PresetSet? = (loaded as? PresetSetResult.Ok)?.presets

    private fun load(): PresetSetResult {
        val texts = LEVELS.map { level ->
            val text = try {
                read("$FOLDER/$level.json")
            } catch (_: Exception) {
                null
            }
            text ?: return PresetSetResult.Invalid("$level: the file cannot be read")
        }
        return PresetParser.parseSet(texts[0], texts[1], texts[2])
    }

    companion object {
        const val FOLDER: String = "presets"
        private val LEVELS = listOf("watch", "guard", "lockdown")
    }
}
