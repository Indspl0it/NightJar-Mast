package dev.nightjar.mast.ui.design.component.glossary

import android.content.Context
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertWidthIsAtLeast
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.ui.design.theme.NjMastTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Glossary entries, lookup, the inline term and its sheet. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w390dp-h844dp-xxhdpi")
class GlossaryTermTest {
    @get:Rule
    val composeRule = createComposeRule()

    private val context: Context = ApplicationProvider.getApplicationContext()

    @Test
    fun everyEvidenceAndTowerTermHasAnEntry() {
        val terms = listOf(
            "RRC", "NAS", "PLMN", "MCC", "MNC", "TAC", "LAC", "ARFCN", "PCI", "BSIC", "TA",
            "EEA0", "EEA1", "EEA2", "EEA3", "A5", "SC=0", "SUCI", "IMSI", "IMEI",
        )
        terms.forEach { assertThat(GlossaryEntry.lookup(it)).isNotNull() }
        assertThat(GlossaryEntry.entries).hasSize(terms.size)
    }

    @Test
    fun everyEntryHasAShortFormAFullNameAndADefinition() {
        GlossaryEntry.entries.forEach { entry ->
            assertThat(context.getString(entry.term)).isNotEmpty()
            assertThat(context.getString(entry.fullName)).isNotEmpty()
            assertThat(context.getString(entry.definition)).isNotEmpty()
            assertThat(GlossaryEntry.lookup(context.getString(entry.term))).isEqualTo(entry)
        }
    }

    @Test
    fun lookupIgnoresCaseSpacesAndCipherSuffixes() {
        assertThat(GlossaryEntry.lookup(" rrc ")).isEqualTo(GlossaryEntry.RRC)
        assertThat(GlossaryEntry.lookup("A5/1")).isEqualTo(GlossaryEntry.A5)
        assertThat(GlossaryEntry.lookup("SC = 0")).isEqualTo(GlossaryEntry.SC0)
        assertThat(GlossaryEntry.lookup("eea2")).isEqualTo(GlossaryEntry.EEA2)
    }

    @Test
    fun unknownTermsHaveNoEntry() {
        assertThat(GlossaryEntry.lookup("")).isNull()
        assertThat(GlossaryEntry.lookup("   ")).isNull()
        assertThat(GlossaryEntry.lookup("A50")).isNull()
        assertThat(GlossaryEntry.lookup("GUTI")).isNull()
    }

    @Test
    fun aTapOpensTheSheetWithTheDefinitionAndCloseRemovesIt() {
        composeRule.setContent { NjMastTheme { GlossaryTerm(GlossaryEntry.TA) } }
        composeRule.onAllNodesWithTag(GLOSSARY_SHEET_TAG).assertCountEquals(0)
        composeRule.onNodeWithText("TA").performClick()
        composeRule.onNodeWithTag(GLOSSARY_SHEET_TAG).assertIsDisplayed()
        composeRule.onNodeWithText("Timing Advance").assertIsDisplayed()
        composeRule.onNodeWithText(context.getString(GlossaryEntry.TA.definition)).assertIsDisplayed()
        composeRule.onNodeWithText("Close").performClick()
        composeRule.onAllNodesWithTag(GLOSSARY_SHEET_TAG).assertCountEquals(0)
    }

    @Test
    fun customTextReplacesTheShortForm() {
        composeRule.setContent { NjMastTheme { GlossaryTerm(GlossaryEntry.A5, text = "A5/1") } }
        composeRule.onNodeWithText("A5/1").performClick()
        composeRule.onNodeWithText("A5 ciphers for 2G").assertIsDisplayed()
    }

    @Test
    fun aBlankCustomTextFallsBackToTheShortForm() {
        composeRule.setContent { NjMastTheme { GlossaryTerm(GlossaryEntry.MCC, text = "  ") } }
        composeRule.onNodeWithText("MCC").assertIsDisplayed()
    }
}
