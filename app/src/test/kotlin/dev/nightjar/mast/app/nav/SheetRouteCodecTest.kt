package dev.nightjar.mast.app.nav

import androidx.compose.runtime.saveable.SaverScope
import dev.nightjar.mast.core.api.nav.Route
import dev.nightjar.mast.core.api.nav.SheetRoute
import dev.nightjar.mast.core.api.read.CheckKind
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class SheetRouteCodecTest {

    private val scope = object : SaverScope {
        override fun canBeSaved(value: Any): Boolean = true
    }

    @Test
    fun everySheetRouteRoundTrips() {
        val sheets: List<SheetRoute> = listOf(
            Route.ShieldSheet("block_2g"),
            Route.ShieldSheet("block_2g", 0),
            Route.ShieldSheet("", 3),
            Route.LockdownSheet(),
            Route.LockdownSheet(1),
            Route.ExportSheet(),
            Route.ExportSheet(42L),
            Route.ExportSheet(Long.MAX_VALUE),
            Route.ExportSheet(range = Route.ExportRange(0L, 86_400_000L)),
            Route.ExportSheet(7L, Route.ExportRange(1_000L, 2_000L)),
            Route.RestoreSheet,
            Route.MuteSheet(CheckKind.CALL_FORWARDING),
            Route.PlaceSheet(-90.0, 180.0),
            Route.PlaceSheet(12.5, -45.25),
        )
        for (sheet in sheets) {
            assertEquals(sheet, SheetRouteCodec.decode(SheetRouteCodec.encode(sheet)))
        }
    }

    @Test
    fun badSavedRedesignSheetsRestoreAsNoSheet() {
        val bad: List<List<Any?>> = listOf(
            listOf("restore", "extra"),
            listOf("mute"),
            listOf("mute", "no-such-check"),
            listOf("mute", 3),
            listOf("place", 1.0),
            listOf("place", 91.0, 0.0),
            listOf("place", 0.0, -180.5),
            listOf("place", Double.NaN, 0.0),
            listOf("place", "1.0", "2.0"),
            listOf("export", null, 5L),
            listOf("export", null, 2_000L, 1_000L),
            listOf("export", null, -1L, 1_000L),
            listOf("export", null, 1_000L, null),
            listOf("export", "7", null, null),
        )
        for (saved in bad) {
            assertNull(SheetRouteCodec.decode(saved), "saved $saved")
        }
    }

    @Test
    fun anExportSheetSavedByAnOlderVersionStillRestores() {
        assertEquals(Route.ExportSheet(42L), SheetRouteCodec.decode(listOf("export", 42L)))
        assertEquals(Route.ExportSheet(), SheetRouteCodec.decode(listOf("export", null)))
    }

    @Test
    fun saverSavesNothingWhenNoSheetIsOpen() {
        assertNull(with(SheetRouteSaver) { scope.save(null) })
    }

    @Test
    fun saverRoundTripsAnOpenSheet() {
        val saved = with(SheetRouteSaver) { scope.save(Route.LockdownSheet(0)) }

        assertEquals(Route.LockdownSheet(0), saved?.let { SheetRouteSaver.restore(it) })
    }

    @Test
    fun unreadableSavedStateRestoresAsNoSheet() {
        val bad: List<Any?> = listOf(
            null,
            "shield",
            42,
            emptyList<Any?>(),
            listOf("unknown", 1),
            listOf("shield", "id"),
            listOf("shield", "id", 1, 2),
            listOf("shield", 7, null),
            listOf("shield", "id", -1),
            listOf("shield", "id", 1L),
            listOf("lockdown"),
            listOf("lockdown", -2),
            listOf("lockdown", "0"),
            listOf("export", "12"),
            listOf("export", 12),
            listOf("export", 1L, 2L),
        )
        for (saved in bad) {
            assertNull(SheetRouteCodec.decode(saved), "Saved value $saved")
        }
    }
}
