package dev.nightjar.mast.app.walkthrough

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import dev.nightjar.mast.app.MainActivity
import dev.nightjar.mast.app.nav.RouteRequests
import dev.nightjar.mast.core.api.nav.ResearchRoute
import dev.nightjar.mast.core.api.nav.Route
import dev.nightjar.mast.core.api.nav.RouteRanges
import dev.nightjar.mast.core.api.security.NjLog

/**
 * Debug builds only: opens one route by name for the device walkthrough harness.
 *
 *     adb shell am start -n dev.nightjar.mast/.app.walkthrough.WalkthroughEntryActivity --es route Radio:1
 *
 * It posts the route to the shell, brings MainActivity to the front and finishes. The shell opens
 * the route with its normal navigator. An unknown name logs one line with the tag [TAG] and
 * opens nothing. It reads no data and changes no state.
 */
class WalkthroughEntryActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val spec = intent.getStringExtra(EXTRA_ROUTE).orEmpty()
        val route = parse(spec)
        if (route == null) {
            NjLog.w(TAG, "unknown route '$spec'")
        } else {
            RouteRequests.post(route)
            NjLog.i(TAG, "open $spec")
        }
        startActivity(
            Intent(this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT),
        )
        finish()
    }

    companion object {
        const val TAG: String = "NjWalkthrough"
        const val EXTRA_ROUTE: String = "route"

        /**
         * "Name" or "Name:arg". Research screens use the prefix "R.", for example "R.NvExplorer".
         *
         * "Timeline:arg" takes a range ("day", "7d", "30d") or a day (`yyyy-MM-dd`, shown as one
         * day). "Map:arg" takes a range. "PlaceSheet:lat,lon" takes a point. An argument that the
         * route refuses gives null, as an unknown name does.
         */
        fun parse(spec: String): Any? {
            val name = spec.substringBefore(':').trim()
            val arg = spec.substringAfter(':', "").trim().ifEmpty { null }
            return try {
                route(name, arg)
            } catch (ignored: IllegalArgumentException) {
                null
            }
        }

        private fun route(name: String, arg: String?): Any? = when (name) {
            "Welcome" -> Route.Welcome
            "DeviceCheck" -> Route.DeviceCheck
            "ChooseLevel" -> Route.ChooseLevel
            "Status" -> Route.Status
            "Timeline" -> when (arg) {
                null -> Route.Timeline()
                in RouteRanges.ALL -> Route.Timeline(range = arg)
                else -> Route.Timeline(day = arg, range = RouteRanges.DAY)
            }
            "Map" -> if (arg == null) Route.Map() else Route.Map(range = arg)
            "Cell" -> arg?.let { Route.Cell(it) }
            "Sim" -> Route.Sim(arg?.toIntOrNull() ?: 0)
            "Check" -> arg?.let { Route.Check(it) }
            "ChangeLog" -> Route.ChangeLog
            "Guide" -> Route.Guide(arg ?: Route.Guide.PAGE_HOME)
            "Monitoring" -> Route.Monitoring
            "RestoreSheet" -> Route.RestoreSheet
            "MuteSheet" -> arg?.let { Route.MuteSheet(it) }
            "PlaceSheet" -> arg?.split(',')?.mapNotNull { it.trim().toDoubleOrNull() }
                ?.takeIf { it.size == 2 }?.let { (lat, lon) -> Route.PlaceSheet(lat, lon) }
            "Protect" -> Route.Protect
            "Incident" -> arg?.toLongOrNull()?.let { Route.Incident(it) }
            "Evidence" -> arg?.toLongOrNull()?.let { Route.Evidence(it) }
            "Tower" -> arg?.let { Route.Tower(it) }
            "Radio" -> Route.Radio(arg?.toIntOrNull() ?: 0)
            "Week" -> Route.Week(arg)
            "Health" -> Route.Health
            "Settings" -> Route.Settings
            "Notifications" -> Route.Notifications
            "Research" -> Route.Research
            "Rules" -> Route.Rules(arg ?: Route.Rules.SECTION_PLACES)
            "ShieldSheet" -> arg?.let { Route.ShieldSheet(it.substringBefore('@'), it.substringAfter('@', "").toIntOrNull()) }
            "LockdownSheet" -> Route.LockdownSheet(arg?.toIntOrNull())
            "ExportSheet" -> Route.ExportSheet(arg?.toLongOrNull())
            "R.Home" -> ResearchRoute.Home
            "R.LiveLog" -> ResearchRoute.LiveLog
            "R.Replay" -> ResearchRoute.Replay
            "R.TestRule" -> ResearchRoute.TestRule(arg)
            "R.ProbeWizard" -> ResearchRoute.ProbeWizard
            "R.LogMasks" -> ResearchRoute.LogMasks
            "R.NvExplorer" -> ResearchRoute.NvExplorer
            "R.QmiConsole" -> ResearchRoute.QmiConsole
            "R.CorpusImport" -> ResearchRoute.CorpusImport
            "R.Capture" -> ResearchRoute.Capture
            "R.CellBandLock" -> ResearchRoute.CellBandLock
            else -> null
        }
    }
}
