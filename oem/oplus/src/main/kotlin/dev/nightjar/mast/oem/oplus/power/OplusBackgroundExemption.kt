package dev.nightjar.mast.oem.oplus.power

import dev.nightjar.mast.oem.oplus.ext.OplusExtension
import dev.nightjar.mast.oem.oplus.ext.OplusProfileItems

/**
 * Keeps the OPLUS app freezer (OFreezer, "Hans" in the system log) from freezing NightJar, through
 * the per-app battery setting that the OEM battery screen ("App battery usage") itself stores.
 *
 * The freezer freezes a background app about 30 s after it loses every "important" reason (GPS in
 * use, audio, a visible window), even with a foreground service and even when the app is on the
 * Android battery optimization allow-list. A frozen NightJar reads no bridge event and loses its
 * bridge session. The OEM battery app keeps one row per app in its provider
 * (`content://com.oplus.oguard.provider/app_info`, columns `optimize_value` and
 * `background_value`), and the freezer reads the background policy of each app from it.
 *
 * The values that mean "not optimized" and "background activity allowed" are OEM data, so they
 * come from the device profile (`oem.oplus.background_exemption`), never from this code. A profile
 * without them gives [NONE], and nothing is written.
 *
 * Only the row of the app's own package is read or changed. No row is added: when the battery app
 * has no row for the package yet, the script reports that and changes nothing.
 *
 * @property optimizeValue The `optimize_value` that means "not optimized".
 * @property backgroundValue The `background_value` that means "background activity allowed".
 */
class OplusBackgroundExemption(val optimizeValue: Int, val backgroundValue: Int) {
    init {
        require(optimizeValue >= 0) { "optimizeValue must be >= 0: $optimizeValue" }
        require(backgroundValue >= 0) { "backgroundValue must be >= 0: $backgroundValue" }
    }

    /**
     * The root script for [packageName]. It reads the row first and writes only when a value
     * differs, so it is safe at every app start. It prints one line `oplus_freezer=<result>`:
     * `kept` (the values were already set), `set` (written and read back), `failed` (written but
     * the read back differs) or `no_row` (the battery app has no row for the package).
     */
    fun script(packageName: String): String {
        require(PACKAGE_NAME.matches(packageName)) { "Not a valid package name" }
        val where = "--where \"pkg_name='$packageName'\""
        val query = "content query --uri $URI --projection optimize_value:background_value $where 2>/dev/null"
        val wanted = "optimize_value=$optimizeValue, background_value=$backgroundValue"
        return buildString {
            append("row=\$($query)\n")
            append("case \"\$row\" in\n")
            append("  *\"$wanted\"*) echo $RESULT_PREFIX$KEPT ;;\n")
            append("  *Row:*)\n")
            // The values from before the write, so the app can record them and put them back.
            append("    p=\$(echo \"\$row\" | sed -n '$SED_PRIOR' | head -n 1)\n")
            append("    [ -n \"\$p\" ] && echo $PRIOR_PREFIX\$p\n")
            append("    content update --uri $URI --bind optimize_value:i:$optimizeValue ")
            append("--bind background_value:i:$backgroundValue $where >/dev/null 2>&1\n")
            append("    case \"\$($query)\" in *\"$wanted\"*) echo $RESULT_PREFIX$SET ;; ")
            append("*) echo $RESULT_PREFIX$FAILED ;; esac ;;\n")
            append("  *) echo $RESULT_PREFIX$NO_ROW ;;\n")
            append("esac\n")
        }
    }

    /** The outcome of one run of [script]. */
    enum class Outcome { KEPT, SET, FAILED, NO_ROW, UNKNOWN }

    companion object {
        /** The OPLUS group of the device profile. */
        const val PROFILE_EXTENSION: String = OplusExtension.VENDOR

        /** The profile item with the two values. */
        const val PROFILE_ITEM: String = "background_exemption"

        /** The profile key of the "not optimized" value. */
        const val KEY_OPTIMIZE_VALUE: String = "oguard_optimize_value"

        /** The profile key of the "background activity allowed" value. */
        const val KEY_BACKGROUND_VALUE: String = "oguard_background_value"

        private const val URI = "content://com.oplus.oguard.provider/app_info"
        private const val RESULT_PREFIX = "oplus_freezer="
        private const val PRIOR_PREFIX = "oplus_freezer_prior="

        /** The result key of the values that the script found before it wrote. */
        const val PRIOR_KEY: String = "oplus_freezer_prior"

        /** The sed command that turns a row into `<optimize>_<background>`. */
        private const val SED_PRIOR =
            "s/.*optimize_value=\\([0-9]*\\), background_value=\\([0-9]*\\).*/\\1_\\2/p"
        private const val KEPT = "kept"
        private const val SET = "set"
        private const val FAILED = "failed"
        private const val NO_ROW = "no_row"
        private val PACKAGE_NAME = Regex("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+")

        /** The exemption of the profile whose OPLUS items are [items], or null. See [fromProfile]. */
        fun from(items: OplusProfileItems?): OplusBackgroundExemption? = items?.let { fromProfile(it.ids(PROFILE_ITEM)) }

        /**
         * Reads the `background_exemption` item of the profile. [ids] is the item name to number
         * map, or null when the profile has no such item. Both values must be present and fit an
         * Int, else the result is null and nothing is written.
         */
        fun fromProfile(ids: Map<String, Long>?): OplusBackgroundExemption? {
            if (ids == null) return null
            val optimize = ids[KEY_OPTIMIZE_VALUE]?.takeIf { it in 0L..Int.MAX_VALUE.toLong() } ?: return null
            val background = ids[KEY_BACKGROUND_VALUE]?.takeIf { it in 0L..Int.MAX_VALUE.toLong() } ?: return null
            return OplusBackgroundExemption(optimize.toInt(), background.toInt())
        }

        /**
         * The values that were in the row before [script] wrote: the `optimize_value` and the
         * `background_value`, from the result line `oplus_freezer_prior=<optimize>_<background>`.
         * Null when the script wrote nothing or the line is not in that form.
         */
        fun priorOf(results: Map<String, String>): Pair<Int, Int>? {
            val parts = results[PRIOR_KEY]?.split('_') ?: return null
            if (parts.size != 2) return null
            val optimize = parts[0].toIntOrNull()?.takeIf { it >= 0 } ?: return null
            val background = parts[1].toIntOrNull()?.takeIf { it >= 0 } ?: return null
            return optimize to background
        }

        /** The outcome in the output of [script], or [Outcome.UNKNOWN] when the line is missing. */
        fun outcomeOf(output: String): Outcome {
            val value = output.lineSequence().map { it.trim() }
                .firstOrNull { it.startsWith(RESULT_PREFIX) }?.removePrefix(RESULT_PREFIX)
            return when (value) {
                KEPT -> Outcome.KEPT
                SET -> Outcome.SET
                FAILED -> Outcome.FAILED
                NO_ROW -> Outcome.NO_ROW
                else -> Outcome.UNKNOWN
            }
        }
    }
}
