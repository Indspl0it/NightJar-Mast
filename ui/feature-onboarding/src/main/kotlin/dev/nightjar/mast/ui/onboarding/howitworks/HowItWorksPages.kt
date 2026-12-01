package dev.nightjar.mast.ui.onboarding.howitworks

import android.content.Intent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.nightjar.mast.core.api.model.policy.Level
import dev.nightjar.mast.ui.design.component.kit.NjButton
import dev.nightjar.mast.ui.design.component.kit.NjButtonStyle
import dev.nightjar.mast.ui.design.component.kit.NjCard
import dev.nightjar.mast.ui.design.component.kit.NjRow
import dev.nightjar.mast.ui.design.component.kit.NjSection
import dev.nightjar.mast.ui.design.component.kit.NjTopBar
import dev.nightjar.mast.ui.design.icon.NjSymbol
import dev.nightjar.mast.ui.design.theme.NjMastTheme
import dev.nightjar.mast.ui.onboarding.R
import dev.nightjar.mast.ui.onboarding.check.DeviceCheckContent
import dev.nightjar.mast.ui.onboarding.check.DeviceCheckViewModel
import dev.nightjar.mast.ui.onboarding.check.model.DeviceCheckUiState
import dev.nightjar.mast.ui.onboarding.check.model.ProbeSnapshot
import dev.nightjar.mast.ui.onboarding.check.model.RowAction
import dev.nightjar.mast.ui.onboarding.check.model.ShareText
import dev.nightjar.mast.ui.onboarding.check.model.ShareWords

/**
 * The device check in replay mode: the live probe result, Continue always open, and no permission
 * prompts. Only the root row keeps its "Grant" button while root is missing.
 */
@Composable
internal fun ReplayDeviceCheck(onNext: () -> Unit, onBack: () -> Unit, animate: Boolean) {
    val viewModel: DeviceCheckViewModel = hiltViewModel()
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val words = ShareWords(
        phone = stringResource(R.string.device_check_share_phone),
        build = stringResource(R.string.device_check_share_build),
        dataSource = stringResource(R.string.device_check_share_source),
        available = stringResource(R.string.device_check_share_available),
        notAvailable = stringResource(R.string.device_check_share_not_available),
        notChecked = stringResource(R.string.device_check_share_not_checked),
        tierLabel = stringResource(R.string.device_check_share_tier),
    )
    val shareTitle = stringResource(R.string.device_check_share_title)
    DeviceCheckContent(
        state = replayState(state),
        onBack = onBack,
        onContinue = onNext,
        onRetry = viewModel::retry,
        onShare = {
            val send = Intent(Intent.ACTION_SEND)
                .setType("text/plain")
                .putExtra(Intent.EXTRA_TEXT, ShareText.build(state, words))
            context.startActivity(Intent.createChooser(send, shareTitle))
        },
        onAction = { action -> if (action == RowAction.GRANT_ROOT) viewModel.grantRoot() },
        animate = animate,
    )
}

/** The replay form of a device check state: no gate and no permission buttons. */
internal fun replayState(state: DeviceCheckUiState): DeviceCheckUiState = state.copy(
    rows = state.rows.map { row -> if (row.action == RowAction.GRANT_ROOT) row else row.copy(action = null) },
    continueEnabled = true,
    rootRequired = false,
)

/** The level page: the current level, read only, with a link to Protect. */
@Composable
internal fun ReplayLevel(level: Level?, onChange: () -> Unit, onNext: () -> Unit, onBack: () -> Unit) {
    PageFrame(title = stringResource(R.string.how_level_title), onBack = onBack, button = {
        NjButton(text = stringResource(R.string.how_next), onClick = onNext, modifier = Modifier.fillMaxWidth())
    }) {
        Body(stringResource(R.string.how_level_sub))
        if (level == null) Body(stringResource(R.string.how_level_unknown))
        NjCard(flush = true) {
            LEVELS.forEach { (value, name, cost) ->
                NjRow(
                    title = stringResource(name),
                    sub = stringResource(cost),
                    end = if (value == level) stringResource(R.string.how_level_current) else null,
                    lead = if (value == level) {
                        { NjSymbol(name = "check", contentDescription = null, color = NjMastTheme.colors.primary) }
                    } else {
                        null
                    },
                )
            }
        }
        NjButton(
            text = stringResource(R.string.how_level_change),
            onClick = onChange,
            style = NjButtonStyle.Outlined,
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

/** The final page: what NightJar can't see, and what works on this phone. */
@Composable
internal fun LimitsPage(probe: ProbeSnapshot?, onDone: () -> Unit, onBack: () -> Unit) {
    PageFrame(title = stringResource(R.string.how_limits_title), onBack = onBack, button = {
        NjButton(text = stringResource(R.string.how_done), onClick = onDone, modifier = Modifier.fillMaxWidth())
    }) {
        Body(stringResource(R.string.how_limits_sub))
        LimitGroup.entries.forEach { group ->
            Column {
                NjSection(title = stringResource(group.title))
                NjCard(flush = true) {
                    HonestLimits.of(group).forEach { limit -> NjRow(title = stringResource(limit.text)) }
                }
            }
        }
        Column {
            NjSection(title = stringResource(R.string.how_works_title))
            WorksOnThisPhone(probe)
        }
        Column {
            NjSection(title = stringResource(R.string.how_other_title))
            Body(stringResource(R.string.how_other_not_available))
        }
    }
}

@Composable
private fun WorksOnThisPhone(probe: ProbeSnapshot?) {
    when (probe) {
        null -> Body(stringResource(R.string.how_works_not_checked))
        ProbeSnapshot.Running -> Body(stringResource(R.string.how_works_checking))
        is ProbeSnapshot.Failed -> Body(stringResource(R.string.how_works_failed))
        is ProbeSnapshot.Done -> {
            val result = probe.result
            result.tierDescription?.takeIf { it.isNotBlank() }?.let { Body(it) }
            if (result.features.isEmpty()) {
                Body(stringResource(R.string.how_works_not_checked))
            } else {
                val works = stringResource(R.string.how_works_available)
                val notWorks = stringResource(R.string.how_works_not_available)
                NjCard(flush = true) {
                    result.features.forEach { feature ->
                        NjRow(
                            title = feature.title,
                            sub = feature.reason?.takeIf { !feature.available && it.isNotBlank() },
                            end = if (feature.available) works else notWorks,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun PageFrame(
    title: String,
    onBack: () -> Unit,
    button: @Composable () -> Unit,
    content: @Composable ColumnScope.() -> Unit,
) {
    val spacing = NjMastTheme.spacing
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(NjMastTheme.colors.bg)
            .statusBarsPadding()
            .navigationBarsPadding(),
    ) {
        NjTopBar(title = title, onBack = onBack)
        Column(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = spacing.screenSide, vertical = spacing.s),
            verticalArrangement = Arrangement.spacedBy(spacing.screenGap),
            content = content,
        )
        Column(modifier = Modifier.padding(horizontal = spacing.screenSide, vertical = spacing.m)) { button() }
    }
}

@Composable
private fun Body(text: String) {
    Text(text = text, style = NjMastTheme.type.body, color = NjMastTheme.colors.text2)
}

private val LEVELS = listOf(
    Triple(Level.WATCH, R.string.level_watch, R.string.level_watch_effect),
    Triple(Level.GUARD, R.string.level_guard, R.string.level_guard_effect),
    Triple(Level.LOCKDOWN, R.string.level_lockdown, R.string.level_lockdown_effect),
)
