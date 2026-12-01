package dev.nightjar.mast.research.testrule.ui

import androidx.compose.runtime.Composable
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import dev.nightjar.mast.core.api.nav.ResearchRoute
import dev.nightjar.mast.core.api.ui.FeatureNavigator
import dev.nightjar.mast.research.nav.ResearchTool
import dev.nightjar.mast.research.nav.ResearchToolGroup
import dev.nightjar.mast.ui.research.R
import javax.inject.Inject

/** The test-a-rule tile on the Research home. It opens on the Corpus tab, with the analyzer of the route selected. */
class TestRuleTool @Inject constructor() : ResearchTool {
    override val id: String = "test-rule"
    override val titleRes: Int = R.string.testrule_title
    override val summaryRes: Int = R.string.testrule_tool_sub
    override val icon: String = "rule"
    override val order: Int = 30
    override val group: ResearchToolGroup = ResearchToolGroup.ANALYSE
    override val route: ResearchRoute = ResearchRoute.TestRule()

    @Composable
    override fun Content(route: ResearchRoute, navigator: FeatureNavigator) {
        val analyzer = (route as? ResearchRoute.TestRule)?.analyzerId
        TestRuleRoute(navigator = navigator, initialTab = TestRuleTab.CORPUS, focusAnalyzer = analyzer)
    }
}

/** The corpus import route. It opens the same screen on the Corpus tab. */
class CorpusImportTool @Inject constructor() : ResearchTool {
    override val id: String = "corpus-import"
    override val titleRes: Int = R.string.testrule_corpus_tool
    override val summaryRes: Int = R.string.testrule_corpus_tool_sub
    override val icon: String = "science"
    override val order: Int = 40
    override val group: ResearchToolGroup = ResearchToolGroup.ANALYSE
    override val showOnHome: Boolean = false
    override val route: ResearchRoute = ResearchRoute.CorpusImport

    @Composable
    override fun Content(route: ResearchRoute, navigator: FeatureNavigator) {
        TestRuleRoute(navigator = navigator, initialTab = TestRuleTab.CORPUS)
    }
}

@Module
@InstallIn(SingletonComponent::class)
internal abstract class TestRuleToolModule {
    @Binds
    @IntoSet
    abstract fun testRule(tool: TestRuleTool): ResearchTool

    @Binds
    @IntoSet
    abstract fun corpus(tool: CorpusImportTool): ResearchTool
}
