package dev.nightjar.mast.enforcement.readmodel

import dev.nightjar.mast.core.api.read.ChangeSource

/**
 * Who or what started a change, read from the trigger text of a journal record.
 *
 * @property source The kind of source.
 * @property detail A short name for the source that is fit for the user, such as a rule name or a
 *   place name. Null when the trigger text carries no such name. The detail never holds a code.
 */
data class ChangeAttribution(val source: ChangeSource, val detail: String? = null) {
    companion object {
        /** The longest detail that is kept, in characters. A longer name is cut. */
        const val MAX_DETAIL: Int = 60

        private const val USER = "user"
        private const val RESTORE_ALL = "restore_all"
        private const val RESEARCH = "research"
        private const val LEVEL = "level"
        private const val RULE = "rule"
        private const val PLACE = "place"
        private const val SCHEDULE = "schedule"
        private const val WIFI_CALLING = "wifi_calling"
        private const val INCIDENT = "incident"
        private const val ATTACK = "attack"
        private const val OVERLAY = "overlay"
        private const val RECONCILE = "reconcile"
        private const val SOURCE = "source"
        private const val OVERRIDE_SOURCE = "override"
        private const val OVERLAY_SOURCE = "overlay"
        private const val INCIDENT_OVERLAY_PREFIX = "incident:"
        private const val POLICY_TRIGGER_CAUSE = "trigger"

        /**
         * Reads [trigger], the trigger text of a journal record. The forms are:
         *
         * - `user`, `restore_all`, `research`: the user.
         * - `level` or `level:<name>`: the protection level.
         * - `rule:<name>`, `place:<name>`, `schedule`, `schedule:<name>`, `wifi_calling`: a rule.
         * - `incident`, `incident:<name>`, `attack`, `overlay:attack...`: an attack response.
         * - `overlay:<id>`: a rule, unless the ID starts with `attack`.
         * - `reconcile:<causes>`: the policy engine. A cause list with `trigger` means a policy
         *   trigger started or ended (a rule). Any other list means the standing level.
         *
         * Any other text, and blank text, reads as the protection level: the change was automatic
         * and no rule or attack is named. The function never throws.
         */
        fun of(trigger: String): ChangeAttribution {
            val text = trigger.trim()
            val head = text.substringBefore(':').lowercase()
            val tail = if (text.contains(':')) text.substringAfter(':') else null
            return when (head) {
                USER, RESTORE_ALL, RESEARCH -> ChangeAttribution(ChangeSource.YOU)
                LEVEL -> ChangeAttribution(ChangeSource.LEVEL, name(tail))
                RULE, PLACE, SCHEDULE -> ChangeAttribution(ChangeSource.RULE, name(tail))
                WIFI_CALLING -> ChangeAttribution(ChangeSource.RULE)
                INCIDENT, ATTACK -> ChangeAttribution(ChangeSource.ATTACK)
                OVERLAY -> overlay(tail)
                RECONCILE -> reconcile(tail)
                SOURCE -> source(tail)
                else -> ChangeAttribution(ChangeSource.LEVEL)
            }
        }

        /**
         * The exact form that the policy engine writes: `source:` and the source of the desired state
         * entry. `override` is the choice of the user for one shield. `overlay:incident:...` is an attack
         * response. Any other `overlay:<id>` is a rule, and its detail is the trigger key (for example
         * `place`), which the screen turns into words. `preset`, `lockdown`, `safety` and any other source
         * is the protection level.
         */
        private fun source(source: String?): ChangeAttribution {
            val text = source.orEmpty().trim()
            val head = text.substringBefore(':').lowercase()
            return when {
                head == OVERRIDE_SOURCE -> ChangeAttribution(ChangeSource.YOU)
                head == OVERLAY_SOURCE -> {
                    val id = text.substringAfter(':', "").trim()
                    if (id.startsWith(INCIDENT_OVERLAY_PREFIX, ignoreCase = true)) {
                        ChangeAttribution(ChangeSource.ATTACK)
                    } else {
                        ChangeAttribution(ChangeSource.RULE, name(id))
                    }
                }
                else -> ChangeAttribution(ChangeSource.LEVEL)
            }
        }

        private fun overlay(id: String?): ChangeAttribution =
            if (id != null && id.trim().startsWith(ATTACK, ignoreCase = true)) {
                ChangeAttribution(ChangeSource.ATTACK)
            } else {
                ChangeAttribution(ChangeSource.RULE)
            }

        private fun reconcile(causes: String?): ChangeAttribution {
            val list = causes.orEmpty().split('+').map { it.trim() }
            return if (POLICY_TRIGGER_CAUSE in list) {
                ChangeAttribution(ChangeSource.RULE)
            } else {
                ChangeAttribution(ChangeSource.LEVEL)
            }
        }

        /** A name that is fit to show: no control characters, trimmed, cut at [MAX_DETAIL], or null. */
        private fun name(raw: String?): String? {
            val clean = raw.orEmpty().filter { !it.isISOControl() }.trim()
            if (clean.isEmpty()) return null
            if (clean.length <= MAX_DETAIL) return clean
            // A cut must not split a surrogate pair.
            val end = if (clean[MAX_DETAIL - 1].isHighSurrogate()) MAX_DETAIL - 1 else MAX_DETAIL
            return clean.substring(0, end).trimEnd().ifEmpty { null }
        }
    }
}
