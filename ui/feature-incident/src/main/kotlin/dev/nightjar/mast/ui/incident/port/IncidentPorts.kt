package dev.nightjar.mast.ui.incident.port

import dagger.BindsOptionalOf
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dev.nightjar.mast.core.api.model.detection.Finding
import dev.nightjar.mast.core.api.model.detection.Incident
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.Verdict
import dev.nightjar.mast.core.api.read.BaselineReader
import dev.nightjar.mast.core.api.read.CheckKind
import dev.nightjar.mast.dal.api.plugin.SimSlot

/**
 * The one primary action of an incident.
 *
 * @property featureId the feature that the action starts. See the `*_FEATURE` constants.
 * @property label the button text. It is the text of the notification button of the same incident.
 *   Null when that text is not known: the screen then uses its own label. Never a resource key.
 */
data class IncidentPrimaryAction(val featureId: String, val label: String?) {
    companion object {
        /** Opens the Lockdown sheet of the incident SIM. */
        const val LOCKDOWN_FEATURE: String = "lockdown"

        /** Marks the cell of the incident as untrusted. */
        const val MARK_UNTRUSTED_FEATURE: String = "avoid_suspect_cell"

        /** The incident has no change to offer: the screen already shows it. */
        const val REVIEW_FEATURE: String = "review_incident"
    }
}

/**
 * The texts and the check family of an incident. The detection and alert modules know them, and a UI
 * module may not depend on those modules, so the app binds this port. Without a binding the screen
 * shows plain words made from the reason keys and offers the actions that need no text from here.
 */
interface IncidentTexts {
    /** One terse line for [finding]. Never blank and never the reason key. */
    fun reasonText(finding: Finding): String

    /**
     * The primary action of an incident of [type] and [verdict] on [sim] (null for the whole device).
     * The text is the one of the notification button.
     */
    fun primaryAction(type: IncidentType, verdict: Verdict, sim: SimSlot?): IncidentPrimaryAction

    /**
     * The primary action of an incident that holds the finding [reasons]. A SIM setting incident
     * has no cell, so it never gets the cell action. A binding that knows the reasons overrides this.
     * The default ignores them.
     */
    fun primaryAction(
        type: IncidentType,
        verdict: Verdict,
        sim: SimSlot?,
        reasons: Collection<String>,
    ): IncidentPrimaryAction = primaryAction(type, verdict, sim)

    /** The check that [incident] belongs to, or null when no check owns it. */
    fun checkOf(incident: Incident): CheckKind?

    /** The plain name of the change that feature [featureId] makes, for example "2G blocked", or null. */
    fun featureName(featureId: String): String?
}

/**
 * Stores and removes the untrusted mark of a cell. A mark makes NightJar avoid the cell while it
 * stays. Both calls throw when the store cannot save.
 */
interface IncidentCellTrust {
    /** Marks [cellKey] as untrusted. */
    suspend fun markUntrusted(cellKey: String)

    /** Removes the untrusted mark of [cellKey]. */
    suspend fun clearUntrusted(cellKey: String)
}

/** The optional bindings of the incident screen that the app provides. */
@Module
@InstallIn(SingletonComponent::class)
abstract class IncidentPortsModule {
    @BindsOptionalOf
    abstract fun incidentTexts(): IncidentTexts

    @BindsOptionalOf
    abstract fun incidentCellTrust(): IncidentCellTrust

    @BindsOptionalOf
    abstract fun baselineReader(): BaselineReader
}
