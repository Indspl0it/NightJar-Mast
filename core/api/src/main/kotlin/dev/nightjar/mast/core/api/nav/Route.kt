package dev.nightjar.mast.core.api.nav

import dev.nightjar.mast.core.api.model.CellKeys
import dev.nightjar.mast.core.api.read.CheckKind
import dev.nightjar.mast.dal.api.plugin.SimSlot
import kotlinx.serialization.Serializable
import java.time.LocalDate
import java.time.format.DateTimeParseException

/**
 * Every top-level navigation destination of the app.
 *
 * Feature modules navigate to each other through these values only. A feature module never
 * depends on another feature module. Each value is a kotlinx.serialization type, so the shell
 * can use it as a type-safe navigation route.
 *
 * Values that also implement [SheetRoute] open as a bottom sheet. The shell never puts them on
 * the back stack.
 *
 * @since apiLevel 1
 */
@Serializable
public sealed interface Route {

    /**
     * The first screen of the setup flow.
     *
     * @since apiLevel 1
     */
    @Serializable
    public data object Welcome : Route

    /**
     * The setup step that checks root access, the modem and the device profile.
     *
     * @since apiLevel 1
     */
    @Serializable
    public data object DeviceCheck : Route

    /**
     * The setup step where the user chooses the protection level.
     *
     * @since apiLevel 1
     */
    @Serializable
    public data object ChooseLevel : Route

    /**
     * The home screen with the current verdict.
     *
     * @since apiLevel 1
     */
    @Serializable
    public data object Status : Route

    /**
     * The timeline tab: the events of one day, of 7 days or of 30 days.
     *
     * The scope fields ([incidentId], [simSlot], [cellKey], [checkId]) narrow the list to one object.
     * They carry the "Show in Timeline" links of the incident, the cell, the SIM and the check.
     *
     * @property day The day to show, or the last day of the range, as an ISO-8601 date
     *   (`yyyy-MM-dd`), or null for today.
     * @property range The range. One of [RouteRanges.ALL]. The default is [RouteRanges.WEEK].
     * @property filter The event filter. One of [FILTERS]. The default is [FILTER_ALL].
     * @property incidentId Show only the events of this incident, or null.
     * @property simSlot Show only the events of this SIM (counted from zero), or null. Use [sim] for the
     *   typed value.
     * @property cellKey Show only the events of this cell, or null.
     * @property checkId Show only the events of this check family (a [CheckKind.key]), or null.
     * @since apiLevel 1
     */
    @Serializable
    public data class Timeline(
        public val day: String? = null,
        public val range: String = RouteRanges.WEEK,
        public val filter: String = FILTER_ALL,
        public val incidentId: Long? = null,
        public val simSlot: Int? = null,
        public val cellKey: String? = null,
        public val checkId: String? = null,
    ) : Route {
        init {
            require(day == null || isIsoDate(day)) { "A day is an ISO-8601 date: $day" }
            require(range in RouteRanges.ALL) { "Unknown range: $range" }
            require(filter in FILTERS) { "Unknown timeline filter: $filter" }
            require(incidentId == null || incidentId > 0) { "An incident ID is more than 0: $incidentId" }
            require(simSlot == null || simSlot >= 0) { "A SIM slot index must be 0 or more: $simSlot" }
            require(cellKey == null || CellKeys.isValid(cellKey)) { "A cell needs a canonical cell key: $cellKey" }
            require(checkId == null || CheckKind.fromKey(checkId) != null) { "Unknown check: $checkId" }
        }

        /**
         * The SIM slot as a typed value, or null for all SIMs.
         *
         * @since apiLevel 1
         */
        public val sim: SimSlot?
            get() = simSlot?.let(::SimSlot)

        /**
         * The allowed values of [Timeline.filter].
         *
         * @since apiLevel 1
         */
        public companion object {
            /**
             * Show all events.
             *
             * @since apiLevel 1
             */
            public const val FILTER_ALL: String = "all"

            /**
             * Show incidents only.
             *
             * @since apiLevel 1
             */
            public const val FILTER_INCIDENTS: String = "incidents"

            /**
             * Show network changes only.
             *
             * @since apiLevel 1
             */
            public const val FILTER_NETWORK: String = "network"

            /**
             * Show cell changes only.
             *
             * @since apiLevel 1
             */
            public const val FILTER_CELLS: String = "cells"

            /**
             * Show the changes that NightJar made only.
             *
             * @since apiLevel 1
             */
            public const val FILTER_CHANGES: String = "changes"

            /**
             * Show gaps in monitoring only.
             *
             * @since apiLevel 1
             */
            public const val FILTER_GAPS: String = "gaps"

            /**
             * All allowed values of [Timeline.filter].
             *
             * @since apiLevel 1
             */
            public val FILTERS: Set<String> = setOf(
                FILTER_ALL,
                FILTER_INCIDENTS,
                FILTER_NETWORK,
                FILTER_CELLS,
                FILTER_CHANGES,
                FILTER_GAPS,
            )
        }
    }

    /**
     * The map tab.
     *
     * @property range The range of the path and the cells. One of [RouteRanges.ALL]. The default is
     *   [RouteRanges.WEEK].
     * @property focusCellKey Select this cell when the map opens, or null.
     * @property focusIncidentId Select this incident when the map opens, or null.
     * @property simSlot Show only this SIM (counted from zero), or null for all SIMs. Use [sim] for the
     *   typed value.
     * @property checkId Show only the incidents of this check family (a [CheckKind.key]), or null.
     * @property pickPlace True to open the map for picking a place: the map says to long-press a point,
     *   and the long press opens the place editor with the radius choices. The default is false.
     * @since apiLevel 1
     */
    @Serializable
    public data class Map(
        public val range: String = RouteRanges.WEEK,
        public val focusCellKey: String? = null,
        public val focusIncidentId: Long? = null,
        public val simSlot: Int? = null,
        public val checkId: String? = null,
        public val pickPlace: Boolean = false,
    ) : Route {
        init {
            require(range in RouteRanges.ALL) { "Unknown range: $range" }
            require(focusCellKey == null || CellKeys.isValid(focusCellKey)) {
                "A cell needs a canonical cell key: $focusCellKey"
            }
            require(focusIncidentId == null || focusIncidentId > 0) {
                "An incident ID is more than 0: $focusIncidentId"
            }
            require(simSlot == null || simSlot >= 0) { "A SIM slot index must be 0 or more: $simSlot" }
            require(checkId == null || CheckKind.fromKey(checkId) != null) { "Unknown check: $checkId" }
        }

        /**
         * The SIM slot as a typed value, or null for all SIMs.
         *
         * @since apiLevel 1
         */
        public val sim: SimSlot?
            get() = simSlot?.let(::SimSlot)

        /**
         * The old cell filter. The map has no filter now: it shows a range. This value is always
         * [FILTER_ALL]. It stays so that the old map screen compiles until the redesign replaces it.
         *
         * @since apiLevel 1
         */
        public val filter: String
            get() = FILTER_ALL

        /**
         * The old filter values. They stay so that the old map screen compiles until the redesign
         * replaces it.
         *
         * @since apiLevel 1
         */
        public companion object {
            /**
             * Show all cells.
             *
             * @since apiLevel 1
             */
            public const val FILTER_ALL: String = "all"

            /**
             * Show only cells that the app has not seen before.
             *
             * @since apiLevel 1
             */
            public const val FILTER_NEW: String = "new"

            /**
             * Show only cells that are part of an alert.
             *
             * @since apiLevel 1
             */
            public const val FILTER_ALERTS: String = "alerts"

            /**
             * All old filter values.
             *
             * @since apiLevel 1
             */
            public val FILTERS: Set<String> = setOf(FILTER_ALL, FILTER_NEW, FILTER_ALERTS)
        }
    }

    /**
     * The screen with the protective actions.
     *
     * @since apiLevel 1
     */
    @Serializable
    public data object Protect : Route

    /**
     * The details of one incident.
     *
     * @property incidentId The row ID of the incident.
     * @since apiLevel 1
     */
    @Serializable
    public data class Incident(public val incidentId: Long) : Route

    /**
     * The evidence of one incident. The evidence is now a section of [Incident]. This route stays
     * only so that old links and saved state still open. [canonical] maps it to [Incident].
     *
     * @property incidentId The row ID of the incident.
     * @since apiLevel 1
     */
    @Serializable
    public data class Evidence(public val incidentId: Long) : Route

    /**
     * The details of one cell tower. The screen is now called Cell. This route stays only so that
     * old links and saved state still open. [canonical] maps it to [Cell].
     *
     * @property cellKey The canonical cell key, in the form of
     *   [dev.nightjar.mast.core.api.model.CellKeys].
     * @since apiLevel 1
     */
    @Serializable
    public data class Tower(public val cellKey: String) : Route

    /**
     * The details of one cell.
     *
     * @property cellKey The canonical cell key, in the form of
     *   [dev.nightjar.mast.core.api.model.CellKeys].
     * @since apiLevel 1
     */
    @Serializable
    public data class Cell(public val cellKey: String) : Route {
        init {
            require(CellKeys.isValid(cellKey)) { "A cell needs a canonical cell key: $cellKey" }
        }
    }

    /**
     * The detail of one SIM: its link, serving cell, signal and neighbour cells.
     *
     * @property simSlot The index of the SIM slot, counted from zero. Use [sim] for the typed value.
     * @since apiLevel 1
     */
    @Serializable
    public data class Sim(public val simSlot: Int) : Route {
        init {
            require(simSlot >= 0) { "A SIM slot index must be 0 or more: $simSlot" }
        }

        /**
         * The SIM slot as a typed value.
         *
         * @since apiLevel 1
         */
        public val sim: SimSlot
            get() = SimSlot(simSlot)

        public companion object {
            /**
             * Creates the route from a typed SIM slot. [SimSlot.DEVICE] is not a SIM and is refused.
             *
             * @since apiLevel 1
             */
            public operator fun invoke(sim: SimSlot): Sim = Sim(sim.index)
        }
    }

    /**
     * One check family: what it watches, its detectors, its incidents and its mute.
     *
     * @property checkId The ID of the check family. One of the [CheckKind.key] values.
     * @since apiLevel 1
     */
    @Serializable
    public data class Check(public val checkId: String) : Route {
        init {
            require(CheckKind.fromKey(checkId) != null) { "Unknown check: $checkId" }
        }

        /**
         * The check family.
         *
         * @since apiLevel 1
         */
        public val kind: CheckKind
            get() = requireNotNull(CheckKind.fromKey(checkId)) { "Unknown check: $checkId" }

        public companion object {
            /**
             * Creates the route from a check family.
             *
             * @since apiLevel 1
             */
            public operator fun invoke(kind: CheckKind): Check = Check(kind.key)
        }
    }

    /**
     * The change log: what NightJar changed on the phone, with the source of each change.
     *
     * @since apiLevel 1
     */
    @Serializable
    public data object ChangeLog : Route

    /**
     * The guide: the legend, the help pages, what NightJar cannot see and how it works.
     *
     * @property page The page. One of the `PAGE_` values, or the ID of a help page. The default is
     *   [PAGE_HOME].
     * @since apiLevel 1
     */
    @Serializable
    public data class Guide(public val page: String = PAGE_HOME) : Route {
        init {
            require(page.length <= MAX_PAGE_LENGTH && PAGE_PATTERN.matches(page)) {
                "A guide page is 1 to $MAX_PAGE_LENGTH lower-case letters, digits or hyphens: $page"
            }
        }

        public companion object {
            /**
             * The list of all guide pages.
             *
             * @since apiLevel 1
             */
            public const val PAGE_HOME: String = "home"

            /**
             * The legend of the marks and colours.
             *
             * @since apiLevel 1
             */
            public const val PAGE_LEGEND: String = "legend"

            /**
             * What NightJar cannot see.
             *
             * @since apiLevel 1
             */
            public const val PAGE_LIMITS: String = "limits"

            /**
             * How NightJar works.
             *
             * @since apiLevel 1
             */
            public const val PAGE_HOW_IT_WORKS: String = "how-it-works"

            /**
             * The longest page ID.
             *
             * @since apiLevel 1
             */
            public const val MAX_PAGE_LENGTH: Int = 64

            private val PAGE_PATTERN: Regex = Regex("[a-z0-9]+(-[a-z0-9]+)*")
        }
    }

    /**
     * The radio details of one SIM. The screen is now called SIM detail. This route stays only so
     * that old links and saved state still open. [canonical] maps it to [Sim].
     *
     * @property simSlot The index of the SIM slot, counted from zero. Use [sim] for the typed value.
     * @since apiLevel 1
     */
    @Serializable
    public data class Radio(public val simSlot: Int) : Route {
        init {
            require(simSlot >= 0) { "A SIM slot index must be 0 or more: $simSlot" }
        }

        /**
         * The SIM slot as a typed value.
         *
         * @since apiLevel 1
         */
        public val sim: SimSlot
            get() = SimSlot(simSlot)

        public companion object {
            /**
             * Creates the route from a typed SIM slot. [SimSlot.DEVICE] is not a SIM and is refused.
             *
             * This is a factory and not a secondary constructor: [SimSlot] is a value class, so a
             * constructor that takes it has the same JVM signature as the primary constructor.
             * Callers still write `Route.Radio(sim = slot)`.
             *
             * @since apiLevel 1
             */
            public operator fun invoke(sim: SimSlot): Radio = Radio(sim.index)
        }
    }

    /**
     * The summary of one week. The week is now the 7-day range of [Timeline]. This route stays only
     * so that old links and saved state still open. [canonical] maps it to [Timeline].
     *
     * @property weekStart The first day of the week as an ISO-8601 date (`yyyy-MM-dd`), or null
     *   for the current week.
     * @since apiLevel 1
     */
    @Serializable
    public data class Week(public val weekStart: String? = null) : Route

    /**
     * The health of the app, the root bridge and the data sources. The screen is now called
     * Monitoring. This route stays only so that old links and saved state still open. [canonical]
     * maps it to [Monitoring].
     *
     * @since apiLevel 1
     */
    @Serializable
    public data object Health : Route

    /**
     * The monitoring screen: what NightJar can see now, the proved problems, the access steps and
     * the sources.
     *
     * @since apiLevel 1
     */
    @Serializable
    public data object Monitoring : Route

    /**
     * The settings screen.
     *
     * @since apiLevel 1
     */
    @Serializable
    public data object Settings : Route

    /**
     * The notification settings.
     *
     * @since apiLevel 1
     */
    @Serializable
    public data object Notifications : Route

    /**
     * The entry of the nested research graph. The destinations inside it are [ResearchRoute]
     * values.
     *
     * @since apiLevel 1
     */
    @Serializable
    public data object Research : Route

    /**
     * The rules screen for one section.
     *
     * @property section The rule section. One of [SECTIONS].
     * @since apiLevel 1
     */
    @Serializable
    public data class Rules(public val section: String) : Route {
        /**
         * The allowed values of [Rules.section].
         *
         * @since apiLevel 1
         */
        public companion object {
            /**
             * Rules for trusted and untrusted places.
             *
             * @since apiLevel 1
             */
            public const val SECTION_PLACES: String = "places"

            /**
             * The weekly schedule.
             *
             * @since apiLevel 1
             */
            public const val SECTION_SCHEDULE: String = "schedule"

            /**
             * Wi-Fi calling.
             *
             * @since apiLevel 1
             */
            public const val SECTION_WIFI: String = "wifi"

            /**
             * What NightJar does on an attack.
             *
             * @since apiLevel 1
             */
            public const val SECTION_ATTACK: String = "attack"

            /**
             * The cells that the user marked untrusted.
             *
             * @since apiLevel 1
             */
            public const val SECTION_UNTRUSTED: String = "untrusted"

            /**
             * Rules for the modem. The modem settings are now a group on the Protect screen. This
             * section stays so that old links and saved state still open.
             *
             * @since apiLevel 1
             */
            public const val SECTION_MODEM: String = "modem"

            /**
             * All allowed values of [Rules.section].
             *
             * @since apiLevel 1
             */
            public val SECTIONS: Set<String> = setOf(
                SECTION_PLACES,
                SECTION_SCHEDULE,
                SECTION_WIFI,
                SECTION_ATTACK,
                SECTION_UNTRUSTED,
                SECTION_MODEM,
            )
        }
    }

    /**
     * The sheet that controls one protective feature.
     *
     * @property featureId The ID of the feature descriptor.
     * @property simSlot The index of the SIM slot, counted from zero, or null for all SIMs. Use
     *   [sim] for the typed value.
     * @since apiLevel 1
     */
    @Serializable
    public data class ShieldSheet(public val featureId: String, public val simSlot: Int? = null) : SheetRoute {
        init {
            require(simSlot == null || simSlot >= 0) { "A SIM slot index must be 0 or more: $simSlot" }
        }

        /**
         * The SIM slot as a typed value, or null for all SIMs.
         *
         * @since apiLevel 1
         */
        public val sim: SimSlot?
            get() = simSlot?.let(::SimSlot)

        /**
         * Creates the route from a typed SIM slot. [SimSlot.DEVICE] is not a SIM and is refused.
         *
         * @since apiLevel 1
         */
        public constructor(featureId: String, sim: SimSlot) : this(featureId, sim.index)
    }

    /**
     * The sheet that starts or stops lockdown.
     *
     * @property simSlot The index of the SIM slot, counted from zero, or null for all SIMs. Use
     *   [sim] for the typed value.
     * @since apiLevel 1
     */
    @Serializable
    public data class LockdownSheet(public val simSlot: Int? = null) : SheetRoute {
        init {
            require(simSlot == null || simSlot >= 0) { "A SIM slot index must be 0 or more: $simSlot" }
        }

        /**
         * The SIM slot as a typed value, or null for all SIMs.
         *
         * @since apiLevel 1
         */
        public val sim: SimSlot?
            get() = simSlot?.let(::SimSlot)

        /**
         * Creates the route from a typed SIM slot. [SimSlot.DEVICE] is not a SIM and is refused.
         *
         * @since apiLevel 1
         */
        public constructor(sim: SimSlot) : this(sim.index)
    }

    /**
     * The sheet that exports data.
     *
     * @property incidentId The row ID of the incident to export, or null to export all data.
     * @property range The time range to export when no incident is set, for example the range that
     *   the Timeline shows. Null exports the last 7 days. An incident wins over a range.
     * @since apiLevel 1
     */
    @Serializable
    public data class ExportSheet(
        public val incidentId: Long? = null,
        public val range: ExportRange? = null,
    ) : SheetRoute

    /**
     * A time range for the export sheet, in UTC epoch milliseconds: [fromMs] included, [toMs] excluded.
     *
     * @since apiLevel 1
     */
    @Serializable
    public data class ExportRange(public val fromMs: Long, public val toMs: Long) {
        init {
            require(fromMs >= 0) { "A time cannot be negative: $fromMs" }
            require(toMs > fromMs) { "A range must end after it starts: $fromMs to $toMs" }
        }
    }

    /**
     * The sheet that lists what Restore everything puts back, and restores it.
     *
     * @since apiLevel 1
     */
    @Serializable
    public data object RestoreSheet : SheetRoute

    /**
     * The sheet that mutes one check family for 1 day or until the user unmutes it.
     *
     * @property checkId The ID of the check family. One of the [CheckKind.key] values.
     * @since apiLevel 1
     */
    @Serializable
    public data class MuteSheet(public val checkId: String) : SheetRoute {
        init {
            require(CheckKind.fromKey(checkId) != null) { "Unknown check: $checkId" }
        }

        public companion object {
            /**
             * Creates the route from a check family.
             *
             * @since apiLevel 1
             */
            public operator fun invoke(kind: CheckKind): MuteSheet = MuteSheet(kind.key)
        }
    }

    /**
     * The sheet that adds a place at a point on the map, or edits the place that holds the point.
     *
     * @property lat The latitude of the point, from -90 to 90.
     * @property lon The longitude of the point, from -180 to 180.
     * @since apiLevel 1
     */
    @Serializable
    public data class PlaceSheet(public val lat: Double, public val lon: Double) : SheetRoute {
        init {
            require(lat.isFinite() && lat in -90.0..90.0) { "A latitude is from -90 to 90: $lat" }
            require(lon.isFinite() && lon in -180.0..180.0) { "A longitude is from -180 to 180: $lon" }
        }
    }
}

/**
 * The ranges of the Timeline and the Map.
 *
 * @since apiLevel 1
 */
public object RouteRanges {
    /**
     * One day.
     *
     * @since apiLevel 1
     */
    public const val DAY: String = "day"

    /**
     * Seven days.
     *
     * @since apiLevel 1
     */
    public const val WEEK: String = "7d"

    /**
     * Thirty days.
     *
     * @since apiLevel 1
     */
    public const val MONTH: String = "30d"

    /**
     * All allowed ranges.
     *
     * @since apiLevel 1
     */
    public val ALL: Set<String> = setOf(DAY, WEEK, MONTH)
}

private fun isIsoDate(value: String): Boolean = try {
    LocalDate.parse(value)
    true
} catch (ignored: DateTimeParseException) {
    false
}

/**
 * The marker for routes that open as a bottom sheet.
 *
 * The shell shows a sheet over the current screen. It never puts a sheet on the back stack.
 *
 * @since apiLevel 1
 */
@Serializable
public sealed interface SheetRoute : Route
