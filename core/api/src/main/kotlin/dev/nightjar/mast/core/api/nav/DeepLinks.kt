package dev.nightjar.mast.core.api.nav

import dev.nightjar.mast.core.api.model.CellKeys
import dev.nightjar.mast.core.api.read.CheckKind
import java.net.URI
import java.net.URISyntaxException
import java.time.LocalDate
import java.time.format.DateTimeParseException

/**
 * The deep links that notifications, the widget and the quick settings tile use to open the app.
 *
 * Each link has the form `nightjar-mast://<host>[/<argument>]`. [parse] maps a link to a [Route].
 * [uriFor] maps a [Route] back to its link.
 *
 * @since apiLevel 1
 */
public object DeepLinks {

    /**
     * The URI scheme of every deep link.
     *
     * @since apiLevel 1
     */
    public const val SCHEME: String = "nightjar-mast"

    /**
     * The link pattern that opens [Route.Incident].
     *
     * @since apiLevel 1
     */
    public const val INCIDENT_PATTERN: String = "$SCHEME://incident/{incidentId}"

    /**
     * The link that opens [Route.Status].
     *
     * @since apiLevel 1
     */
    public const val STATUS: String = "$SCHEME://status"

    /**
     * The link that opens [Route.Protect].
     *
     * @since apiLevel 1
     */
    public const val PROTECT: String = "$SCHEME://protect"

    /**
     * The link that opens [Route.Monitoring].
     *
     * @since apiLevel 1
     */
    public const val MONITORING: String = "$SCHEME://monitoring"

    /**
     * The old link of the monitoring screen. It still opens [Route.Monitoring]. [uriFor] never
     * returns it.
     *
     * @since apiLevel 1
     */
    public const val HEALTH: String = "$SCHEME://health"

    /**
     * The link that opens [Route.LockdownSheet] for all SIMs.
     *
     * @since apiLevel 1
     */
    public const val LOCKDOWN: String = "$SCHEME://lockdown"

    /**
     * The link pattern that opens [Route.Cell].
     *
     * @since apiLevel 1
     */
    public const val CELL_PATTERN: String = "$SCHEME://cell/{cellKey}"

    /**
     * The old link pattern of the cell screen. It still opens [Route.Cell]. [uriFor] never returns
     * it.
     *
     * @since apiLevel 1
     */
    public const val TOWER_PATTERN: String = "$SCHEME://tower/{cellKey}"

    /**
     * The link pattern that opens [Route.Check].
     *
     * @since apiLevel 1
     */
    public const val CHECK_PATTERN: String = "$SCHEME://check/{checkId}"

    /**
     * The link pattern that opens [Route.Sim].
     *
     * @since apiLevel 1
     */
    public const val SIM_PATTERN: String = "$SCHEME://sim/{simSlot}"

    /**
     * The link pattern that opens [Route.Timeline] for the 7 days that end on one day. The
     * link has no day, `nightjar-mast://week`, for the last 7 days.
     *
     * @since apiLevel 1
     */
    public const val WEEK_PATTERN: String = "$SCHEME://week/{day}"

    /**
     * All link patterns, in the form the navigation library accepts. The list holds the canonical
     * links and the old links that still open a screen.
     *
     * @since apiLevel 1
     */
    public val PATTERNS: List<String> = listOf(
        INCIDENT_PATTERN,
        STATUS,
        PROTECT,
        MONITORING,
        HEALTH,
        LOCKDOWN,
        CELL_PATTERN,
        TOWER_PATTERN,
        CHECK_PATTERN,
        SIM_PATTERN,
        WEEK_PATTERN,
    )

    private const val HOST_INCIDENT = "incident"
    private const val HOST_STATUS = "status"
    private const val HOST_PROTECT = "protect"
    private const val HOST_HEALTH = "health"
    private const val HOST_MONITORING = "monitoring"
    private const val HOST_LOCKDOWN = "lockdown"
    private const val HOST_TOWER = "tower"
    private const val HOST_CELL = "cell"
    private const val HOST_CHECK = "check"
    private const val HOST_SIM = "sim"
    private const val HOST_WEEK = "week"
    private const val HOST_EVIDENCE = "evidence"
    private const val MAX_SIM_SLOT = 15

    /**
     * Maps a deep link to its route.
     *
     * The scheme and the host are not case-sensitive. A query or a fragment is ignored. A cell
     * link is valid only when its cell key has the canonical form of [CellKeys] and has no more
     * than [MAX_CELL_KEY_LENGTH] characters.
     *
     * An old link maps to the route that now shows the same thing: `tower` to [Route.Cell],
     * `health` to [Route.Monitoring], `week` to the 7-day [Route.Timeline] and `evidence` to
     * [Route.Incident]. The result is never an old route.
     *
     * @param uri The deep link.
     * @return The route, or null when [uri] is not a valid deep link of this app.
     * @since apiLevel 1
     */
    public fun parse(uri: String): Route? {
        val parsed = try {
            URI(uri)
        } catch (ignored: URISyntaxException) {
            return null
        }
        if (!SCHEME.equals(parsed.scheme, ignoreCase = true)) return null
        val host = (parsed.host ?: parsed.authority)?.lowercase() ?: return null
        val segments = (parsed.path ?: "").split('/').filter { it.isNotEmpty() }
        return when (host) {
            HOST_INCIDENT -> segments.singleOrNull()?.toLongOrNull()?.takeIf { it > 0 }?.let { Route.Incident(it) }
            HOST_CELL, HOST_TOWER -> segments.singleOrNull()?.takeIf(::isValidCellKey)?.let { Route.Cell(it) }
            HOST_CHECK -> segments.singleOrNull()?.let(CheckKind::fromKey)?.let { Route.Check(it) }
            HOST_SIM -> segments.singleOrNull()?.toIntOrNull()?.takeIf { it in 0..MAX_SIM_SLOT }?.let { Route.Sim(it) }
            HOST_WEEK -> weekRoute(segments)
            HOST_EVIDENCE -> segments.singleOrNull()?.toLongOrNull()?.takeIf { it > 0 }?.let { Route.Incident(it) }
            HOST_STATUS -> Route.Status.takeIf { segments.isEmpty() }
            HOST_PROTECT -> Route.Protect.takeIf { segments.isEmpty() }
            HOST_MONITORING, HOST_HEALTH -> Route.Monitoring.takeIf { segments.isEmpty() }
            HOST_LOCKDOWN -> Route.LockdownSheet().takeIf { segments.isEmpty() }
            else -> null
        }
    }

    /**
     * Maps a route to its deep link.
     *
     * A [Route.Cell] has a link only when its cell key is valid. See [parse]. An old route has the
     * link of its canonical route: see [canonical].
     *
     * The mapping is not one to one. The link of a [Route.Timeline] or a [Route.Map] is not defined
     * yet, so they have no link.
     *
     * @param route The route.
     * @return The deep link, or null when [route] has no deep link.
     * @since apiLevel 1
     */
    public fun uriFor(route: Route): String? = when (val target = route.canonical()) {
        is Route.Incident -> if (target.incidentId > 0) build(HOST_INCIDENT, target.incidentId.toString()) else null
        is Route.Cell -> if (isValidCellKey(target.cellKey)) build(HOST_CELL, target.cellKey) else null
        is Route.Check -> build(HOST_CHECK, target.checkId)
        is Route.Sim -> if (target.simSlot <= MAX_SIM_SLOT) build(HOST_SIM, target.simSlot.toString()) else null
        Route.Status -> STATUS
        Route.Protect -> PROTECT
        Route.Monitoring -> MONITORING
        is Route.LockdownSheet -> if (target.simSlot == null) LOCKDOWN else null
        else -> null
    }

    /**
     * The maximum length of a cell key in a tower link. [CellKeys] sets no length limit. This
     * limit stops a link with very long numbers before the pattern check. The longest canonical
     * key with in-range numbers has 46 characters.
     *
     * @since apiLevel 1
     */
    public const val MAX_CELL_KEY_LENGTH: Int = 64

    private fun weekRoute(segments: List<String>): Route? {
        if (segments.size > 1) return null
        val day = segments.singleOrNull() ?: return Route.Timeline(range = RouteRanges.WEEK)
        return try {
            Route.Timeline(day = LocalDate.parse(day).toString(), range = RouteRanges.WEEK)
        } catch (ignored: DateTimeParseException) {
            null
        }
    }

    private fun isValidCellKey(cellKey: String): Boolean =
        cellKey.length <= MAX_CELL_KEY_LENGTH && CellKeys.isValid(cellKey)

    private fun build(host: String, segment: String): String =
        URI(SCHEME, host, "/$segment", null).toASCIIString()
}
