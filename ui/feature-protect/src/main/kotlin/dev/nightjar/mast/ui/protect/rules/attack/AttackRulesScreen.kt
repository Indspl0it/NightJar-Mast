package dev.nightjar.mast.ui.protect.rules.attack

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.nightjar.mast.ui.design.chart.core.ChartLegend
import dev.nightjar.mast.ui.design.chart.core.ChartMarkLevel
import dev.nightjar.mast.ui.design.chart.core.incidentMarkSwatch
import dev.nightjar.mast.ui.design.chart.core.LegendItem
import dev.nightjar.mast.ui.design.chart.core.LegendSwatch
import dev.nightjar.mast.ui.design.chart.time.AttackExampleData
import dev.nightjar.mast.ui.design.chart.time.AttackExampleStrip
import dev.nightjar.mast.ui.design.chart.time.LevelRun
import dev.nightjar.mast.ui.design.chart.time.ProtectionLevel
import dev.nightjar.mast.ui.design.chart.time.StripTime
import dev.nightjar.mast.ui.design.component.kit.NjCard
import dev.nightjar.mast.ui.design.component.kit.NjGroupedList
import dev.nightjar.mast.ui.design.component.kit.NjRow
import dev.nightjar.mast.ui.design.component.kit.NjRowLead
import dev.nightjar.mast.ui.design.component.kit.NjSectionLabel
import dev.nightjar.mast.ui.design.component.kit.NjSnackbarHost
import dev.nightjar.mast.ui.design.component.kit.NjSwitch
import dev.nightjar.mast.ui.design.component.kit.NjTopBar
import dev.nightjar.mast.ui.design.theme.NjMastTheme
import dev.nightjar.mast.ui.protect.R
import dev.nightjar.mast.ui.protect.rules.overrides.OverrideNotice
import dev.nightjar.mast.ui.protect.rules.overrides.OverrideRuleRow

/**
 * The attack rules screen (`Rules("attack")`).
 *
 * @param onBack goes back.
 * @param onOpenLockdown opens the Lockdown sheet, which lists what Lockdown changes.
 */
@Composable
fun AttackRulesRoute(
    onBack: () -> Unit,
    onOpenLockdown: () -> Unit = {},
    viewModel: AttackRulesViewModel = hiltViewModel(),
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val snackbar = remember { SnackbarHostState() }
    val noticeText = state.rules.notice?.let { stringResource(it.textRes()) }
    LaunchedEffect(state.rules.notice) {
        if (noticeText != null) {
            viewModel.onNoticeShown()
            snackbar.showSnackbar(noticeText)
        }
    }
    Box(modifier = Modifier.fillMaxSize()) {
        AttackRulesScreen(state = state, onBack = onBack, onChoice = viewModel::onChoice, onOpenLockdown = onOpenLockdown)
        NjSnackbarHost(hostState = snackbar, modifier = Modifier.align(Alignment.BottomCenter))
    }
}

/**
 * The stateless attack rules screen ("On attack"): the two rules as switch rows, an example strip
 * of what a Threat does with the lockdown rule, the link to what Lockdown changes, and the limit line.
 *
 * A rule whose value NightJar cannot read shows its switch off and says that the value is not known: the
 * screen never claims a choice it does not know. A tap sets the rule on or off at once.
 */
@Composable
fun AttackRulesScreen(
    state: AttackRulesUiState,
    onBack: () -> Unit,
    onChoice: (String, String?) -> Unit,
    onOpenLockdown: () -> Unit = {},
) {
    val spacing = NjMastTheme.spacing
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(NjMastTheme.colors.bg),
    ) {
        NjTopBar(title = stringResource(R.string.rules_attack_title), onBack = onBack)
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = spacing.screenSide, vertical = spacing.m),
            verticalArrangement = Arrangement.spacedBy(spacing.screenGap),
        ) {
            NjGroupedList(items = state.rules.rows) { row ->
                RuleSwitchRow(
                    row = row,
                    title = stringResource(titleRes(row.featureId)),
                    effect = stringResource(subRes(row.featureId)),
                    saving = row.featureId in state.rules.saving,
                    onChoice = { value -> onChoice(row.featureId, value) },
                )
            }
            ExampleBlock()
            NjGroupedList(items = listOf(Unit)) {
                NjRow(
                    title = stringResource(R.string.rules_attack_lockdown_changes),
                    lead = { NjRowLead("lock") },
                    showChevron = true,
                    onClick = onOpenLockdown,
                )
            }
            Text(
                text = stringResource(R.string.rules_attack_towers_note),
                style = NjMastTheme.type.sub,
                color = NjMastTheme.colors.text2,
            )
        }
    }
}

/** The value a switch sets for [featureId] when the user turns it on. */
internal fun onValueOf(featureId: String): String = if (featureId == AIRPLANE_ON_ATTACK) VALUE_AUTO else VALUE_ON

/** True when the rule is on: a known value other than off. An unknown value reads as off and never as on. */
internal fun OverrideRuleRow.isOn(): Boolean = known && selected != null && selected != VALUE_OFF

/** One rule as a switch row: title, what it does, and a switch at the end. */
@Composable
private fun RuleSwitchRow(
    row: OverrideRuleRow,
    title: String,
    effect: String,
    saving: Boolean,
    onChoice: (String?) -> Unit,
) {
    val colors = NjMastTheme.colors
    val type = NjMastTheme.type
    val on = row.isOn()
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = NjMastTheme.sizes.listRowMin)
            .padding(horizontal = NjMastTheme.spacing.l, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Column(
            modifier = Modifier.weight(1f).clearAndSetSemantics {},
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(text = title, style = type.rowTitle, color = colors.text1)
            Text(text = effect, style = type.rowSub, color = colors.text2)
            if (!row.known) {
                Text(text = stringResource(R.string.rules_attack_not_known), style = type.rowSub, color = colors.text3)
            }
        }
        NjSwitch(
            checked = on,
            onCheckedChange = { checked -> onChoice(if (checked) onValueOf(row.featureId) else VALUE_OFF) },
            enabled = !saving,
            contentDescription = title,
        )
    }
}

/** The example strip: Prevent, a Threat on SIM 1 at 14:01, Lockdown for 1 hour, then Prevent again. */
@Composable
private fun ExampleBlock() {
    val colors = NjMastTheme.colors
    val type = NjMastTheme.type
    val attackAt = stringResource(R.string.rules_attack_example_attack_time)
    val backAt = stringResource(R.string.rules_attack_example_back_time)
    val data = remember(attackAt, backAt) {
        AttackExampleData(
            lengthMinutes = EXAMPLE_LENGTH,
            runs = listOf(
                LevelRun(0, EXAMPLE_ATTACK, ProtectionLevel.Guard),
                LevelRun(EXAMPLE_ATTACK, EXAMPLE_BACK, ProtectionLevel.Lockdown),
                LevelRun(EXAMPLE_BACK, EXAMPLE_LENGTH, ProtectionLevel.Guard),
            ),
            attackMinute = EXAMPLE_ATTACK,
            times = listOf(StripTime(EXAMPLE_ATTACK, attackAt), StripTime(EXAMPLE_BACK, backAt)),
        )
    }
    Column(verticalArrangement = Arrangement.spacedBy(NjMastTheme.spacing.xs)) {
        NjSectionLabel(
            title = stringResource(R.string.rules_attack_example_title),
            aside = stringResource(R.string.rules_attack_example_aside),
        )
        NjCard {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                AttackExampleStrip(data = data)
                Row(modifier = Modifier.fillMaxWidth()) {
                    Text(
                        text = stringResource(R.string.rules_attack_example_attack),
                        style = type.rowSub,
                        color = colors.text3,
                        modifier = Modifier.weight(1f),
                    )
                    Text(
                        text = stringResource(R.string.rules_attack_example_back),
                        style = type.rowSub,
                        color = colors.text3,
                        textAlign = TextAlign.End,
                        modifier = Modifier.weight(1f),
                    )
                }
                ChartLegend(
                    items = listOf(
                        LegendItem(stringResource(R.string.rules_attack_level_prevent), LegendSwatch.Fill(colors.text3)),
                        LegendItem(stringResource(R.string.rules_attack_level_lockdown), LegendSwatch.Fill(colors.text1)),
                        LegendItem(stringResource(R.string.rules_attack_example_key_attack), incidentMarkSwatch(ChartMarkLevel.Bad)),
                        LegendItem(stringResource(R.string.rules_attack_example_key_change), LegendSwatch.Tick(colors.primary)),
                    ),
                )
            }
        }
    }
}

/* Example strip in minutes: 30 minutes of Prevent before the attack, 60 minutes of Lockdown, 30 after. */
private const val EXAMPLE_ATTACK = 30
private const val EXAMPLE_BACK = 90
private const val EXAMPLE_LENGTH = 120

private fun titleRes(featureId: String): Int = when (featureId) {
    LOCKDOWN_ON_ATTACK -> R.string.rules_attack_lockdown
    else -> R.string.rules_attack_airplane
}

private fun subRes(featureId: String): Int = when (featureId) {
    LOCKDOWN_ON_ATTACK -> R.string.rules_attack_lockdown_sub
    else -> R.string.rules_attack_airplane_sub
}

private fun OverrideNotice.textRes(): Int = when (this) {
    OverrideNotice.NOT_AVAILABLE_YET -> R.string.rules_attack_not_available
    OverrideNotice.SAVED -> R.string.rules_attack_saved
    OverrideNotice.FAILED -> R.string.rules_attack_failed
}
