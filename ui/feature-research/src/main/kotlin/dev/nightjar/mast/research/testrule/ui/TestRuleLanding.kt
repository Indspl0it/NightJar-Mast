package dev.nightjar.mast.research.testrule.ui

import androidx.lifecycle.ViewModel
import dagger.hilt.android.lifecycle.HiltViewModel
import java.util.concurrent.atomic.AtomicReference
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Remembers which tab of the Rule test screen the next visit opens on. The Research home has a row
 * for Plug-ins and a row for Rule test, and both open the same screen. The home calls [request]
 * before it navigates; the screen calls [take] once when it opens.
 */
@Singleton
class TestRuleLanding @Inject constructor() {
    private val requested = AtomicReference<TestRuleTab?>(null)

    /** Asks the next visit of the Rule test screen to open on [tab]. */
    fun request(tab: TestRuleTab) = requested.set(tab)

    /** The tab that was asked for, once. A second call gives null until the next request. */
    fun take(): TestRuleTab? = requested.getAndSet(null)
}

/** Reads the requested tab when the Rule test screen opens, so that a recomposition cannot read it twice. */
@HiltViewModel
class TestRuleTabViewModel @Inject constructor(landing: TestRuleLanding) : ViewModel() {
    /** The tab that the home asked for, or null for the default tab. */
    val requested: TestRuleTab? = landing.take()
}
