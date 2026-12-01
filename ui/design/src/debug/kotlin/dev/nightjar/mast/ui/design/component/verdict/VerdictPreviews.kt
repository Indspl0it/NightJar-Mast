package dev.nightjar.mast.ui.design.component.verdict

import android.content.res.Configuration
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.tooling.preview.Preview
import dev.nightjar.mast.ui.design.chart.core.ChartNetworkType
import dev.nightjar.mast.ui.design.component.kit.NjCard
import dev.nightjar.mast.ui.design.component.kit.NjDelta
import dev.nightjar.mast.ui.design.component.kit.NjDeltaDirection
import dev.nightjar.mast.ui.design.theme.NjMastTheme

/*
 * Previews of every verdict and status component, dark and light, at the 390 dp design width. Labels the
 * components own (verdict words, check states, encryption, strengths, caveat heading,
 * not-measured line) come from strings_verdict.xml. Check, reason and tile text belongs to the feature
 * modules, so the previews use synthetic sample text for it.
 */

private const val PREVIEW_WIDTH = 390

private val previewSpark = listOf(3f, 3.2f, 3.1f, 3.6f, 3.4f, 3.9f, 4.1f, 3.8f, 4.2f, 4.4f)

@Composable
private fun VerdictPreviewHost(dark: Boolean, content: @Composable () -> Unit) {
    NjMastTheme(dark = dark) {
        Box(
            modifier = Modifier
                .background(NjMastTheme.colors.bg)
                .padding(NjMastTheme.spacing.screenSide),
        ) { content() }
    }
}

@Composable
private fun SampleHeroes() {
    Column(verticalArrangement = Arrangement.spacedBy(NjMastTheme.spacing.xl)) {
        VerdictHero(
            verdict = VerdictLevel.LikelyAttack,
            monitoring = Monitoring.Live,
            checks = listOf(CheckStatus.Flagged(VerdictLevel.LikelyAttack), CheckStatus.Clear),
            sentence = "SIM 1 · Encryption off 14:01 · 2G blocked 14:03",
            action = HeroAction("See what happened") {},
            animate = false,
        )
        VerdictHero(
            verdict = null,
            monitoring = Monitoring.Degraded,
            checks = listOf(CheckStatus.Clear, CheckStatus.NotSeen),
            sentence = "Modem log off. Paging not visible.",
            animate = false,
        )
    }
}

@Composable
private fun SampleTagsAndChecks() {
    Column(verticalArrangement = Arrangement.spacedBy(NjMastTheme.spacing.l)) {
        Row(horizontalArrangement = Arrangement.spacedBy(NjMastTheme.spacing.s)) {
            // A blank text shows the verdict word from strings_verdict.xml.
            VerdictTag(VerdictLevel.LikelyAttack, "")
            VerdictTag(VerdictLevel.WorthALook, "")
        }
        CheckList(
            items = listOf(
                CheckItem("Encryption", "Off for 3 min on SIM 1", CheckStatus.Flagged(VerdictLevel.LikelyAttack), onClick = {}),
                CheckItem("Network type", "5G to 2G at 14:02", CheckStatus.Flagged(VerdictLevel.WorthALook), onClick = {}),
                CheckItem("Paging", "Modem data is off", CheckStatus.NotSeen),
                CheckItem("Identity requests", "None today", CheckStatus.Clear, onClick = {}),
            ),
        )
    }
}

@Composable
private fun SampleSims() {
    Column(verticalArrangement = Arrangement.spacedBy(NjMastTheme.spacing.m)) {
        Row(horizontalArrangement = Arrangement.spacedBy(NjMastTheme.spacing.m)) {
            SimRow(1, "Carrier A", ChartNetworkType.FiveG, previewSpark, Encryption.Encrypted, Modifier.weight(1f))
            SimRow(2, "Carrier B", null, emptyList(), Encryption.Unknown, Modifier.weight(1f))
        }
    }
}

@Composable
private fun SampleReasonsAndTiles() {
    Column(verticalArrangement = Arrangement.spacedBy(NjMastTheme.spacing.m)) {
        NjCard(flush = true) {
            ReasonRow("Encryption switched off", "Networks almost never do this", Strength.Strong)
            ReasonRow("New cell", "Common for new cells", Strength.Weak)
            LowersConcernRow("Known cell", "Used most days")
        }
        CaveatCard("A new cell alone is normal. Encryption off is not.")
        Row(horizontalArrangement = Arrangement.spacedBy(NjMastTheme.spacing.m)) {
            MetricTile(
                label = "Restarts this week",
                value = "1",
                unit = null,
                trend = NjDelta(NjDeltaDirection.Down, "2"),
                icon = "restart_alt",
                modifier = Modifier.weight(1f),
            )
            MetricTile(
                label = "Paging rate",
                value = null,
                unit = null,
                trend = null,
                icon = "sensors",
                notMeasuredReason = "Needs modem data.",
                modifier = Modifier.weight(1f),
            )
        }
    }
}

@Preview(name = "Verdict heroes dark", widthDp = PREVIEW_WIDTH, uiMode = Configuration.UI_MODE_NIGHT_YES)
@Composable
private fun HeroesDarkPreview() = VerdictPreviewHost(dark = true) { SampleHeroes() }

@Preview(name = "Verdict heroes light", widthDp = PREVIEW_WIDTH)
@Composable
private fun HeroesLightPreview() = VerdictPreviewHost(dark = false) { SampleHeroes() }

@Preview(name = "Tags and checks dark", widthDp = PREVIEW_WIDTH, uiMode = Configuration.UI_MODE_NIGHT_YES)
@Composable
private fun TagsChecksDarkPreview() = VerdictPreviewHost(dark = true) { SampleTagsAndChecks() }

@Preview(name = "Tags and checks light", widthDp = PREVIEW_WIDTH)
@Composable
private fun TagsChecksLightPreview() = VerdictPreviewHost(dark = false) { SampleTagsAndChecks() }

@Preview(name = "SIM rows dark", widthDp = PREVIEW_WIDTH, uiMode = Configuration.UI_MODE_NIGHT_YES)
@Composable
private fun SimRowsDarkPreview() = VerdictPreviewHost(dark = true) { SampleSims() }

@Preview(name = "SIM rows light", widthDp = PREVIEW_WIDTH)
@Composable
private fun SimRowsLightPreview() = VerdictPreviewHost(dark = false) { SampleSims() }

@Preview(name = "Reasons and tiles dark", widthDp = PREVIEW_WIDTH, uiMode = Configuration.UI_MODE_NIGHT_YES)
@Composable
private fun ReasonsTilesDarkPreview() = VerdictPreviewHost(dark = true) { SampleReasonsAndTiles() }

@Preview(name = "Reasons and tiles light", widthDp = PREVIEW_WIDTH)
@Composable
private fun ReasonsTilesLightPreview() = VerdictPreviewHost(dark = false) { SampleReasonsAndTiles() }
