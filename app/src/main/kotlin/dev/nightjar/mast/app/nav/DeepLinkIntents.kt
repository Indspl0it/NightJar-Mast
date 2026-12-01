package dev.nightjar.mast.app.nav

import dev.nightjar.mast.core.api.nav.DeepLinks
import dev.nightjar.mast.core.api.nav.Route

/**
 * Reads the route from an intent that opens the app.
 *
 * Any app can send a view intent with our scheme, so the link is untrusted. Only a view action
 * with a link no longer than [MAX_LINK_LENGTH] characters is parsed, and [DeepLinks.parse]
 * accepts only the links that the frozen route model defines. Everything else returns null, and
 * the app opens on its start destination.
 */
internal object DeepLinkIntents {
    /** The value of the platform view action. */
    const val ACTION_VIEW: String = "android.intent.action.VIEW"

    /** The longest link the shell parses. Every valid link is much shorter. */
    const val MAX_LINK_LENGTH: Int = 512

    fun routeFor(action: String?, link: String?): Route? {
        if (action != ACTION_VIEW) return null
        return parseLink(link)
    }

    /**
     * The saved form of a deep link that the shell has not opened yet: its link, or null.
     *
     * A pending link waits while the app is locked. The activity saves it, so a rotation or
     * process death before the unlock keeps it. A route without a link (not possible for a route
     * that came from a link) saves as null.
     */
    fun savePending(route: Route?): String? = route?.let(DeepLinks::uriFor)

    /** Reads a saved pending link with the same checks as a new link. Bad input gives null. */
    fun restorePending(saved: String?): Route? = parseLink(saved)

    private fun parseLink(link: String?): Route? {
        if (link.isNullOrEmpty() || link.length > MAX_LINK_LENGTH) return null
        return DeepLinks.parse(link)
    }
}
