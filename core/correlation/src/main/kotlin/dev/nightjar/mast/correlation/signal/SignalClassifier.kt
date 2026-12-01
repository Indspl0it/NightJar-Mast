package dev.nightjar.mast.correlation.signal

import dev.nightjar.mast.core.api.analyzer.descriptor.AnalyzerDescriptor
import dev.nightjar.mast.core.api.model.detection.Finding
import dev.nightjar.mast.core.api.model.detection.SignalClass
import dev.nightjar.mast.core.api.model.detection.defaultSignalClass

/**
 * Gives the analyzer descriptor of one analyzer ID and version.
 *
 * Production reads the loaded descriptors. Replay and tests give fixed descriptors, so the same
 * finding always gets the same class. An implementation returns null when it does not know that
 * ID and version. It must not throw and must not do I/O: the classifier runs in the correlation
 * path.
 */
public fun interface DescriptorLookup {
    public fun descriptorFor(analyzerId: String, version: Int): AnalyzerDescriptor?
}

/**
 * Gives each finding its signal class and records how the class was found.
 *
 * The order of the rules:
 * 1. No descriptor of the finding's analyzer ID and version: the class is not known. The finding
 *    gets [SignalClass.CORROBORATION] and [Exclusion.UNKNOWN_ANALYZER], so it never raises a
 *    verdict.
 * 2. The `signals` entry of the reason sets a class: that class, as an override.
 * 3. The `signals` entry of the reason sets no class: the default of the raw severity (high is
 *    strong, low is medium, info is weak). When the finding severity and the entry severity
 *    differ, the weaker default applies, so a disagreement never raises a class.
 * 4. No entry, but the descriptor shorthand sets a class: that class, as an override.
 * 5. No entry and no shorthand: the class is not known. The finding gets
 *    [SignalClass.CORROBORATION] and [Exclusion.UNKNOWN_REASON].
 *
 * The class in [Finding.signalClass] is not used: the descriptor is the source of truth, and the
 * mapping path tells where the class came from.
 *
 * The classifier has no state, so it is safe to call from many threads.
 */
public class SignalClassifier(
    private val descriptors: DescriptorLookup,
) {

    /** Returns [finding] with its signal class, mapping step and exclusion. */
    public fun classify(finding: Finding): ClassifiedFinding {
        val analyzerRef = "analyzer:${finding.analyzerId}@${finding.analyzerVersion}"
        val descriptor = descriptors.descriptorFor(finding.analyzerId, finding.analyzerVersion)
            ?.takeIf { it.id == finding.analyzerId && it.version == finding.analyzerVersion }
            ?: return unknown(finding, Exclusion.UNKNOWN_ANALYZER, analyzerRef)
        val reasonRef = "$analyzerRef/reason:${finding.reason}"
        val entry = descriptor.signalFor(finding.reason)
        val entryClass = entry?.signalClass
        val shorthandClass = descriptor.signalClass
        val mapping = when {
            entryClass != null -> MappingStep(MappingSource.OVERRIDE, entryClass, reasonRef)
            entry != null -> defaultStep(finding, defaultSignalClass(entry.raw), entry.raw.key)
            shorthandClass != null -> MappingStep(MappingSource.OVERRIDE, shorthandClass, "$analyzerRef/shorthand")
            else -> return unknown(finding, Exclusion.UNKNOWN_REASON, reasonRef)
        }
        return ClassifiedFinding(finding, mapping.signalClass, mapping, null)
    }

    private fun defaultStep(finding: Finding, entryDefault: SignalClass, entrySeverityKey: String): MappingStep {
        val findingDefault = defaultSignalClass(finding.rawSeverity)
        val severityRef = "severity:${finding.rawSeverity.key}"
        return if (findingDefault == entryDefault) {
            MappingStep(MappingSource.DEFAULT, findingDefault, severityRef)
        } else {
            // The finding and its descriptor disagree. The weaker class applies, so the
            // disagreement can only lower the evidence, never raise it.
            MappingStep(
                MappingSource.DEFAULT,
                weaker(findingDefault, entryDefault),
                "$severityRef/descriptor_severity:$entrySeverityKey",
            )
        }
    }

    private fun unknown(finding: Finding, exclusion: Exclusion, ref: String): ClassifiedFinding =
        ClassifiedFinding(
            finding = finding,
            signalClass = SignalClass.CORROBORATION,
            mapping = MappingStep(MappingSource.UNKNOWN, SignalClass.CORROBORATION, ref),
            exclusion = exclusion,
        )
}
