package dev.nightjar.mast.research.testrule.ui

import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.nightjar.mast.core.api.ui.FeatureNavigator
import dev.nightjar.mast.research.plugins.PluginsTabRoute
import dev.nightjar.mast.research.testrule.corpus.CorpusViewModel
import dev.nightjar.mast.research.ui.ResearchScaffold
import dev.nightjar.mast.research.ui.ResearchTile
import dev.nightjar.mast.ui.design.component.kit.NjButton
import dev.nightjar.mast.ui.design.component.kit.NjButtonStyle
import dev.nightjar.mast.ui.design.component.kit.NjEmptyLine
import dev.nightjar.mast.ui.design.component.kit.NjSegment
import dev.nightjar.mast.ui.design.component.kit.NjSegmented
import dev.nightjar.mast.ui.design.theme.NjMastTheme
import dev.nightjar.mast.ui.research.R

/** The tabs of the test-a-rule screen. */
enum class TestRuleTab { CORPUS, PLUGINS }

/**
 * The test-a-rule screen. It runs analyzer versions over the stored corpus and shows the result.
 * A run only shows results: it never turns a signal on or off. [focusAnalyzer] selects that analyzer
 * for the next run; [initialTab] is the tab that the route asked for.
 */
@Composable
fun TestRuleRoute(
    navigator: FeatureNavigator,
    initialTab: TestRuleTab,
    focusAnalyzer: String? = null,
    corpus: CorpusViewModel = hiltViewModel(),
) {
    val corpusState by corpus.uiState.collectAsStateWithLifecycle()
    LaunchedEffect(focusAnalyzer) { corpus.focusAnalyzer(focusAnalyzer) }
    // The Plug-ins row of the Research home asks for the Plug-ins tab. The request is read once.
    val requested = hiltViewModel<TestRuleTabViewModel>().requested
    var tab by rememberSaveable { mutableIntStateOf((requested ?: initialTab).ordinal) }
    ResearchScaffold(
        title = stringResource(R.string.testrule_title),
        subtitle = stringResource(R.string.testrule_subtitle),
        onBack = navigator::back,
    ) {
        NjSegmented(
            segments = listOf(
                NjSegment(stringResource(R.string.testrule_tab_corpus)),
                NjSegment(stringResource(R.string.plugins_tab)),
            ),
            selectedIndex = tab,
            onSelect = { tab = it },
        )
        when (TestRuleTab.entries.getOrElse(tab) { TestRuleTab.CORPUS }) {
            TestRuleTab.CORPUS -> CorpusTab(
                state = corpusState,
                onImport = corpus::importZip,
                onToggle = corpus::toggleAnalyzer,
                onRun = corpus::runCorpus,
                onExport = corpus::exportReport,
                onExportHandled = corpus::exportHandled,
                onDismiss = corpus::dismissResult,
            )
            TestRuleTab.PLUGINS -> PluginsTabRoute()
        }
    }
}

/** A result block with an optional Dismiss button. */
@Composable
internal fun ResultCard(text: String, onDismiss: (() -> Unit)?) {
    ResearchTile {
        Text(text, style = NjMastTheme.type.rowTitle, color = NjMastTheme.colors.text1)
        if (onDismiss != null) {
            NjButton(
                text = stringResource(R.string.testrule_dismiss),
                onClick = onDismiss,
                style = NjButtonStyle.Tonal,
            )
        }
    }
}

/** A plain line for an empty, loading or not-available state. */
@Composable
internal fun Notice(text: String) {
    NjEmptyLine(text)
}
