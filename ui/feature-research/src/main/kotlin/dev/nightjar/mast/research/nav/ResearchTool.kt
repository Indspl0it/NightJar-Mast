package dev.nightjar.mast.research.nav

import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import dev.nightjar.mast.core.api.nav.ResearchRoute
import dev.nightjar.mast.core.api.ui.FeatureNavigator

/** Where a tool shows on the Research home: the four groups of the home screen, in screen order. */
enum class ResearchToolGroup {
    /** Live views of the modem. */
    OBSERVE,

    /** Saved data. */
    CAPTURE,

    /** Work on saved data: replay, rule test, plug-ins. */
    ANALYSE,

    /** Tools that talk to the modem. */
    MODEM,
}

/**
 * One research tool, contributed through a Hilt `@IntoSet` binding.
 *
 * The Research nested graph gives each tool a destination for the type of [route]. The Research
 * home lists the tools by [group], then by [order].
 *
 * @property id A stable ID, unique among tools.
 * @property titleRes The tool name.
 * @property summaryRes One short line under the name.
 * @property icon A Material Symbols name from the bundled font.
 * @property order The place in its group. Lower comes first.
 * @property route The route that opens the tool. One tool per route type.
 */
interface ResearchTool {
    val id: String

    @get:StringRes
    val titleRes: Int

    @get:StringRes
    val summaryRes: Int

    val icon: String

    val order: Int

    val group: ResearchToolGroup

    val route: ResearchRoute

    /**
     * False for a tool that has a route but no row on the Research home, for example an entry point
     * that another screen opens. The default is true.
     */
    val showOnHome: Boolean get() = true

    /**
     * The tool screen. [route] is the route that opened it, of the same type as [ResearchTool.route].
     * System back returns to the Research home.
     */
    @Composable
    fun Content(route: ResearchRoute, navigator: FeatureNavigator)
}

/**
 * The Research home, contributed by the home module. The nested graph shows it at its start.
 * Without a contribution, the graph shows a plain list of the tools.
 */
interface ResearchHome {
    /** [tools] are sorted by group, then order. */
    @Composable
    fun Content(tools: List<ResearchTool>, navigator: FeatureNavigator)
}
