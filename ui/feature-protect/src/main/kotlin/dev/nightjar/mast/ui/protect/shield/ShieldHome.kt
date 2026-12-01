package dev.nightjar.mast.ui.protect.shield

import dev.nightjar.mast.core.api.feature.FeatureDescriptor
import dev.nightjar.mast.core.api.feature.ShieldGroup
import dev.nightjar.mast.core.api.nav.Route
import dev.nightjar.mast.ui.protect.rules.RulesSections
import dev.nightjar.mast.ui.protect.rules.attack.AIRPLANE_ON_ATTACK
import dev.nightjar.mast.ui.protect.rules.attack.LOCKDOWN_ON_ATTACK
import dev.nightjar.mast.ui.protect.rules.modem.writesPersistentModemValues
import dev.nightjar.mast.ui.protect.rules.wifi.VOWIFI_FEATURE

/**
 * The rules screen that is the one place to change a feature, when that place is not the shield
 * sheet. Every setting has one control. The sheet of such a feature shows the value and links to
 * this screen, so a feature never has two switches.
 *
 * - [ATTACK_RULES]: the reactions to a likely attack. They have choices that the sheet switch
 *   cannot show (an automatic reaction).
 * - [WIFI_RULES]: Wi-Fi calling has four choices, not an on-off switch.
 * - [MODEM_RULES]: a modem hardening feature that writes a value which stays in the modem files.
 *   Its change needs the modem backup first, and that screen runs the backup and shows why a
 *   change did not apply.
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
 * the home. [descriptor] is the descriptor of the feature, or null when none is bound.
 */
fun shieldHomeOf(featureId: String, descriptor: FeatureDescriptor?): ShieldHome? = when {
    featureId == LOCKDOWN_ON_ATTACK || featureId == AIRPLANE_ON_ATTACK -> ShieldHome.ATTACK_RULES
    featureId == VOWIFI_FEATURE -> ShieldHome.WIFI_RULES
    descriptor != null &&
        descriptor.shield.group == ShieldGroup.MODEM_HARDENING &&
        writesPersistentModemValues(descriptor) -> ShieldHome.MODEM_RULES
    else -> null
}
