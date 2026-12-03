package dev.nightjar.mast.ui.settings

import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.dp
import dev.nightjar.mast.core.api.read.MonitoringState
import dev.nightjar.mast.core.api.model.entity.DownloadLogEntry
import dev.nightjar.mast.ui.design.test.NjScreenshotRule
import dev.nightjar.mast.ui.settings.applock.AppLockSheet
import dev.nightjar.mast.ui.settings.applock.AppLockUiState
import dev.nightjar.mast.ui.settings.data.DownloadState
import dev.nightjar.mast.ui.settings.data.HistorySheet
import dev.nightjar.mast.ui.settings.data.HistorySheetUiState
import dev.nightjar.mast.ui.settings.data.HistoryStorageDetail
import dev.nightjar.mast.ui.settings.data.MapDataSheet
import dev.nightjar.mast.ui.settings.data.PinnedData
import dev.nightjar.mast.ui.settings.data.PinnedDataSheet
import dev.nightjar.mast.ui.settings.data.PinnedDataUiState
import dev.nightjar.mast.ui.settings.data.PinnedItem
import dev.nightjar.mast.ui.settings.data.MapDataUiState
import dev.nightjar.mast.ui.settings.data.AvailableRegion
import dev.nightjar.mast.ui.settings.data.MapRegion
import dev.nightjar.mast.ui.settings.data.MapRegionState
import dev.nightjar.mast.ui.settings.data.RequestLog
import dev.nightjar.mast.ui.settings.data.RetentionChoice
import dev.nightjar.mast.ui.settings.data.StorageKind
import dev.nightjar.mast.ui.settings.data.StoragePart
import dev.nightjar.mast.ui.settings.data.WipeResult
import dev.nightjar.mast.ui.settings.data.WipeStep
import dev.nightjar.mast.ui.settings.home.AlertFrequencyChoice
import dev.nightjar.mast.ui.settings.home.HealthSummary
import dev.nightjar.mast.ui.settings.home.SettingsNavigation
import dev.nightjar.mast.ui.settings.home.SettingsScreen
import dev.nightjar.mast.ui.settings.home.SettingsSheetKey
import dev.nightjar.mast.ui.settings.home.SettingsUiState
import dev.nightjar.mast.ui.settings.notifications.MutedAnalyzer
import dev.nightjar.mast.ui.settings.notifications.MutedList
import dev.nightjar.mast.ui.settings.notifications.NotificationPrefs
import dev.nightjar.mast.ui.settings.notifications.NotificationsScreen
import dev.nightjar.mast.ui.settings.notifications.NotificationsUiState
import dev.nightjar.mast.ui.settings.notifications.SelfAlertPrefs
import dev.nightjar.mast.ui.settings.notifications.WorthALookMode
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.time.ZoneOffset

/**
 * Goldens of the Settings screen, the Notifications screen and the Settings sheets, each in the
 * shared matrix (dark and light). The states are synthetic and carry fixed times.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "en-rGB-w390dp-h1400dp-xxhdpi")
class SettingsScreenshotTest {
    @get:Rule val screenshots = NjScreenshotRule()

    private fun golden(name: String, content: @Composable () -> Unit) =
        screenshots.njScreenshot(name, height = 1400.dp) { content() }

    private fun sheetGolden(name: String, content: @Composable () -> Unit) =
        screenshots.njScreenshot(name, height = SHEET_HEIGHT.dp) { content() }

    @Composable
    private fun settings(state: SettingsUiState, aboutOpen: Boolean = false, summaryOpen: Boolean = false) {
        SettingsScreen(
            state = state,
            navigation = NAVIGATION,
            onMaskIdentifiers = {},
            onTheme = {},
            onOpenSheet = {},
            onMonitoring = {},
            sheet = {},
            aboutOpen = aboutOpen,
            summaryOpen = summaryOpen,
            reducedMotion = true,
        )
    }

    // --- Settings home ---

    @Test
    fun settingsAllSources() = golden("settings_home") { settings(FULL) }

    @Test
    fun settingsNoOptionalSources() = golden("settings_home_minimal") {
        settings(
            SettingsUiState(
                loading = false,
                deviceName = "Reference phone",
                versionName = "1.0",
                sheets = mapOf(SettingsSheetKey.HISTORY to "30 days", SettingsSheetKey.MAP_DATA to null, SettingsSheetKey.PINNED_DATA to null),
            ),
        )
    }

    @Test
    fun settingsMonitoringOn() = golden("settings_home_monitoring_on") { settings(FULL.copy(monitoring = true)) }

    @Test
    fun settingsMonitoringOff() = golden("settings_home_monitoring_off") { settings(FULL.copy(monitoring = false)) }

    @Test
    fun settingsMonitoringLimited() = golden("settings_home_monitoring_limited") {
        settings(FULL.copy(health = HealthSummary.Known(MonitoringState.DEGRADED, 2)))
    }

    @Test
    fun settingsMonitoringStarting() = golden("settings_home_monitoring_starting") {
        settings(FULL.copy(health = HealthSummary.Known(MonitoringState.STARTING, 0)))
    }

    @Test
    fun settingsMonitoringUnknown() = golden("settings_home_monitoring_unknown") {
        settings(FULL.copy(health = HealthSummary.Unknown))
    }

    @Test
    fun settingsResearchOn() = golden("settings_home_research_on") { settings(FULL.copy(research = true)) }

    @Test
    fun settingsStorageUnknownAndNoMutes() = golden("settings_home_storage_unknown") {
        settings(FULL.copy(storageBytes = null, mutedCount = 0))
    }

    @Test
    fun settingsLoading() = golden("settings_home_loading") { settings(SettingsUiState()) }

    @Test
    fun settingsTimeSheet() = golden("settings_morning_summary_sheet") { settings(FULL, summaryOpen = true) }

    @Test
    fun settingsAboutSheet() = golden("settings_about_sheet") { settings(FULL, aboutOpen = true) }

    // --- Notifications ---

    @Composable
    private fun notifications(state: NotificationsUiState) {
        NotificationsScreen(
            state = state,
            onBack = {},
            onFrequency = {},
            onLikelyAttack = {},
            onWorthALook = {},
            onBackToNormal = {},
            onProtectionChanges = {},
            onMonitoringProblems = {},
            onUnmute = {},
            onAndroidSettings = {},
        )
    }

    @Test
    fun notificationsDefault() = golden("settings_notifications") {
        notifications(NotificationsUiState(loading = false, muted = MutedList.Known(emptyList())))
    }

    @Test
    fun notificationsAllSources() = golden("settings_notifications_full") {
        notifications(
            NotificationsUiState(
                loading = false,
                prefs = NotificationPrefs(worthALook = WorthALookMode.DIGEST),
                muted = MutedList.Known(listOf(MutedAnalyzer("identity", "Identity requests", null))),
                morningMinute = 8 * 60,
                selfAlerts = SelfAlertPrefs(),
            ),
        )
    }

    @Test
    fun notificationsOffStates() = golden("settings_notifications_off") {
        notifications(
            NotificationsUiState(
                loading = false,
                prefs = NotificationPrefs(likelyAttack = false, backToNormal = false),
                frequency = AlertFrequencyChoice.FEWER,
                muted = MutedList.Known(
                    listOf(
                        MutedAnalyzer("identity", "Identity requests", null),
                        MutedAnalyzer("srvcc", "Handover checks", 1_000L),
                    ),
                ),
                selfAlerts = SelfAlertPrefs(protectionChanges = false, monitoringProblems = false),
            ),
        )
    }

    @Test
    fun notificationsFrequencyMore() = golden("settings_notifications_more") {
        notifications(
            NotificationsUiState(
                loading = false,
                frequency = AlertFrequencyChoice.MORE,
                muted = MutedList.NotAvailable,
            ),
        )
    }

    @Test
    fun notificationsMutedUnknown() = golden("settings_notifications_muted_unknown") {
        notifications(NotificationsUiState(loading = false, muted = MutedList.Unknown))
    }

    @Test
    fun notificationsLoading() = golden("settings_notifications_loading") { notifications(NotificationsUiState()) }

    @Test
    fun notificationsTimeSheet() = golden("settings_notifications_time_sheet") {
        notifications(
            NotificationsUiState(
                loading = false,
                muted = MutedList.Known(emptyList()),
                morningMinute = 8 * 60,
                timeSheetOpen = true,
            ),
        )
    }

    // --- App lock ---

    @Test
    fun appLockSheetOff() = sheetGolden("settings_app_lock_off") {
        AppLockSheet(state = AppLockUiState(loading = false), onClose = {}, onEnabled = {}, onDelay = {})
    }

    @Test
    fun appLockSheetOn() = sheetGolden("settings_app_lock_on") {
        AppLockSheet(
            state = AppLockUiState(loading = false, enabled = true),
            onClose = {},
            onEnabled = {},
            onDelay = {},
        )
    }

    @Test
    fun appLockSheetOffRefused() = sheetGolden("settings_app_lock_off_refused") {
        AppLockSheet(
            state = AppLockUiState(loading = false, enabled = true, offRefused = true),
            onClose = {},
            onEnabled = {},
            onDelay = {},
        )
    }

    @Test
    fun appLockCoverPreview() = sheetGolden("settings_app_lock_cover") {
        AppLockSheet(
            state = AppLockUiState(loading = false, enabled = true),
            onClose = {},
            onEnabled = {},
            onDelay = {},
            coverOpen = true,
        )
    }

    // --- History ---

    @Composable
    private fun history(state: HistorySheetUiState) {
        HistorySheet(
            state = state,
            onClose = {},
            onRetention = {},
            onWipe = {},
            zone = ZoneOffset.UTC,
        )
    }

    @Test
    fun historySheetDetail() = sheetGolden("settings_history") {
        history(
            HistorySheetUiState(
                loading = false,
                wipeAvailable = true,
                sizeBytes = 48_000_000L,
                detail = HistoryStorageDetail(
                    parts = listOf(
                        StoragePart(StorageKind.SIGNAL_SAMPLES, 21_000_000L),
                        StoragePart(StorageKind.CELLS, 12_000_000L, count = 1_284L),
                        StoragePart(StorageKind.EVENTS_AND_INCIDENTS, 9_000_000L),
                        StoragePart(StorageKind.CAPTURES, 6_000_000L),
                    ),
                    sinceMs = FIXED_TIME_MS,
                ),
            ),
        )
    }

    @Test
    fun historySheetTotalOnly() = sheetGolden("settings_history_total_only") {
        history(HistorySheetUiState(loading = false, wipeAvailable = true, sizeBytes = 12_345_678L))
    }

    @Test
    fun historySheetSizeUnknownNinetyDays() = sheetGolden("settings_history_size_unknown") {
        history(HistorySheetUiState(loading = false, wipeAvailable = true, retention = RetentionChoice.QUARTER))
    }

    @Test
    fun historySheetWipeUnavailable() = sheetGolden("settings_history_wipe_unavailable") {
        history(HistorySheetUiState(loading = false, wipeAvailable = false, sizeBytes = 1_000_000L))
    }

    @Test
    fun historySheetRunning() = sheetGolden("settings_history_running") {
        history(HistorySheetUiState(loading = false, wipeAvailable = true, sizeBytes = 48_000_000L, wipe = WipeStep.Running))
    }

    @Test
    fun historySheetDone() = sheetGolden("settings_history_done") {
        history(
            HistorySheetUiState(
                loading = false,
                wipeAvailable = true,
                sizeBytes = 1_000L,
                wipe = WipeStep.Finished(WipeResult.Done(4_200)),
            ),
        )
    }

    @Test
    fun historySheetPartial() = sheetGolden("settings_history_partial") {
        history(
            HistorySheetUiState(
                loading = false,
                wipeAvailable = true,
                sizeBytes = 9_000_000L,
                wipe = WipeStep.Finished(WipeResult.Partial(300)),
            ),
        )
    }

    // --- Pinned data ---

    @Composable
    private fun pinned(state: PinnedDataUiState) {
        PinnedDataSheet(
            state = state,
            onRelease = {},
            onReleaseAll = {},
            onClose = {},
            zone = ZoneOffset.UTC,
        )
    }

    private val pinnedItems = listOf(
        PinnedItem(3, FIXED_TIME_MS - DAY_MS, FIXED_TIME_MS - DAY_MS + 600_000L, incident = true),
        PinnedItem(2, FIXED_TIME_MS - 3 * DAY_MS, FIXED_TIME_MS - 3 * DAY_MS + 600_000L, incident = false),
    )

    @Test
    fun pinnedDataList() = sheetGolden("settings_pinned_data") {
        pinned(PinnedDataUiState(loading = false, data = PinnedData(pinnedItems, 86_000_000L, overLimit = false)))
    }

    @Test
    fun pinnedDataOverLimit() = sheetGolden("settings_pinned_data_over_limit") {
        pinned(PinnedDataUiState(loading = false, data = PinnedData(pinnedItems, 260_000_000L, overLimit = true)))
    }

    @Test
    fun pinnedDataFailed() = sheetGolden("settings_pinned_data_failed") {
        pinned(PinnedDataUiState(loading = false, failed = true, data = PinnedData(pinnedItems, null, overLimit = false)))
    }

    @Test
    fun pinnedDataEmpty() = sheetGolden("settings_pinned_data_empty") {
        pinned(PinnedDataUiState(loading = false, data = PinnedData(emptyList(), 0L, overLimit = false)))
    }

    @Test
    fun pinnedDataLoading() = sheetGolden("settings_pinned_data_loading") { pinned(PinnedDataUiState()) }

    @Test
    fun pinnedDataNotAvailable() = sheetGolden("settings_pinned_data_not_available") {
        pinned(PinnedDataUiState(loading = false, available = false))
    }

    @Test
    fun pinnedDataUnknown() = sheetGolden("settings_pinned_data_unknown") {
        pinned(PinnedDataUiState(loading = false, data = null))
    }

    // --- Map data ---

    @Composable
    private fun mapData(state: MapDataUiState) {
        MapDataSheet(state = state, onClose = {}, zone = ZoneOffset.UTC)
    }

    @Test
    fun mapDataRegionsAndLog() = sheetGolden("settings_map_data") {
        mapData(
            MapDataUiState(
                loading = false,
                regions = listOf(
                    MapRegion("Northvale", 386_000_000L, FIXED_TIME_MS, id = "northvale"),
                    MapRegion("Eastmoor", 226_000_000L, FIXED_TIME_MS, id = "eastmoor"),
                ),
                boxes = listOf("Northvale", "Eastmoor"),
                lastState = DownloadState.OK,
                lastAtMs = FIXED_TIME_MS,
                log = RequestLog.Entries(
                    listOf(
                        entry(FIXED_TIME_MS, "Eastmoor", 200, 226_000_000L),
                        entry(FIXED_TIME_MS - DAY_MS, "Northvale", 304, 2_000L),
                        entry(FIXED_TIME_MS - 2 * DAY_MS, "Northvale", 200, 41_000_000L),
                    ),
                ),
            ),
        )
    }

    @Test
    fun mapDataRegionStatesAndOldBox() = sheetGolden("settings_map_data_region_states") {
        mapData(
            MapDataUiState(
                loading = false,
                regions = listOf(
                    MapRegion("Eastmoor", 226_000_000L, FIXED_TIME_MS, id = "eastmoor"),
                    MapRegion(
                        "Northvale", 386_000_000L, id = "northvale", state = MapRegionState.DOWNLOADING, percent = 42,
                    ),
                    MapRegion("Southfold", 120_000_000L, id = "southfold", state = MapRegionState.WAITING, percent = 0),
                    MapRegion("2.0,1.0 to 4.0,3.0", 80_000_000L, id = "box-7", state = MapRegionState.OLD_BOX),
                ),
                lastState = DownloadState.OK,
                lastAtMs = FIXED_TIME_MS,
                log = RequestLog.Entries(listOf(entry(FIXED_TIME_MS, "Northvale", 200, 41_000_000L))),
            ),
        )
    }

    @Test
    fun mapDataAddListOpen() = sheetGolden("settings_map_data_add_open") {
        mapData(
            MapDataUiState(
                loading = false,
                regions = listOf(MapRegion("Eastmoor", 226_000_000L, FIXED_TIME_MS, id = "eastmoor")),
                available = listOf(
                    AvailableRegion("northvale", "Northvale", 386_000_000L),
                    AvailableRegion("southfold", "Southfold", 120_000_000L),
                ),
                addOpen = true,
                log = RequestLog.Entries(emptyList()),
            ),
        )
    }

    @Test
    fun mapDataAddListOpenWithoutAList() = sheetGolden("settings_map_data_add_open_no_list") {
        mapData(MapDataUiState(loading = false, addOpen = true, log = RequestLog.Entries(emptyList())))
    }

    @Test
    fun mapDataBoxesOnly() = sheetGolden("settings_map_data_boxes_only") {
        mapData(
            MapDataUiState(
                loading = false,
                boxes = listOf("Region one", "Region two"),
                log = RequestLog.Entries(listOf(entry(FIXED_TIME_MS, "Region one", 200, 12_000_000L))),
            ),
        )
    }

    @Test
    fun mapDataEmpty() = sheetGolden("settings_map_data_empty") {
        mapData(MapDataUiState(loading = false, log = RequestLog.Entries(emptyList())))
    }

    @Test
    fun mapDataBlockedAndFailed() = sheetGolden("settings_map_data_blocked_failed") {
        mapData(
            MapDataUiState(
                loading = false,
                log = RequestLog.Entries(
                    listOf(
                        entry(FIXED_TIME_MS, "Eastmoor", 503, 0L),
                        entry(FIXED_TIME_MS - DAY_MS, "Northvale", null, 0L, blockedReason = "host"),
                    ),
                ),
            ),
        )
    }

    @Test
    fun mapDataLogNotAvailable() = sheetGolden("settings_map_data_log_not_available") {
        mapData(MapDataUiState(loading = false, log = RequestLog.NotAvailable))
    }

    @Test
    fun mapDataLogUnknown() = sheetGolden("settings_map_data_log_unknown") {
        mapData(MapDataUiState(loading = false, log = RequestLog.Unknown))
    }

    private fun entry(
        tsMs: Long,
        region: String,
        status: Int?,
        bytes: Long,
        blockedReason: String? = null,
    ) = DownloadLogEntry(
        tsMs = tsMs,
        jobId = "job",
        purpose = "map",
        host = "maps.example.org",
        path = "/regions/$region.pmtiles",
        bytesIn = bytes,
        status = status,
        regionBox = region,
        blockedReason = blockedReason,
    )

    private companion object {
        const val SHEET_HEIGHT = 1100
        const val FIXED_TIME_MS = 1_764_511_200_000L
        const val DAY_MS = 86_400_000L

        val NAVIGATION = SettingsNavigation(
            onBack = {},
            onNotifications = {},
            onExport = {},
            onHealth = {},
            onResearch = {},
            onHowItWorks = {},
            onLegend = {},
            onHelpPages = {},
            onCannotSee = {},
        )

        /** The Settings screen of a build with every optional source bound. */
        val FULL = SettingsUiState(
            loading = false,
            frequency = AlertFrequencyChoice.BALANCED,
            monitoring = null,
            health = HealthSummary.Known(MonitoringState.LIVE, 0),
            deviceName = "Reference phone",
            versionName = "1.0",
            morningMinute = 8 * 60,
            research = false,
            storageBytes = 48_000_000L,
            mutedCount = 1,
            sheets = mapOf(
                SettingsSheetKey.HISTORY to "30 days",
                SettingsSheetKey.MAP_DATA to null,
                SettingsSheetKey.PINNED_DATA to null,
                SettingsSheetKey.APP_LOCK to "On · relock after 1 min",
            ),
        )
    }
}
