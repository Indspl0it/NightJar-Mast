package dev.nightjar.mast.quality.tests.threading

import android.os.Bundle
import androidx.test.platform.app.InstrumentationRegistry

/**
 * The settings of the threading and power device tests, from instrumentation arguments.
 *
 * The test APK cannot read the app's resources, so the host passes the screen texts that the tests
 * press, in the device language. A text that is not given makes the test that needs it fail with
 * the argument name: a missing answer never reads as a pass.
 */
internal class ThreadingArgs private constructor(
    /** How long the StrictMode run visits the screens. */
    val strictModeMinutes: Int,
    /** How long the screen-off probe keeps the screen off. */
    val screenOffMinutes: Int,
    /** Screen texts by key, only the keys the host gave. */
    private val texts: Map<String, String>,
) {
    /** The text of [key], or null when the host did not give it. */
    fun textOrNull(key: String): String? = texts[key]

    /** The text of [key]. Fails with the argument name when the host did not give it. */
    fun text(key: String): String = requireNotNull(texts[key]) {
        "The argument $ARG_TEXT_PREFIX$key is missing. The host runner must pass it."
    }

    companion object {
        const val ARG_STRICT_MODE_MINUTES: String = "nightjarStrictModeMinutes"
        const val ARG_SCREEN_OFF_MINUTES: String = "nightjarScreenOffMinutes"
        const val ARG_TEXT_PREFIX: String = "nightjarText."

        /** The text of the Settings row on the Health screen. */
        const val KEY_HEALTH_SETTINGS: String = "health_settings"

        /** The text of the monitoring switch on the Settings screen. */
        const val KEY_MONITORING_SWITCH: String = "settings_monitoring"

        /** The texts of the bottom bar tabs that no link opens. */
        val TAB_KEYS: List<String> = listOf("app_shell_tab_timeline", "app_shell_tab_map")

        const val DEFAULT_STRICT_MODE_MINUTES: Int = 10
        const val DEFAULT_SCREEN_OFF_MINUTES: Int = 60
        private const val MAX_STRICT_MODE_MINUTES = 120
        private const val MAX_SCREEN_OFF_MINUTES = 180
        private const val MAX_TEXT_LENGTH = 200

        private val TEXT_KEYS: List<String> = listOf(KEY_HEALTH_SETTINGS, KEY_MONITORING_SWITCH) + TAB_KEYS

        fun load(): ThreadingArgs = parse(InstrumentationRegistry.getArguments())

        /** Parses and checks the arguments. Fails with the argument name on a bad value. */
        fun parse(args: Bundle): ThreadingArgs {
            val texts = LinkedHashMap<String, String>()
            for (key in TEXT_KEYS) {
                val value = args.getString(ARG_TEXT_PREFIX + key)?.trim().orEmpty()
                if (value.isEmpty()) continue
                require(value.length <= MAX_TEXT_LENGTH) { "$ARG_TEXT_PREFIX$key is too long." }
                texts[key] = value
            }
            return ThreadingArgs(
                strictModeMinutes = number(
                    args,
                    ARG_STRICT_MODE_MINUTES,
                    DEFAULT_STRICT_MODE_MINUTES,
                    1..MAX_STRICT_MODE_MINUTES,
                ),
                screenOffMinutes = number(
                    args,
                    ARG_SCREEN_OFF_MINUTES,
                    DEFAULT_SCREEN_OFF_MINUTES,
                    1..MAX_SCREEN_OFF_MINUTES,
                ),
                texts = texts,
            )
        }

        private fun number(args: Bundle, name: String, default: Int, range: IntRange): Int {
            val raw = args.getString(name)?.trim()?.takeIf { it.isNotEmpty() } ?: return default
            val value = requireNotNull(raw.toIntOrNull()) { "$name must be a whole number, not $raw" }
            require(value in range) { "$name must be from ${range.first} to ${range.last}, not $value" }
            return value
        }
    }
}
