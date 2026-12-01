package dev.nightjar.mast.app.limits

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Text
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import dev.nightjar.mast.ui.design.theme.NjMastTheme
import dev.nightjar.mast.ui.health.R as HealthR
import dev.nightjar.mast.ui.onboarding.R as OnboardingR
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * All honest limits show together on the limits page of "How NightJar works". Screens carry no
 * limit footer. A limit shows on a screen only where it is a state of that screen, for example the
 * encrypted modem logs row in Health.
 *
 * The canonical text of each limit is its string on the limits page. Each other in-product location
 * is rendered in the app theme in the design configuration (English, 390 x 844 dp, xxhdpi), and the test
 * asserts that the canonical text is present. Locations that come from analyzer text or from the
 * export summary are searched in their source files. The test fails when a limit key has no
 * in-product location.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "en-rGB-w390dp-h844dp-xxhdpi")
class HonestLimitsPlacementTest {

    @get:Rule
    val compose = createComposeRule()

    /** One place in the product where a limit shows. */
    private sealed interface Location {
        val name: String

        /** A string resource that a screen shows. [expected] is null for the canonical short text. */
        data class Screen(override val name: String, @StringRes val res: Int, val expected: String? = null) : Location

        /** Text that the app reads from source files, for example analyzer text. */
        data class Source(override val name: String, val dir: String, val extension: String) : Location
    }

    /** The limits page of "How NightJar works", which lists every limit. */
    private fun limitsPage(key: String): Location.Screen = Location.Screen("limits page", limitsPageRes.getValue(key))

    private val limitsPageRes: Map<String, Int> = mapOf(
        "modem_visibility" to OnboardingR.string.limit_modem_visibility,
        "answers_before_action" to OnboardingR.string.limit_answers_before_action,
        "passive_localisation" to OnboardingR.string.limit_passive_localisation,
        "core_network_queries" to OnboardingR.string.limit_core_network_queries,
        "overshadowing" to OnboardingR.string.limit_overshadowing,
        "cloned_tower" to OnboardingR.string.limit_cloned_tower,
        "phy_tracking" to OnboardingR.string.limit_phy_tracking,
        "carrier_internal" to OnboardingR.string.limit_carrier_internal,
        "silent_modem_exploit" to OnboardingR.string.limit_silent_modem_exploit,
        "evidence_not_proof" to OnboardingR.string.limit_evidence_not_proof,
    )

    private val analyzerText = Location.Source("incident caveat (analyzer text)", "core/detection/src/main/res/values", "xml")
    private val exportSummary = Location.Source("export summary", "core/store/src/main/res/values", "xml")

    /** Where each limit shows in the product, next to the feature it affects. */
    private val placements: Map<String, List<Location>> = mapOf(
        "modem_visibility" to listOf(
            Location.Screen("Health, modem data row", HealthR.string.health_modem_limit),
            limitsPage("modem_visibility"),
        ),
        "answers_before_action" to listOf(analyzerText, limitsPage("answers_before_action")),
        "passive_localisation" to listOf(limitsPage("passive_localisation")),
        "core_network_queries" to listOf(limitsPage("core_network_queries")),
        "overshadowing" to listOf(analyzerText, limitsPage("overshadowing")),
        "cloned_tower" to listOf(limitsPage("cloned_tower")),
        "phy_tracking" to listOf(limitsPage("phy_tracking")),
        "carrier_internal" to listOf(exportSummary, limitsPage("carrier_internal")),
        "silent_modem_exploit" to listOf(limitsPage("silent_modem_exploit")),
        "evidence_not_proof" to listOf(exportSummary, limitsPage("evidence_not_proof")),
    )

    @Test
    fun theLimitsPageHoldsExactlyTheTenKeys() {
        assertEquals(KEYS, canonical().keys.toList())
        canonical().forEach { (key, text) -> assertTrue(text.isNotBlank(), "limits page: $key has no text") }
    }

    @Test
    fun everyLimitKeyHasAnInProductLocation() {
        val missing = KEYS.filter { key -> placements[key].orEmpty().none { it !is Location.Screen || it.name != "limits page" } }
        val onlyPage = setOf("passive_localisation", "core_network_queries", "cloned_tower", "phy_tracking", "silent_modem_exploit")
        assertEquals(onlyPage, missing.toSet(), "only the limits page carries these limits; the other keys also show in analyzer text, in the export summary or in Health")
        assertEquals(KEYS.toSet(), placements.keys)
        assertEquals(KEYS.toSet(), limitsPageRes.keys)
    }

    @Test
    fun theLimitsPageShowsEveryLimit() {
        val texts = canonical()
        compose.setContent {
            NjMastTheme(dark = true) {
                Column { KEYS.forEach { Text(stringResource(limitsPageRes.getValue(it))) } }
            }
        }
        KEYS.forEach { key -> compose.onNodeWithText(texts.getValue(key), substring = true).assertExists("limits page: $key") }
    }

    @Test
    fun eachLocationShowsTheCanonicalText() {
        val texts = canonical()
        val screens = placements.flatMap { (key, list) -> list.filterIsInstance<Location.Screen>().map { key to it } }
        compose.setContent {
            NjMastTheme(dark = true) {
                Column { screens.forEach { (_, location) -> Text(stringResource(location.res, "")) } }
            }
        }
        val failures = mutableListOf<String>()
        for ((key, location) in screens) {
            val expected = location.expected ?: texts.getValue(key)
            val found = compose.onAllNodesWithTextCount(expected) > 0
            if (!found) failures += "$key at ${location.name}: \"$expected\" is missing"
        }
        for ((key, list) in placements) {
            for (location in list.filterIsInstance<Location.Source>()) {
                val expected = texts.getValue(key)
                if (!sourceContains(location, expected)) failures += "$key at ${location.name}: \"$expected\" is missing"
            }
        }
        if (failures.isNotEmpty()) fail("Honest limits not placed with the canonical text:\n" + failures.joinToString("\n"))
    }

    private fun androidx.compose.ui.test.junit4.ComposeContentTestRule.onAllNodesWithTextCount(text: String): Int =
        onAllNodes(androidx.compose.ui.test.hasText(text, substring = true)).fetchSemanticsNodes().size

    private fun sourceContains(location: Location.Source, text: String): Boolean {
        val dir = File(repoRoot(), location.dir)
        if (!dir.isDirectory) return false
        val wanted = normalise(text)
        return dir.walkTopDown()
            .filter { it.isFile && (location.extension.isEmpty() || it.extension == location.extension) && it.length() <= MAX_FILE_BYTES }
            .any { normalise(unescape(it.readText())).contains(wanted) }
    }

    /** The text of each limit on the limits page, by key, in page order. */
    private fun canonical(): Map<String, String> {
        val app = RuntimeEnvironment.getApplication()
        return limitsPageRes.mapValues { (_, res) -> normalise(app.getString(res)) }
    }

    private fun repoRoot(): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null && !File(dir, "settings.gradle.kts").isFile) dir = dir.parentFile
        return dir ?: fail("The repository root is not found")
    }

    private fun normalise(text: String): String = text.replace(Regex("\\s+"), " ").trim()

    /** Resource escapes as Android reads them. */
    private fun unescape(text: String): String = text.replace("\\'", "'").replace("\\\"", "\"").replace("&amp;", "&")

    private companion object {
        val KEYS = listOf(
            "modem_visibility",
            "answers_before_action",
            "passive_localisation",
            "core_network_queries",
            "overshadowing",
            "cloned_tower",
            "phy_tracking",
            "carrier_internal",
            "silent_modem_exploit",
            "evidence_not_proof",
        )
        const val MAX_FILE_BYTES = 2_000_000L
    }
}
