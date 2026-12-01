package dev.nightjar.mast.core.api.nav

import kotlinx.serialization.Serializable

/**
 * The destinations inside the nested research graph. The graph entry is [Route.Research].
 *
 * @since apiLevel 1
 */
@Serializable
public sealed interface ResearchRoute {

    /**
     * The Research home: the start of the nested research graph.
     *
     * @since apiLevel 1
     */
    @Serializable
    public data object Home : ResearchRoute

    /**
     * The live log of decoded modem messages.
     *
     * @since apiLevel 1
     */
    @Serializable
    public data object LiveLog : ResearchRoute

    /**
     * The replay of a recorded capture through the analyzers.
     *
     * @since apiLevel 1
     */
    @Serializable
    public data object Replay : ResearchRoute

    /**
     * The screen that tests an analyzer rule.
     *
     * @property analyzerId The ID of the analyzer to test, or null to let the user choose.
     * @since apiLevel 1
     */
    @Serializable
    public data class TestRule(public val analyzerId: String? = null) : ResearchRoute

    /**
     * The wizard that probes what the modem supports.
     *
     * @since apiLevel 1
     */
    @Serializable
    public data object ProbeWizard : ResearchRoute

    /**
     * The modem log masks.
     *
     * @since apiLevel 1
     */
    @Serializable
    public data object LogMasks : ResearchRoute

    /**
     * The read-only explorer for modem NV items.
     *
     * @since apiLevel 1
     */
    @Serializable
    public data object NvExplorer : ResearchRoute

    /**
     * The console for QMI messages.
     *
     * @since apiLevel 1
     */
    @Serializable
    public data object QmiConsole : ResearchRoute

    /**
     * The import of a capture corpus.
     *
     * @since apiLevel 1
     */
    @Serializable
    public data object CorpusImport : ResearchRoute

    /**
     * The screen that records a capture.
     *
     * @since apiLevel 1
     */
    @Serializable
    public data object Capture : ResearchRoute

    /**
     * The control that locks a SIM to one cell and band through the OEM radio service.
     *
     * @since apiLevel 1
     */
    @Serializable
    public data object CellBandLock : ResearchRoute
}
