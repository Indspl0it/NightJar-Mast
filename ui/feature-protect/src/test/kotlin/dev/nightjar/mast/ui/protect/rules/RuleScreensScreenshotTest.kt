package dev.nightjar.mast.ui.protect.rules

import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.dp
import dev.nightjar.mast.core.api.feature.StringRef
import dev.nightjar.mast.core.api.model.policy.Level
import dev.nightjar.mast.ui.design.test.NjScreenshotRule
import dev.nightjar.mast.ui.protect.home.vm.ShieldAvailability
import dev.nightjar.mast.ui.protect.rules.attack.AIRPLANE_ON_ATTACK
import dev.nightjar.mast.ui.protect.rules.attack.AttackRulesScreen
import dev.nightjar.mast.ui.protect.rules.attack.AttackRulesUiState
import dev.nightjar.mast.ui.protect.rules.attack.LOCKDOWN_ON_ATTACK
import dev.nightjar.mast.ui.protect.rules.attack.VALUE_AUTO
import dev.nightjar.mast.ui.protect.rules.attack.VALUE_OFF
import dev.nightjar.mast.ui.protect.rules.attack.VALUE_ON
import dev.nightjar.mast.ui.protect.rules.modem.ModemBackup
import dev.nightjar.mast.ui.protect.rules.modem.ModemRuleItem
import dev.nightjar.mast.ui.protect.rules.modem.ModemRulesScreen
import dev.nightjar.mast.ui.protect.rules.modem.ModemRulesUiState
import dev.nightjar.mast.ui.protect.rules.overrides.OverrideRuleRow
import dev.nightjar.mast.ui.protect.rules.overrides.OverrideRulesState
import dev.nightjar.mast.ui.protect.rules.places.City
import dev.nightjar.mast.ui.protect.rules.places.CityArea
import dev.nightjar.mast.ui.protect.rules.places.CityPicker
import dev.nightjar.mast.ui.protect.rules.places.PlaceEditor
import dev.nightjar.mast.ui.protect.rules.places.PlaceRow
import dev.nightjar.mast.ui.protect.rules.places.PlacesActions
import dev.nightjar.mast.ui.protect.rules.places.PlacesRulesScreen
import dev.nightjar.mast.ui.protect.rules.places.PlacesRulesUiState
import dev.nightjar.mast.ui.protect.rules.places.TriggerRowState
import dev.nightjar.mast.ui.protect.rules.schedule.ScheduleActions
import dev.nightjar.mast.ui.protect.rules.schedule.ScheduleEditor
import dev.nightjar.mast.ui.protect.rules.schedule.ScheduleRow
import dev.nightjar.mast.ui.protect.rules.schedule.ScheduleRulesScreen
import dev.nightjar.mast.ui.protect.rules.schedule.ScheduleRulesUiState
import dev.nightjar.mast.ui.protect.rules.wifi.VOWIFI_ALLOWED
import dev.nightjar.mast.ui.protect.rules.wifi.VOWIFI_FAMILIAR_ONLY
import dev.nightjar.mast.ui.protect.rules.wifi.VOWIFI_FEATURE
import dev.nightjar.mast.ui.protect.rules.wifi.VOWIFI_OFF
import dev.nightjar.mast.ui.protect.rules.wifi.WifiNow
import dev.nightjar.mast.ui.protect.rules.wifi.WifiRulesScreen
import dev.nightjar.mast.ui.protect.rules.wifi.WifiCounts
import dev.nightjar.mast.ui.protect.rules.wifi.WifiRulesUiState
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.time.DayOfWeek

/**
 * Goldens of the rule screens of Protect: modem rules, places rules and the screen of a rule destination
 * that is not built yet. Each is in the shared matrix (dark and light).
 *
 * The states are synthetic. No backup time is shown, so the images do not depend on the time zone.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "en-rGB-w390dp-h1400dp-xxhdpi")
class RuleScreensScreenshotTest {
    @get:Rule val screenshots = NjScreenshotRule()

    private fun golden(name: String, content: @Composable () -> Unit) =
        screenshots.njScreenshot(name, height = 1400.dp) { content() }

    @Test
    fun modemRules() = golden("rules_modem") {
        ModemRulesScreen(
            state = MODEM_STATE,
            providers = emptyList(),
            onBack = {},
            onOpenBackup = {},
            onOpenFeature = {},
        )
    }

    @Test
    fun modemRulesLoading() = golden("rules_modem_loading") {
        ModemRulesScreen(
            state = ModemRulesUiState(),
            providers = emptyList(),
            onBack = {},
            onOpenBackup = {},
            onOpenFeature = {},
        )
    }

    @Test
    fun placesRules() = golden("rules_places") {
        PlacesRulesScreen(state = PLACES_STATE, onBack = {}, actions = PlacesActions())
    }

    @Test
    fun placesRulesOutside() = golden("rules_places_outside") {
        PlacesRulesScreen(
            state = PLACES_STATE.copy(placeState = TriggerRowState.Waiting, hereLevel = null),
            onBack = {},
            actions = PlacesActions(),
        )
    }

    @Test
    fun placesRulesEmpty() = golden("rules_places_empty") {
        PlacesRulesScreen(
            state = PlacesRulesUiState(placeState = TriggerRowState.NotSetUp, places = emptyList()),
            onBack = {},
            actions = PlacesActions(),
        )
    }

    @Test
    fun placesRulesWithoutStore() = golden("rules_places_no_store") {
        PlacesRulesScreen(state = PlacesRulesUiState(), onBack = {}, actions = PlacesActions())
    }

    @Test
    fun placesRulesWithCities() = golden("rules_places_cities") {
        PlacesRulesScreen(state = CITY_PLACES_STATE, onBack = {}, actions = PlacesActions())
    }

    @Test
    fun placesRulesCitySearchLoading() = golden("rules_places_city_loading") {
        PlacesRulesScreen(
            state = CITY_PLACES_STATE.copy(cityPicker = CityPicker(loading = true)),
            onBack = {},
            actions = PlacesActions(),
        )
    }

    @Test
    fun placesRulesCitySearchUnavailable() = golden("rules_places_city_unavailable") {
        PlacesRulesScreen(
            state = CITY_PLACES_STATE.copy(cityPicker = CityPicker(loading = false, unavailable = true)),
            onBack = {},
            actions = PlacesActions(),
        )
    }

    @Test
    fun placesRulesCitySearchNoResult() = golden("rules_places_city_none") {
        PlacesRulesScreen(
            state = CITY_PLACES_STATE.copy(cityPicker = CityPicker(query = "Atlantis", loading = false)),
            onBack = {},
            actions = PlacesActions(),
        )
    }

    @Test
    fun placesRulesCitySearchResults() = golden("rules_places_city_results") {
        PlacesRulesScreen(
            state = CITY_PLACES_STATE.copy(
                cityPicker = CityPicker(
                    query = "Hyd",
                    loading = false,
                    results = listOf(HYDERABAD, SINDH),
                    selected = HYDERABAD,
                    area = CityArea.Radius(15_000),
                    level = Level.LOCKDOWN,
                ),
            ),
            onBack = {},
            actions = PlacesActions(),
        )
    }

    @Test
    fun placesRulesCitySearchWithBoundary() = golden("rules_places_city_boundary") {
        PlacesRulesScreen(
            state = CITY_PLACES_STATE.copy(
                cityPicker = CityPicker(
                    query = "Hyd",
                    loading = false,
                    results = listOf(HYDERABAD, SINDH),
                    selected = HYDERABAD,
                    boundaryAvailable = true,
                    area = CityArea.Boundary,
                    level = Level.LOCKDOWN,
                ),
            ),
            onBack = {},
            actions = PlacesActions(),
        )
    }

    @Test
    fun placesRulesCitySearchSaving() = golden("rules_places_city_saving") {
        PlacesRulesScreen(
            state = CITY_PLACES_STATE.copy(
                cityPicker = CityPicker(
                    query = "Pune",
                    loading = false,
                    results = listOf(PUNE),
                    selected = PUNE,
                    area = CityArea.Radius(15_000),
                    saving = true,
                ),
            ),
            onBack = {},
            actions = PlacesActions(),
        )
    }

    @Test
    fun placesRulesEditor() = golden("rules_places_editor") {
        PlacesRulesScreen(
            state = PLACES_STATE.copy(editor = PlaceEditor("place-1", 1, Level.GUARD, 500, enabled = true, name = "Home")),
            onBack = {},
            actions = PlacesActions(),
        )
    }

    @Test
    fun placesRulesSaving() = golden("rules_places_saving") {
        PlacesRulesScreen(
            state = PLACES_STATE.copy(
                editor = PlaceEditor("place-1", 1, Level.GUARD, 500, enabled = true),
                saving = true,
            ),
            onBack = {},
            actions = PlacesActions(),
        )
    }

    @Test
    fun attackRules() = golden("rules_attack") {
        AttackRulesScreen(state = ATTACK_STATE, onBack = {}, onChoice = { _, _ -> })
    }

    @Test
    fun attackRulesNotRead() = golden("rules_attack_not_read") {
        AttackRulesScreen(state = AttackRulesUiState(), onBack = {}, onChoice = { _, _ -> })
    }

    @Test
    fun attackRulesSaving() = golden("rules_attack_saving") {
        AttackRulesScreen(
            state = ATTACK_STATE.copy(rules = ATTACK_STATE.rules.copy(saving = setOf(LOCKDOWN_ON_ATTACK))),
            onBack = {},
            onChoice = { _, _ -> },
        )
    }

    @Test
    fun wifiRules() = golden("rules_wifi") {
        WifiRulesScreen(state = WIFI_STATE.copy(counts = WifiCounts(familiar = 3, seenNew = 12)), onBack = {}, onChoice = { _, _ -> })
    }

    @Test
    fun wifiRulesCountsNotReadable() = golden("rules_wifi_counts_not_readable") {
        WifiRulesScreen(state = WIFI_STATE.copy(countsUnreadable = true), onBack = {}, onChoice = { _, _ -> })
    }

    @Test
    fun wifiRulesNotRead() = golden("rules_wifi_not_read") {
        WifiRulesScreen(state = WifiRulesUiState(), onBack = {}, onChoice = { _, _ -> })
    }

    @Test
    fun scheduleRulesWithEditor() = golden("rules_schedule") {
        ScheduleRulesScreen(state = SCHEDULE_STATE, onBack = {}, actions = ScheduleActions())
    }

    @Test
    fun scheduleRulesEmpty() = golden("rules_schedule_empty") {
        ScheduleRulesScreen(
            state = SCHEDULE_STATE.copy(schedules = emptyList(), editor = null),
            onBack = {},
            actions = ScheduleActions(),
        )
    }

    @Test
    fun scheduleRulesNewWindow() = golden("rules_schedule_new") {
        ScheduleRulesScreen(
            state = SCHEDULE_STATE.copy(
                editor = ScheduleEditor(
                    id = null,
                    number = null,
                    days = setOf(DayOfWeek.MONDAY, DayOfWeek.TUESDAY, DayOfWeek.WEDNESDAY, DayOfWeek.THURSDAY, DayOfWeek.FRIDAY),
                    startMinute = 22 * 60,
                    endMinute = 7 * 60,
                    level = Level.LOCKDOWN,
                    enabled = true,
                ),
            ),
            onBack = {},
            actions = ScheduleActions(),
        )
    }

    @Test
    fun scheduleRulesDefaultUnknown() = golden("rules_schedule_default_unknown") {
        ScheduleRulesScreen(
            state = SCHEDULE_STATE.copy(defaultLevel = null, editor = null),
            onBack = {},
            actions = ScheduleActions(),
        )
    }

    @Test
    fun scheduleRulesWithoutStore() = golden("rules_schedule_no_store") {
        ScheduleRulesScreen(state = ScheduleRulesUiState(), onBack = {}, actions = ScheduleActions())
    }

    private companion object {
        /** Row texts of this module, so the rows show real text and not the feature ID. */
        fun row(id: String, key: String, availability: ShieldAvailability, on: Boolean, restart: Boolean = false) =
            ModemRuleItem(
                featureId = id,
                title = StringRef("@string/$key"),
                summary = StringRef("@string/${key}_sub"),
                restartRequired = restart,
                availability = availability,
                on = on,
            )

        val MODEM_STATE = ModemRulesUiState(
            loading = false,
            hardening = listOf(
                row(
                    "hardening_one",
                    "rules_attack_lockdown",
                    ShieldAvailability.AVAILABLE,
                    on = true,
                    restart = true,
                ),
                row(
                    "hardening_two",
                    "rules_attack_airplane",
                    ShieldAvailability.NOT_ON_THIS_PHONE,
                    on = false,
                ),
            ),
            moreShields = listOf(
                row("shield_one", "rules_attack_lockdown_changes", ShieldAvailability.NOT_AVAILABLE_YET, on = false),
            ),
            backup = ModemBackup.None,
        )

        val ATTACK_STATE = AttackRulesUiState(
            rules = OverrideRulesState(
                rows = listOf(
                    OverrideRuleRow(
                        LOCKDOWN_ON_ATTACK,
                        listOf(VALUE_ON, VALUE_OFF),
                        selected = VALUE_ON,
                        known = true,
                    ),
                    OverrideRuleRow(
                        AIRPLANE_ON_ATTACK,
                        listOf(VALUE_AUTO, VALUE_OFF),
                        selected = VALUE_OFF,
                        known = true,
                    ),
                ),
            ),
        )

        val WIFI_STATE = WifiRulesUiState(
            now = WifiNow.FAMILIAR,
            rules = OverrideRulesState(
                rows = listOf(
                    OverrideRuleRow(
                        VOWIFI_FEATURE,
                        listOf(null, VOWIFI_FAMILIAR_ONLY, VOWIFI_ALLOWED, VOWIFI_OFF),
                        selected = VOWIFI_FAMILIAR_ONLY,
                        known = true,
                    ),
                ),
            ),
        )

        val SCHEDULE_STATE = ScheduleRulesUiState(
            schedules = listOf(
                ScheduleRow(
                    id = "s-1",
                    number = 1,
                    days = DayOfWeek.entries.toSet(),
                    startMinute = 23 * 60,
                    endMinute = 6 * 60,
                    level = Level.LOCKDOWN,
                    enabled = true,
                ),
                ScheduleRow(
                    id = "s-2",
                    number = 2,
                    days = setOf(DayOfWeek.SATURDAY, DayOfWeek.SUNDAY),
                    startMinute = 9 * 60,
                    endMinute = 18 * 60,
                    level = Level.WATCH,
                    enabled = true,
                ),
            ),
            editor = ScheduleEditor(
                id = "s-1",
                number = 1,
                days = DayOfWeek.entries.toSet(),
                startMinute = 23 * 60,
                endMinute = 6 * 60,
                level = Level.LOCKDOWN,
                enabled = true,
            ),
            defaultLevel = Level.GUARD,
            today = DayOfWeek.WEDNESDAY,
            nowMinute = 14 * 60 + 2,
        )

        val HYDERABAD = City("Hyderabad", "Telangana", "India", 17.384, 78.456, 6_993_262L)
        val SINDH = City("Hyderabad", "Sindh", "Pakistan", 25.397, 68.377, 1_921_275L)
        val PUNE = City("Pune", "Maharashtra", "India", 18.520, 73.855, 3_124_458L)

        /** Four places as the mockup shows them: two cities (one with a boundary), a home and an office. Synthetic centres. */
        val CITY_PLACES_STATE = PlacesRulesUiState(
            placeState = TriggerRowState.Active,
            hereLevel = Level.GUARD,
            defaultLevel = Level.WATCH,
            activeId = "place-1",
            places = listOf(
                PlaceRow("place-1", 1, Level.GUARD, 15_000, enabled = true, name = "Pune", lat = 18.52, lon = 73.855, city = true),
                PlaceRow("place-2", 2, Level.LOCKDOWN, 25_000, enabled = true, name = "Hyderabad", lat = 17.384, lon = 78.456, city = true, outlined = true),
                PlaceRow("place-3", 3, Level.WATCH, 250, enabled = true, name = "Home", lat = 12.9716, lon = 77.5946),
                PlaceRow("place-4", 4, Level.WATCH, 500, enabled = false, name = "Office", lat = 12.979, lon = 77.601),
            ),
        )

        val PLACES_STATE = PlacesRulesUiState(
            placeState = TriggerRowState.Active,
            hereLevel = null,
            defaultLevel = Level.GUARD,
            // Synthetic centres. With two places on, the screen does not guess which one holds the phone.
            places = listOf(
                PlaceRow("place-1", 1, Level.GUARD, 500, enabled = true, name = "Home", lat = 12.9716, lon = 77.5946),
                PlaceRow("place-2", 2, Level.LOCKDOWN, 250, enabled = true, name = "Office", lat = 12.9790, lon = 77.6010),
            ),
        )
    }
}
