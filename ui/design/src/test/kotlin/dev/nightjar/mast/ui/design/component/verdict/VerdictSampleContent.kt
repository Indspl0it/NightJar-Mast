package dev.nightjar.mast.ui.design.component.verdict

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.nightjar.mast.ui.design.chart.core.ChartNetworkType
import dev.nightjar.mast.ui.design.component.kit.NjCard
import dev.nightjar.mast.ui.design.component.kit.NjDelta
import dev.nightjar.mast.ui.design.component.kit.NjDeltaDirection
import dev.nightjar.mast.ui.design.component.kit.NjGroupedList
import dev.nightjar.mast.ui.design.theme.NjMastTheme

/*
 * Sample content of the verdict components for the TalkBack tests, taken from the design Status, Status-Clear, Incident
 * and Health screens. Labels the components own come from strings_verdict.xml. The other text is test
 * fixture text with synthetic values only.
 */

internal val sampleAttackChecks: List<CheckItem> = listOf(
    CheckItem("Encryption", "Off for 3 min on SIM 1", CheckStatus.Flagged(VerdictLevel.LikelyAttack), onClick = {}),
    CheckItem("Network type", "5G to 2G at 14:02", CheckStatus.Flagged(VerdictLevel.WorthALook), onClick = {}),
    CheckItem("Paging", "6× your usual on SIM 2", CheckStatus.Flagged(VerdictLevel.WorthALook), onClick = {}),
    CheckItem("Identity requests", "Normal today", CheckStatus.Clear, onClick = {}),
)

internal val samplePartialChecks: List<CheckItem> = listOf(
    CheckItem("Encryption", "On for both SIMs", CheckStatus.Clear, onClick = {}),
    CheckItem("Network type", "5G on both SIMs", CheckStatus.Clear, onClick = {}),
    CheckItem("Paging", "Modem data is off", CheckStatus.NotSeen),
    CheckItem("Identity requests", "", CheckStatus.NotSeen),
)

internal val sampleClearChecks: List<CheckStatus> = List(4) { CheckStatus.Clear }

internal val sampleSparkline: List<Float> = listOf(3f, 3.2f, 3.1f, 3.6f, 3.4f, 3.9f, 4.1f, 3.8f, 4.2f, 4.4f)

@Composable
internal fun SampleHeroAttack() {
    VerdictHero(
        verdict = VerdictLevel.LikelyAttack,
        monitoring = Monitoring.Live,
        checks = sampleAttackChecks.map { it.status },
        title = "Threat",
        sentence = "SIM 1 · Encryption off 14:01 · 2G blocked 14:03",
        action = HeroAction(label = "See what happened", onClick = {}),
        animate = false,
    )
}

@Composable
internal fun SampleHeroClear() {
    VerdictHero(
        verdict = null,
        monitoring = Monitoring.Live,
        checks = sampleClearChecks,
        sentence = "Both SIMs on encrypted 5G · checked just now",
        animate = false,
    )
}

@Composable
internal fun SampleHeroNotLive() {
    VerdictHero(
        verdict = null,
        monitoring = Monitoring.Degraded,
        checks = samplePartialChecks.map { it.status },
        sentence = "Modem log off. Paging not visible.",
        animate = false,
    )
}

@Composable
@OptIn(ExperimentalLayoutApi::class)
internal fun SampleTags() {
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(NjMastTheme.spacing.s),
        verticalArrangement = Arrangement.spacedBy(NjMastTheme.spacing.s),
    ) {
        VerdictTag(verdict = VerdictLevel.LikelyAttack, text = "Threat")
        VerdictTag(verdict = VerdictLevel.WorthALook, text = "Suspicious")
        VerdictTag(verdict = VerdictLevel.Info, text = "")
    }
}

@Composable
internal fun SampleCheckListAttack() {
    CheckList(items = sampleAttackChecks)
}

@Composable
internal fun SampleCheckListPartial() {
    CheckList(items = samplePartialChecks)
}

@Composable
internal fun SampleCheckListEmpty() {
    CheckList(items = emptyList())
}

internal val sampleBars: List<SimBar> = List(60) { index ->
    SimBar(dbm = -100 + (index % 12) * 2, network = if (index < 45) ChartNetworkType.FiveG else ChartNetworkType.FourG)
}

@Composable
internal fun SampleSimRows() {
    NjGroupedList(items = listOf(1, 2, 3)) { index ->
        when (index) {
            1 -> SimRow(
                sim = 1,
                operator = "Carrier A",
                netType = ChartNetworkType.FiveG,
                dbm = -84,
                bars = sampleBars,
                encryption = Encryption.Encrypted,
                meta = listOf("Cell 4B21", "Trusted"),
                onClick = {},
            )
            2 -> SimRow(
                sim = 2,
                operator = "Carrier B",
                netType = ChartNetworkType.TwoG,
                dbm = -112,
                bars = sampleBars.reversed(),
                encryption = Encryption.NotEncrypted,
                meta = listOf("Cell 77A0", "New"),
                onClick = {},
            )
            else -> SimRow(
                sim = 1,
                operator = null,
                netType = null,
                dbm = -97,
                bars = sampleBars,
                encryption = Encryption.Unknown,
                stale = true,
                staleLabel = "Last values 14:02",
            )
        }
    }
}

@Composable
internal fun SampleMonitoringPills() {
    Column(verticalArrangement = Arrangement.spacedBy(NjMastTheme.spacing.s)) {
        Monitoring.entries.forEach { MonitoringPill(monitoring = it) }
    }
}

@Composable
internal fun SampleReasons() {
    NjCard(flush = true) {
        ReasonRow("Encryption switched off", "Networks almost never do this", Strength.Strong)
        ReasonRow("Asked for your SIM ID", "Before encryption started", Strength.Medium)
        ReasonRow("New cell", "Common for new cells", Strength.Weak)
        LowersConcernRow("Known cell", "Used most days")
    }
}

@Composable
@OptIn(ExperimentalLayoutApi::class)
internal fun SampleMeters() {
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(NjMastTheme.spacing.l),
        verticalArrangement = Arrangement.spacedBy(NjMastTheme.spacing.s),
    ) {
        StrengthMeter(Strength.Strong)
        StrengthMeter(Strength.Medium)
        StrengthMeter(Strength.Weak)
    }
}

@Composable
internal fun SampleCaveat() {
    Column(verticalArrangement = Arrangement.spacedBy(NjMastTheme.spacing.m)) {
        CaveatCard(text = "A new cell alone is normal. Encryption off is not.")
        CaveatCard(text = "")
    }
}

@Composable
internal fun SampleMetricTiles() {
    Column(verticalArrangement = Arrangement.spacedBy(NjMastTheme.spacing.m)) {
        Row(horizontalArrangement = Arrangement.spacedBy(NjMastTheme.spacing.m)) {
            MetricTile(
                label = "Restarts this week",
                value = "1",
                unit = null,
                trend = NjDelta(NjDeltaDirection.Down, "2"),
                icon = "restart_alt",
                note = "Fri 22:15",
                modifier = Modifier.weight(1f),
            )
            MetricTile(
                label = "Battery use",
                value = "1.2",
                unit = "%",
                trend = null,
                icon = "battery_5_bar",
                note = "per day",
                modifier = Modifier.weight(1f),
            )
        }
        MetricTile(
            label = "Paging rate",
            value = null,
            unit = "per hour",
            trend = NjDelta(NjDeltaDirection.Up, "3"),
            icon = "sensors",
            notMeasuredReason = "Needs modem data.",
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

@Composable
internal fun SampleMonitoringStrips() {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        MonitoringStrip(Monitoring.Starting, onClick = {})
        MonitoringStrip(Monitoring.Degraded, onClick = {}, line = "Modem log: not readable")
        MonitoringStrip(Monitoring.Blind, onClick = {}, line = "Bridge: not running")
    }
}
