package dev.nightjar.mast.app.deeplink

import android.content.Intent
import android.net.Uri
import dev.nightjar.mast.alerts.route.RouteIntents
import dev.nightjar.mast.core.api.nav.DeepLinks
import dev.nightjar.mast.core.api.nav.Route
import dev.nightjar.mast.core.api.nav.canonical

/**
 * One way into the app: a notification tap or action, the quick settings tile, the widget, or a
 * `nightjar-mast://` link. [DeepLinkRouter] turns it into a destination and a back stack.
 */
sealed interface DeepLinkEntry {
    /** A likely-attack or "back to normal" notification tap, or an incident link. */
    data class Incident(val incidentId: Long) : DeepLinkEntry

    /** The "Lock down" action of an incident notification. [sim] null means every SIM. */
    data class LockdownAction(val incidentId: Long, val sim: Int?) : DeepLinkEntry

    /** A tap on the quick settings tile. */
    data object TileTap : DeepLinkEntry

    /** A long press on the quick settings tile. */
    data object TileLongPress : DeepLinkEntry

    /** The widget. [sim] null opens Status, a SIM opens its Radio screen. */
    data class Widget(val sim: Int?) : DeepLinkEntry

    /** A tower link. */
    data class Tower(val cellKey: String) : DeepLinkEntry

    /** Any other route: a link to Status, Protect or Health, the lockdown sheet, or a route intent. */
    data class Link(val route: Route) : DeepLinkEntry
}

/**
 * Writes a [DeepLinkEntry] into an intent and reads it back.
 *
 * Entries come only from the app's own pending intents: they target [ALIAS], an activity alias
 * that is not exported, so no other app can start it. [fromIntent] reads an entry only from an
 * intent whose component is that alias. Every value is checked; a bad value gives null and the app
 * opens on its start destination.
 */
object DeepLinkEntries {
    /** The class name of the activity alias that receives the entries. */
    const val ALIAS: String = "dev.nightjar.mast.app.deeplink.EntryAlias"

    /** The action of an entry intent. */
    const val ACTION_ENTRY: String = "dev.nightjar.mast.action.ENTRY"

    /** The scheme of the entry data URI. It only makes each pending intent distinct. */
    const val ENTRY_SCHEME: String = "nightjar-mast-entry"

    const val EXTRA_KIND: String = "dev.nightjar.mast.extra.ENTRY_KIND"
    const val EXTRA_INCIDENT: String = "dev.nightjar.mast.extra.INCIDENT_ID"
    const val EXTRA_SIM: String = "dev.nightjar.mast.extra.SIM"
    const val EXTRA_CELL_KEY: String = "dev.nightjar.mast.extra.CELL_KEY"
    const val EXTRA_LINK: String = "dev.nightjar.mast.extra.LINK"

    /** The highest SIM slot index an entry accepts. */
    const val MAX_SIM: Int = 7

    /** The longest kind name or link that is read. */
    private const val MAX_TEXT: Int = 512

    private const val KIND_INCIDENT = "incident"
    private const val KIND_LOCKDOWN = "lockdown_action"
    private const val KIND_TILE_TAP = "tile_tap"
    private const val KIND_TILE_LONG_PRESS = "tile_long_press"
    private const val KIND_WIDGET = "widget"
    private const val KIND_TOWER = "tower"
    private const val KIND_LINK = "link"
    private const val NO_SIM = -1

    /**
     * Fills [intent] with [entry]: the action, a distinct data URI and the extras. The caller sets
     * the component to [ALIAS] in this package.
     */
    fun write(entry: DeepLinkEntry, intent: Intent): Intent {
        intent.action = ACTION_ENTRY
        val kind = kindOf(entry)
        intent.putExtra(EXTRA_KIND, kind)
        var id = ""
        when (entry) {
            is DeepLinkEntry.Incident -> {
                intent.putExtra(EXTRA_INCIDENT, entry.incidentId)
                id = entry.incidentId.toString()
            }
            is DeepLinkEntry.LockdownAction -> {
                intent.putExtra(EXTRA_INCIDENT, entry.incidentId)
                intent.putExtra(EXTRA_SIM, entry.sim ?: NO_SIM)
                id = "${entry.incidentId}/${entry.sim ?: NO_SIM}"
            }
            is DeepLinkEntry.Widget -> {
                intent.putExtra(EXTRA_SIM, entry.sim ?: NO_SIM)
                id = (entry.sim ?: NO_SIM).toString()
            }
            is DeepLinkEntry.Tower -> {
                intent.putExtra(EXTRA_CELL_KEY, entry.cellKey)
                id = entry.cellKey
            }
            is DeepLinkEntry.Link -> {
                // A route without a link (for example the lockdown sheet of one SIM) goes as JSON.
                val text = RouteIntents.encodeRoute(entry.route)
                intent.putExtra(EXTRA_LINK, text)
                id = text
            }
            DeepLinkEntry.TileTap, DeepLinkEntry.TileLongPress -> Unit
        }
        intent.data = Uri.Builder().scheme(ENTRY_SCHEME).authority(kind).appendPath(id.ifEmpty { "_" }).build()
        return intent
    }

    /**
     * The entry in [intent], or null. An entry action counts only when the intent targets [ALIAS]
     * in [packageName]. A view intent with a `nightjar-mast://` link to the same alias is read as
     * a link entry.
     */
    fun fromIntent(intent: Intent?, packageName: String): DeepLinkEntry? {
        if (intent == null) return null
        val component = intent.component ?: return null
        if (component.packageName != packageName || component.className != ALIAS) return null
        return when (intent.action) {
            ACTION_ENTRY -> read(
                kind = intent.getStringExtra(EXTRA_KIND),
                incidentId = intent.getLongExtra(EXTRA_INCIDENT, 0L),
                sim = intent.getIntExtra(EXTRA_SIM, NO_SIM),
                cellKey = intent.getStringExtra(EXTRA_CELL_KEY),
                link = intent.getStringExtra(EXTRA_LINK),
            )
            Intent.ACTION_VIEW -> fromLink(intent.dataString)
            RouteIntents.ACTION_OPEN_ROUTE -> fromRoute(
                RouteIntents.decodeRoute(intent.getStringExtra(RouteIntents.EXTRA_ROUTE)?.takeIf { it.length <= MAX_TEXT }),
            )
            else -> null
        }
    }

    /**
     * The entry of a route from a notification, widget or tile intent of the alerts module, or
     * null. Each route maps to the entry with the same destination; the router adds the back stack.
     */
    fun fromRoute(route: Route?): DeepLinkEntry? = when (route) {
        null -> null
        is Route.Incident -> route.incidentId.takeIf { it > 0 }?.let { DeepLinkEntry.Incident(it) }
        // The old tower route and the cell route open the same entry. A tower with a key that the
        // cell route refuses has no link, so it gives null.
        is Route.Tower, is Route.Cell -> (route.canonical() as? Route.Cell)
            ?.let { cell -> DeepLinks.uriFor(cell)?.let { DeepLinkEntry.Tower(cell.cellKey) } }
        is Route.Radio -> route.simSlot.takeIf { it in 0..MAX_SIM }?.let { DeepLinkEntry.Widget(it) }
        is Route.Sim -> route.simSlot.takeIf { it in 0..MAX_SIM }?.let { DeepLinkEntry.Widget(it) }
        is Route.LockdownSheet -> if (route.simSlot == null || route.simSlot in 0..MAX_SIM) DeepLinkEntry.Link(route) else null
        else -> DeepLinkEntry.Link(route)
    }

    /** The entry of a `nightjar-mast://` link, or null when the link is not valid. */
    fun fromLink(link: String?): DeepLinkEntry? {
        if (link.isNullOrEmpty() || link.length > MAX_TEXT) return null
        // A link never parses to an old route; canonical() keeps that true if the parser changes.
        return when (val route = DeepLinks.parse(link)?.canonical() ?: return null) {
            is Route.Incident -> DeepLinkEntry.Incident(route.incidentId)
            is Route.Cell -> DeepLinkEntry.Tower(route.cellKey)
            else -> DeepLinkEntry.Link(route)
        }
    }

    /** Checks and builds an entry from its parts. Bad input gives null. */
    internal fun read(kind: String?, incidentId: Long, sim: Int, cellKey: String?, link: String?): DeepLinkEntry? {
        if (kind == null || kind.length > MAX_TEXT) return null
        val simOrNull = when (sim) {
            NO_SIM -> null
            in 0..MAX_SIM -> sim
            else -> return null
        }
        return when (kind) {
            KIND_INCIDENT -> incidentId.takeIf { it > 0 }?.let { DeepLinkEntry.Incident(it) }
            KIND_LOCKDOWN -> incidentId.takeIf { it > 0 }?.let { DeepLinkEntry.LockdownAction(it, simOrNull) }
            KIND_TILE_TAP -> DeepLinkEntry.TileTap
            KIND_TILE_LONG_PRESS -> DeepLinkEntry.TileLongPress
            KIND_WIDGET -> DeepLinkEntry.Widget(simOrNull)
            // The tower link check holds the cell key check: canonical form and length.
            KIND_TOWER -> cellKey?.let { key -> DeepLinks.uriFor(Route.Tower(key))?.let { DeepLinkEntry.Tower(key) } }
            KIND_LINK -> link?.takeIf { it.length <= MAX_TEXT }
                ?.let { fromRoute(RouteIntents.decodeRoute(it)) as? DeepLinkEntry.Link }
            else -> null
        }
    }

    private fun kindOf(entry: DeepLinkEntry): String = when (entry) {
        is DeepLinkEntry.Incident -> KIND_INCIDENT
        is DeepLinkEntry.LockdownAction -> KIND_LOCKDOWN
        DeepLinkEntry.TileTap -> KIND_TILE_TAP
        DeepLinkEntry.TileLongPress -> KIND_TILE_LONG_PRESS
        is DeepLinkEntry.Widget -> KIND_WIDGET
        is DeepLinkEntry.Tower -> KIND_TOWER
        is DeepLinkEntry.Link -> KIND_LINK
    }
}
