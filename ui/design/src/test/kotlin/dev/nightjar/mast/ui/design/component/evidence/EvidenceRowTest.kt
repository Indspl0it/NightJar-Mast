package dev.nightjar.mast.ui.design.component.evidence

import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.LayoutDirection
import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.ui.design.theme.NjMastTheme
import java.time.ZoneOffset
import java.util.Locale
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** What the evidence rows show and what TalkBack reads, for known and unknown event types. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w390dp-h844dp-xxhdpi")
class EvidenceRowTest {
    @get:Rule
    val composeRule = createComposeRule()

    /* 2026-11-22 14:02:05.640 UTC, a synthetic time. */
    private val at = 1_795_356_125_640L
    private val format = EvidenceFormat(Locale.US, ZoneOffset.UTC, is24Hour = true)

    private fun show(rtl: Boolean = false, content: @Composable () -> Unit) {
        composeRule.setContent {
            NjMastTheme {
                val direction = if (rtl) LayoutDirection.Rtl else LayoutDirection.Ltr
                CompositionLocalProvider(LocalLayoutDirection provides direction) { content() }
            }
        }
    }

    private fun mergedTextContains(text: String) = SemanticsMatcher("merged text contains \"$text\"") { node ->
        node.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text.contains(text) } ||
            node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().any { it.contains(text) }
    }

    @Test
    fun anUnknownEventTypeRendersKeyValueRows() {
        val event = EvidenceEvent(
            type = "paging_storm_v9",
            atMillis = at,
            layer = "LTE RRC",
            sizeBytes = 18,
            fields = listOf(EvidenceField("cause", "other"), EvidenceField("count", null)),
        )
        show { EvidenceRow(event, format = format) }
        composeRule.onNodeWithText("Other modem event", useUnmergedTree = true).assertIsDisplayed()
        composeRule.onNodeWithTag(EVIDENCE_FIELDS_TAG, useUnmergedTree = true).assertIsDisplayed()
        composeRule.onNodeWithText("Event type", useUnmergedTree = true).assertIsDisplayed()
        composeRule.onNodeWithText("paging_storm_v9", useUnmergedTree = true).assertIsDisplayed()
        composeRule.onNodeWithText("cause", useUnmergedTree = true).assertIsDisplayed()
        composeRule.onNodeWithText("other", useUnmergedTree = true).assertIsDisplayed()
        composeRule.onNodeWithText("count", useUnmergedTree = true).assertIsDisplayed()
        composeRule.onNodeWithText("Unknown", useUnmergedTree = true).assertIsDisplayed()
        composeRule.onNodeWithText("14:02:05.640", useUnmergedTree = true).assertIsDisplayed()
        composeRule.onNodeWithText("LTE RRC", useUnmergedTree = true).assertIsDisplayed()
        composeRule.onNodeWithText("18 B", useUnmergedTree = true).assertIsDisplayed()
    }

    @Test
    fun theKeyValueRendererMasksIdentitiesAndCountsHiddenFields() {
        val fields = listOf(EvidenceField("imsi", "001010000000001")) +
            (1..MAX_EVIDENCE_FIELDS + 1).map { EvidenceField("f$it", "v$it") }
        show { EvidenceRow(EvidenceEvent(type = "x", atMillis = at, fields = fields), format = format) }
        composeRule.onNodeWithText("***...0001", useUnmergedTree = true).assertIsDisplayed()
        composeRule.onAllNodesWithText("001010000000001", substring = true, useUnmergedTree = true).assertCountEquals(0)
        composeRule.onNodeWithText("And 2 more fields", useUnmergedTree = true).assertIsDisplayed()
    }

    @Test
    fun knownTypesShowTheDesignMessageNames() {
        val events = listOf(
            EvidenceEvent(EvidenceEventTypes.RRC_RELEASE, at, layer = "LTE RRC", sizeBytes = 18),
            EvidenceEvent(EvidenceEventTypes.LOCATION_UPDATE, at, layer = "GSM MM", sizeBytes = 21),
            EvidenceEvent(
                EvidenceEventTypes.IDENTITY_REQUEST,
                at,
                layer = "GSM MM",
                fields = listOf(EvidenceField(EvidenceFieldKeys.IDENTITY_TYPE, "IMSI")),
            ),
            EvidenceEvent(EvidenceEventTypes.IDENTITY_RESPONSE, at, layer = "GSM MM", sizeBytes = 11),
            EvidenceEvent(
                EvidenceEventTypes.CIPHER_MODE_COMMAND,
                at,
                layer = "GSM RR",
                fields = listOf(EvidenceField(EvidenceFieldKeys.ALGORITHM, "SC=0")),
            ),
            EvidenceEvent(EvidenceEventTypes.POLICY_ACTION, at, label = "2G disabled by NightJar"),
        )
        show { Column { events.forEach { EvidenceRow(it, format = format) } } }
        listOf(
            "RRC Connection Release",
            "Location Updating Request",
            "Identity Request · IMSI",
            "Identity Response",
            "Ciphering Mode Command",
            "SC=0",
            "2G disabled by NightJar",
            "Policy",
        ).forEach { composeRule.onNodeWithText(it, useUnmergedTree = true).assertIsDisplayed() }
        composeRule.onAllNodesWithText("GSM RR", useUnmergedTree = true).assertCountEquals(1)
        composeRule.onAllNodesWithText("GSM MM", useUnmergedTree = true).assertCountEquals(3)
        composeRule.onAllNodesWithText("14:02:05.640", useUnmergedTree = true).assertCountEquals(events.size)
    }

    @Test
    fun theIdentityResponseNeverShowsTheIdentityValue() {
        val event = EvidenceEvent(
            EvidenceEventTypes.IDENTITY_RESPONSE,
            at,
            fields = listOf(EvidenceField("imsi", "001010000000001")),
        )
        show { EvidenceRow(event, format = format) }
        composeRule.onAllNodesWithText("0001", substring = true, useUnmergedTree = true).assertCountEquals(0)
    }

    @Test
    fun theIdentityResponseIgnoresItsLabel() {
        val event = EvidenceEvent(
            EvidenceEventTypes.IDENTITY_RESPONSE,
            at,
            label = "Identity response 001010000000001",
        )
        show { EvidenceRow(event, format = format) }
        composeRule.onNodeWithText("Identity Response", useUnmergedTree = true).assertIsDisplayed()
        composeRule.onAllNodesWithText("0001", substring = true, useUnmergedTree = true).assertCountEquals(0)
    }

    @Test
    fun labelsOfEveryRendererShowIdentityRunsMasked() {
        val label = "Seen 001010000000001"
        val types = defaultEvidenceRenderers.keys.filter { it != EvidenceEventTypes.IDENTITY_RESPONSE } + "unknown_type"
        show {
            Column {
                types.forEach { EvidenceRow(EvidenceEvent(it, at, label = label), format = format) }
            }
        }
        composeRule.onAllNodesWithText("Seen ***...0001", useUnmergedTree = true).assertCountEquals(types.size)
        composeRule.onAllNodesWithText("001010000000001", substring = true, useUnmergedTree = true)
            .assertCountEquals(0)
    }

    @Test
    fun neutralKeysHoldingAnImsiShowItMasked() {
        val event = EvidenceEvent(
            type = "raw_dump",
            atMillis = at,
            fields = listOf(EvidenceField("data", "001010000000001"), EvidenceField("payload", "x 001010000000001")),
        )
        show { EvidenceRow(event, format = format) }
        composeRule.onNodeWithText("***...0001", useUnmergedTree = true).assertIsDisplayed()
        composeRule.onNodeWithText("x ***...0001", useUnmergedTree = true).assertIsDisplayed()
        composeRule.onAllNodesWithText("001010000000001", substring = true, useUnmergedTree = true)
            .assertCountEquals(0)
    }

    @Test
    fun anAbsentTimeSaysTimeUnknownAndAbsentPartsAreLeftOut() {
        listOf(null, 0L, -5L).forEach { time ->
            assertThat(format.time(time)).isNull()
        }
        assertThat(format.bytes(-1)).isNull()
        assertThat(format.bytes(null)).isNull()
        show { EvidenceRow(EvidenceEvent(EvidenceEventTypes.RRC_RELEASE, atMillis = null), format = format) }
        composeRule.onNodeWithText("Time unknown", useUnmergedTree = true).assertIsDisplayed()
    }

    @Test
    fun aTimeOutOfRangeIsUnknownAndDoesNotThrow() {
        assertThat(format.time(Long.MAX_VALUE)).isNull()
        // The last millisecond of year 9999 UTC still shows. The next one is out of range.
        assertThat(format.time(253_402_300_799_999L)).isNotNull()
        assertThat(format.time(253_402_300_800_000L)).isNull()
    }

    @Test
    fun twelveHourClocksKeepMilliseconds() {
        val twelve = EvidenceFormat(Locale.US, ZoneOffset.UTC, is24Hour = false)
        // ICU puts a narrow no-break space or a no-break space before the day period. Compare plain spaces.
        val shown = twelve.time(at)?.replace(Char(0x202F), ' ')?.replace(Char(0x00A0), ' ')
        assertThat(shown).isEqualTo("2:02:05.640 PM")
    }

    @Test
    fun talkBackReadsTheDirectionTitleAndTheKeyEventState() {
        val event = EvidenceEvent(
            EvidenceEventTypes.CIPHER_MODE_COMMAND,
            at,
            layer = "GSM RR",
            fields = listOf(EvidenceField(EvidenceFieldKeys.ALGORITHM, "SC=0")),
            highlighted = true,
        )
        show { EvidenceRow(event, format = format) }
        composeRule.onNodeWithTag(EVIDENCE_ROW_TAG)
            .assert(mergedTextContains("From the network"))
            .assert(mergedTextContains("Ciphering Mode Command"))
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Key event of this incident"))
            .assert(mergedTextContains("GSM RR"))
            .assert(mergedTextContains("SC=0"))
    }

    @Test
    fun aRowThatIsNotTheKeyEventHasNoKeyEventState() {
        show { EvidenceRow(EvidenceEvent(EvidenceEventTypes.RRC_RELEASE, at), format = format) }
        composeRule.onNodeWithTag(EVIDENCE_ROW_TAG)
            .assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.StateDescription))
    }

    @Test
    fun aDecodedLabelReplacesTheDefaultTitle() {
        show {
            EvidenceRow(
                EvidenceEvent(EvidenceEventTypes.LOCATION_UPDATE, at, label = "Tracking Area Update Request"),
                format = format,
            )
        }
        composeRule.onNodeWithText("Tracking Area Update Request", useUnmergedTree = true).assertIsDisplayed()
    }
}
