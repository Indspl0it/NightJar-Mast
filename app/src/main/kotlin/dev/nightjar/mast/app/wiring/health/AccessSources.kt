package dev.nightjar.mast.app.wiring.health

import dev.nightjar.mast.app.wiring.bringup.InstallFacts
import dev.nightjar.mast.core.api.read.SourceHealth
import dev.nightjar.mast.core.api.read.SourceState
import kotlinx.coroutines.flow.Flow

/**
 * The install facts of the phone for the health feed: whether the boot module is active and whether
 * the LSPosed hook is linked. The flow gives null until the first read, and null means "not known".
 */
class AccessFacts(val facts: Flow<InstallFacts?>)

/** The two optional parts of access (boot module, LSPosed hook) as health sources. */
internal object AccessSources {

    /**
     * The sources of [facts]. Null (not read yet) gives no source, so an unknown never reads as missing.
     * An active part is live. A part that is not active is off: it can work on this phone, and the user
     * chose not to install it or has not yet. Off is neutral: it never makes monitoring degraded.
     */
    fun sourcesOf(facts: InstallFacts?): List<SourceHealth> {
        if (facts == null) return emptyList()
        return listOf(
            SourceHealth(MonitoringProblems.SOURCE_BOOT_MODULE, if (facts.moduleActive) SourceState.LIVE else SourceState.OFF),
            SourceHealth(MonitoringProblems.SOURCE_HOOK, if (facts.hookLoaded) SourceState.LIVE else SourceState.OFF),
        )
    }
}
