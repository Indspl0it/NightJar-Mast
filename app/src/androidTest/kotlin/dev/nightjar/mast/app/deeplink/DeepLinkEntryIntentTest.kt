package dev.nightjar.mast.app.deeplink

import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.nightjar.mast.alerts.route.RouteBackstack
import dev.nightjar.mast.alerts.route.RouteIntents
import dev.nightjar.mast.core.api.nav.Route
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith

/** The entry intents: round trip, the alias check, the bad-value checks and the manifest alias. */
@RunWith(AndroidJUnit4::class)
class DeepLinkEntryIntentTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val pkg = context.packageName

    private val entries = listOf(
        DeepLinkEntry.Incident(42),
        DeepLinkEntry.LockdownAction(42, 1),
        DeepLinkEntry.LockdownAction(42, null),
        DeepLinkEntry.TileTap,
        DeepLinkEntry.TileLongPress,
        DeepLinkEntry.Widget(0),
        DeepLinkEntry.Widget(null),
        DeepLinkEntry.Tower("lte:001-01:1:256"),
        DeepLinkEntry.Link(Route.Status),
        DeepLinkEntry.Link(Route.LockdownSheet()),
    )

    @Test
    fun everyEntryReadsBackFromItsIntent() {
        for (entry in entries) {
            assertEquals(entry, DeepLinkEntries.fromIntent(DeepLinkPendingIntents.intent(context, entry), pkg))
        }
    }

    @Test
    fun eachEntryHasItsOwnPendingIntentIdentity() {
        val intents = entries.map { DeepLinkPendingIntents.intent(context, it) }
        for (i in intents.indices) {
            for (j in intents.indices) {
                if (i != j) assertFalse("${entries[i]} and ${entries[j]}", intents[i].filterEquals(intents[j]))
            }
        }
    }

    @Test
    fun anEntryCountsOnlyThroughTheAliasOfThisApp() {
        val entry = DeepLinkEntry.TileTap
        val toMain = DeepLinkPendingIntents.intent(context, entry).setComponent(ComponentName(pkg, "dev.nightjar.mast.app.MainActivity"))
        val otherApp = DeepLinkPendingIntents.intent(context, entry).setComponent(ComponentName("com.example.other", DeepLinkEntries.ALIAS))
        val noComponent = DeepLinkPendingIntents.intent(context, entry).setComponent(null)

        assertNull(DeepLinkEntries.fromIntent(toMain, pkg))
        assertNull(DeepLinkEntries.fromIntent(otherApp, pkg))
        assertNull(DeepLinkEntries.fromIntent(noComponent, pkg))
        assertNull(DeepLinkEntries.fromIntent(null, pkg))
    }

    @Test
    fun aViewLinkThroughTheAliasIsRead() {
        val view = Intent(Intent.ACTION_VIEW, Uri.parse("nightjar-mast://incident/7"))
            .setComponent(ComponentName(pkg, DeepLinkEntries.ALIAS))

        assertEquals(DeepLinkEntry.Incident(7), DeepLinkEntries.fromIntent(view, pkg))
    }

    @Test
    fun aRouteIntentOfTheAlertsModuleOpensThroughTheAlias() {
        val open = RouteIntents.open(context, Route.Incident(9), RouteBackstack.TIMELINE)
        val resolved = context.packageManager.queryIntentActivities(open, 0).single()
        assertEquals(DeepLinkEntries.ALIAS, resolved.activityInfo.name)

        val delivered = Intent(open).setComponent(ComponentName(pkg, DeepLinkEntries.ALIAS))
        assertEquals(DeepLinkEntry.Incident(9), DeepLinkEntries.fromIntent(delivered, pkg))
        assertEquals(DeepLinkEntry.Widget(1), DeepLinkEntries.fromRoute(Route.Radio(1)))
        assertEquals(DeepLinkEntry.Link(Route.LockdownSheet(1)), DeepLinkEntries.fromRoute(Route.LockdownSheet(1)))
        assertNull(DeepLinkEntries.fromRoute(Route.Tower("not a cell key")))
    }

    @Test
    fun badValuesGiveNoEntry() {
        assertNull(DeepLinkEntries.read("incident", 0, -1, null, null))
        assertNull(DeepLinkEntries.read("incident", -5, -1, null, null))
        assertNull(DeepLinkEntries.read("lockdown_action", 3, 99, null, null))
        assertNull(DeepLinkEntries.read("widget", 0, -7, null, null))
        assertNull(DeepLinkEntries.read("tower", 0, -1, "not a cell key", null))
        assertNull(DeepLinkEntries.read("tower", 0, -1, null, null))
        assertNull(DeepLinkEntries.read("link", 0, -1, null, "nightjar-mast://incident/7"))
        assertNull(DeepLinkEntries.read("link", 0, -1, null, "https://example.com"))
        assertNull(DeepLinkEntries.read("unknown", 0, -1, null, null))
        assertNull(DeepLinkEntries.read(null, 0, -1, null, null))
        assertNull(DeepLinkEntries.read("x".repeat(600), 0, -1, null, null))
        assertNull(DeepLinkEntries.fromLink("nightjar-mast://incident/" + "9".repeat(600)))
        assertNull(DeepLinkEntries.fromLink("nightjar-mast://unknown"))
    }

    @Test
    fun theAliasIsInTheManifestNotExportedAndOpensTheMainActivity() {
        val info = context.packageManager.getActivityInfo(ComponentName(pkg, DeepLinkEntries.ALIAS), PackageManager.GET_META_DATA)

        assertFalse(info.exported)
        assertEquals("dev.nightjar.mast.app.MainActivity", info.targetActivity)
        val resolved = context.packageManager.queryIntentActivities(
            Intent(DeepLinkEntries.ACTION_ENTRY, Uri.parse("nightjar-mast-entry://tile_tap/_")).setPackage(pkg),
            0,
        )
        assertNotNull(resolved.firstOrNull { it.activityInfo.name == DeepLinkEntries.ALIAS })
        assertNotEquals(0, resolved.size)
    }
}
