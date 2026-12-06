package dev.nightjar.mast.app.wiring.incidenttext

import android.annotation.SuppressLint
import android.content.Context
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import dev.nightjar.mast.alerts.content.IncidentRuleCards
import dev.nightjar.mast.app.wiring.research.BundledDescriptors
import dev.nightjar.mast.core.api.model.detection.Finding
import dev.nightjar.mast.core.api.model.detection.Incident
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.Verdict
import dev.nightjar.mast.core.api.read.CheckKind
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.detection.checks.CheckFamilies
import dev.nightjar.mast.detection.reasons.FindingReasonResolver
import dev.nightjar.mast.detection.reasons.ReasonStringSource
import dev.nightjar.mast.ui.incident.port.IncidentCellTrust
import dev.nightjar.mast.ui.incident.port.IncidentPrimaryAction
import dev.nightjar.mast.ui.incident.port.IncidentTexts
import dev.nightjar.mast.ui.map.tower.TowerTrustOverrides
import javax.inject.Singleton

/**
 * Gives the Incident screen its texts and its untrusted mark. The screen module may not depend on the
 * detection or alert modules, so the app binds the ports here.
 */
@Module
@InstallIn(SingletonComponent::class)
object IncidentPortsWiringModule {
    @Provides
    @Singleton
    fun incidentTexts(@ApplicationContext context: Context, descriptors: BundledDescriptors): IncidentTexts =
        AppIncidentTexts(context, descriptors)

    @Provides
    @Singleton
    fun incidentCellTrust(overrides: TowerTrustOverrides): IncidentCellTrust = OverridesCellTrust(overrides)
}

/** The incident texts from the reason resolver, the rule cards and the check families. */
internal class AppIncidentTexts(
    private val context: Context,
    descriptors: BundledDescriptors,
) : IncidentTexts {
    private val resolver = FindingReasonResolver(
        strings = ReasonStringSource { key -> string(key) },
        descriptors = { analyzerId, version -> descriptors.find(analyzerId, version) },
    )

    override fun reasonText(finding: Finding): String = resolver.resolve(finding).text

    override fun primaryAction(type: IncidentType, verdict: Verdict, sim: SimSlot?): IncidentPrimaryAction =
        primaryAction(type, verdict, sim, emptyList())

    override fun primaryAction(
        type: IncidentType,
        verdict: Verdict,
        sim: SimSlot?,
        reasons: Collection<String>,
    ): IncidentPrimaryAction {
        // The reasons tell a SIM setting incident from a cell incident: it gets no cell action.
        val action = IncidentRuleCards.primaryAction(type, verdict, sim, reasons)
        // A missing string or a bad format gives no label, and the screen uses its own. Never the key.
        return IncidentPrimaryAction(action.featureId, string(action.label.key, action.label.args))
    }

    override fun checkOf(incident: Incident): CheckKind? = CheckFamilies.familyOf(incident)

    override fun featureName(featureId: String): String? = string("feature_${featureId}_title")

    /** The string resource [key], formatted with [args], or null when the app has none or the format fails. */
    @SuppressLint("DiscouragedApi")
    private fun string(key: String, args: List<String> = emptyList()): String? {
        val id = context.resources.getIdentifier(key, "string", context.packageName)
        if (id == 0) return null
        return try {
            if (args.isEmpty()) context.getString(id) else context.getString(id, *args.toTypedArray())
        } catch (e: RuntimeException) {
            // A bad format argument gives no text, never a crash.
            null
        }
    }
}

/** The untrusted mark of the Incident screen, through the same store as the Cell screen. */
internal class OverridesCellTrust(private val overrides: TowerTrustOverrides) : IncidentCellTrust {
    override suspend fun markUntrusted(cellKey: String) = overrides.markUntrusted(cellKey)

    override suspend fun clearUntrusted(cellKey: String) = overrides.clearUntrusted(cellKey)
}
