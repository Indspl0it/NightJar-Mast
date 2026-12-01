package dev.nightjar.mast.quality.tests.smoke

import android.os.Bundle
import androidx.test.platform.app.InstrumentationRegistry

/**
 * The settings of one smoke run, from instrumentation arguments. The host runner
 * (`quality/host/smoke/run_smoke.py`) sets them.
 *
 * The test APK cannot read the app's resources (package visibility), so the host passes the
 * screen texts that the checks look for, in the device language, as `nightjarText.<key>`
 * arguments ([TEXT_KEYS]). The host reads them from the app's string files.
 */
internal class SmokeArgs private constructor(
    /** The tier that the probe must assign on this device, for example `T2`. Null when not given. */
    val expectedTier: String?,
    /** How long the no-crash check watches the app and the bridge. */
    val soakMinutes: Int,
    /** How long after the app start the first event batch may take. */
    val eventWaitSeconds: Int,
    /** Screen texts by string key. Every key of [TEXT_KEYS] is present and not blank. */
    val texts: Map<String, String>,
) {
    fun text(key: String): String = requireNotNull(texts[key]) { "No text for $key" }

    companion object {
        const val ARG_EXPECTED_TIER: String = "nightjarExpectedTier"
        const val ARG_SOAK_MINUTES: String = "nightjarSoakMinutes"
        const val ARG_EVENT_WAIT_SECONDS: String = "nightjarEventWaitSeconds"
        const val ARG_TEXT_PREFIX: String = "nightjarText."

        const val DEFAULT_SOAK_MINUTES: Int = 10
        const val DEFAULT_EVENT_WAIT_SECONDS: Int = 30
        private const val MAX_SOAK_MINUTES = 120
        private const val MAX_EVENT_WAIT_SECONDS = 600
        private val TIER_PATTERN = Regex("T[1-5]")

        /** The app string keys whose texts the checks look for. */
        val TEXT_KEYS: List<String> = listOf(
            "app_lock_title",
            "welcome_headline",
            "status_checks_title",
            "protect_title",
            "health_title",
            "health_settings",
            "health_headline_healthy",
            "health_headline_degraded",
            "health_headline_starting",
            "health_headline_not_watching",
            "health_headline_not_available",
            "health_headline_unknown",
            "health_state_live",
            "health_modem_data_live",
            "health_restore",
            "lockdown_keeps_emergency",
            "settings_notifications",
            "notifications_info_sub",
        )

        fun load(): SmokeArgs = parse(InstrumentationRegistry.getArguments())

        /** Parses and checks the arguments. Fails with the argument name on a bad value. */
        fun parse(args: Bundle): SmokeArgs {
            val tier = args.getString(ARG_EXPECTED_TIER)?.trim()?.takeIf { it.isNotEmpty() }?.uppercase()
            require(tier == null || TIER_PATTERN.matches(tier)) { "$ARG_EXPECTED_TIER must be T1 to T5, not $tier" }
            val texts = TEXT_KEYS.associateWith { key ->
                val value = args.getString(ARG_TEXT_PREFIX + key)?.trim().orEmpty()
                require(value.isNotEmpty()) {
                    "The argument $ARG_TEXT_PREFIX$key is missing. Run the suite through quality/host/smoke/run_smoke.py."
                }
                value
            }
            return SmokeArgs(
                expectedTier = tier,
                soakMinutes = number(args, ARG_SOAK_MINUTES, DEFAULT_SOAK_MINUTES, 1..MAX_SOAK_MINUTES),
                eventWaitSeconds = number(args, ARG_EVENT_WAIT_SECONDS, DEFAULT_EVENT_WAIT_SECONDS, 1..MAX_EVENT_WAIT_SECONDS),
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
