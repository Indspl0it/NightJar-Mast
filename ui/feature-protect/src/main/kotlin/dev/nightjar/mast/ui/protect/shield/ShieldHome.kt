package dev.nightjar.mast.ui.protect.shield

import dev.nightjar.mast.core.api.nav.Route
import dev.nightjar.mast.ui.protect.rules.RulesSections
import dev.nightjar.mast.ui.protect.rules.attack.AIRPLANE_ON_ATTACK
import dev.nightjar.mast.ui.protect.rules.attack.LOCKDOWN_ON_ATTACK
import dev.nightjar.mast.ui.protect.rules.wifi.VOWIFI_FEATURE

/**
 * The rules screen that is the one place to change a feature, when that place is not the shield
 * sheet. Every setting has one control. The sheet of such a feature shows the value and links to
 * this screen, so a feature never has two switches.
 *
 * - [ATTACK_RULES]: the reactions to a likely attack. They have choices that the sheet switch
 *   cannot show (an automatic reaction).
 * - [WIFI_RULES]: Wi-Fi calling has four choices, not an on-off switch.
 * - [MODEM_RULES]: the modem rules screen. It lists the modem settings and opens their shield
 *   sheets. It has no switch of its own, so it is the home of no feature: a modem setting is
 *   changed in its shield sheet (Level default, On, Off), the same as every other shield. The
 *   screen still marks itself as the opener of a sheet ([ShieldOrigin]).
 *
 * @property section The section of [Route.Rules] that opens the screen.
 */
enum class ShieldHome(val section: String) {
    /** The attack rules. */
    ATTACK_RULES(RulesSections.ATTACK),

    /** The Wi-Fi rules. */
    WIFI_RULES(RulesSections.WIFI),

    /** The modem rules. */
    MODEM_RULES(Route.Rules.SECTION_MODEM),
}

/**
 * The home of the feature [featureId] when it is a rules screen, or null when the shield sheet is
 * the home. A modem setting that writes a value which stays in the modem files has its switch in
 * the sheet too: the backup stays optional, and the sheet offers the modem restart that such a
 * change can need.
 */
fun shieldHomeOf(featureId: String): ShieldHome? = when (featureId) {
    LOCKDOWN_ON_ATTACK, AIRPLANE_ON_ATTACK -> ShieldHome.ATTACK_RULES
    VOWIFI_FEATURE -> ShieldHome.WIFI_RULES
    else -> null
}
