package dev.nightjar.mast.research.probe

import android.content.Context
import android.net.Uri
import dagger.BindsOptionalOf
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import java.util.Locale
import javax.inject.Inject

/** The parts of the phone that the probe looks at, in run order. */
enum class ProbeStep { QRTR_SERVICES, DIAG_REACH, OTA_LOG_ENCRYPTION, IRADIO_VERSION, EFS_TREE, OEM_RIL }

/**
 * One command that the probe sends to the bridge. Every command only reads: the set is closed
 * and has no write command.
 */
enum class ProbeCommand(val step: ProbeStep) {
    LIST_QRTR_SERVICES(ProbeStep.QRTR_SERVICES),
    DIAG_VERSION_QUERY(ProbeStep.DIAG_REACH),
    CHECK_OTA_LOG_ENCRYPTION(ProbeStep.OTA_LOG_ENCRYPTION),
    READ_IRADIO_VERSION(ProbeStep.IRADIO_VERSION),
    LIST_EFS_ROOT(ProbeStep.EFS_TREE),
    LIST_OEM_RIL_SERVICES(ProbeStep.OEM_RIL),
    ;

    /** Always false. The test of the probe checks it for every command sent. */
    val isWrite: Boolean get() = false

    companion object {
        fun of(step: ProbeStep): ProbeCommand = entries.first { it.step == step }
    }
}

/** How far a probe step got. */
enum class StepStatus { WAITING, RUNNING, FOUND, NOT_FOUND, FAILED }

/** One capability the probe can claim, with its tier (L0 app only to L3 hook module). */
data class ProbeCapability(val id: String, val tier: String, val available: Boolean, val reason: String?)

/**
 * The answer of the bridge to one [ProbeCommand].
 *
 * @property facts Short key/value facts for the draft profile, for example `diag_reachable: true`.
 *   No identifier (IMSI, IMEI, phone number, cell ID) goes in a fact.
 */
data class ProbeAnswer(val found: Boolean, val facts: Map<String, String>, val capabilities: List<ProbeCapability>)

/** Sends the read-only probe commands. The bridge client binds it. */
interface ProbeBridge {
    suspend fun query(command: ProbeCommand): ProbeAnswer
}

/** One problem of the draft profile. */
data class LintIssue(val error: Boolean, val message: String)

/** The device profile linter. The profile module binds it. */
interface ProfileLinter {
    fun lint(yaml: String): List<LintIssue>
}

/** What the phone says about itself. Model names are not personal identifiers. */
data class DeviceFacts(val manufacturer: String, val model: String, val sdk: Int)

/** Writes the draft profile to a document the user picked. Nothing is uploaded. */
class ProfileDocumentWriter internal constructor(private val write: (Uri, String) -> Boolean) {
    @Inject
    constructor(@ApplicationContext context: Context) : this({ uri, text ->
        runCatching {
            context.contentResolver.openOutputStream(uri, "wt")?.use { it.write(text.toByteArray(Charsets.UTF_8)) } != null
        }.getOrDefault(false)
    })

    fun save(uri: Uri, text: String): Boolean = write(uri, text)
}

/** Builds the draft profile YAML and runs the checks that need no linter. */
object ProfileDraft {
    /** The key that a draft never contains. Only a person adds NV write rules, after review. */
    const val FORBIDDEN_KEY: String = "nv_allowlist"

    fun yaml(device: DeviceFacts, facts: Map<ProbeStep, Map<String, String>>, capabilities: List<ProbeCapability>): String =
        buildString {
            appendLine("# Draft device profile from the NightJar probe. Review it before use.")
            appendLine("# The probe only read the phone. This draft has no NV write rules.")
            appendLine("schema: 1")
            appendLine("device:")
            appendLine("  manufacturer: ${quote(device.manufacturer)}")
            appendLine("  model: ${quote(device.model)}")
            appendLine("  android_sdk: ${device.sdk}")
            appendLine("probe:")
            ProbeStep.entries.forEach { step ->
                val stepFacts = facts[step].orEmpty().filterKeys { safeKey(it) }
                appendLine("  ${step.name.lowercase(Locale.ROOT)}:")
                if (stepFacts.isEmpty()) appendLine("    found: false")
                stepFacts.toSortedMap().forEach { (key, value) -> appendLine("    $key: ${quote(value)}") }
            }
            appendLine("capabilities:")
            if (capabilities.isEmpty()) appendLine("  []")
            capabilities.forEach { cap ->
                appendLine("  - id: ${quote(cap.id)}")
                appendLine("    tier: ${quote(cap.tier)}")
                appendLine("    available: ${cap.available}")
                cap.reason?.let { appendLine("    reason: ${quote(it)}") }
            }
        }

    /** The checks of the app itself: no NV write rules, a model name, at least one capability. */
    fun builtInIssues(yaml: String, device: DeviceFacts, capabilities: List<ProbeCapability>): List<BuiltInIssue> = buildList {
        if (yaml.lineSequence().any { it.trimStart().startsWith("$FORBIDDEN_KEY:") }) add(BuiltInIssue.HAS_NV_ALLOWLIST)
        if (device.model.isBlank()) add(BuiltInIssue.NO_MODEL)
        if (capabilities.isEmpty()) add(BuiltInIssue.NO_CAPABILITIES)
    }

    /** A fact key is lower case letters, digits and `_`, and is never the forbidden key. */
    private fun safeKey(key: String): Boolean =
        key.isNotEmpty() && key.length <= MAX_KEY && key != FORBIDDEN_KEY && key.all { it in 'a'..'z' || it in '0'..'9' || it == '_' }

    /** A double-quoted YAML scalar. Control characters become spaces. */
    private fun quote(value: String): String {
        val clean = value.take(MAX_VALUE).map { if (it.isISOControl()) ' ' else it }.joinToString("")
        return "\"" + clean.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
    }

    private const val MAX_KEY = 48
    private const val MAX_VALUE = 200
}

/** The checks of [ProfileDraft.builtInIssues]. */
enum class BuiltInIssue { HAS_NV_ALLOWLIST, NO_MODEL, NO_CAPABILITIES }

/** The probe sources. Without a binding, the probe says that it is not available. */
@Module
@InstallIn(SingletonComponent::class)
internal abstract class ProbeSourcesModule {
    @BindsOptionalOf
    abstract fun bridge(): ProbeBridge

    @BindsOptionalOf
    abstract fun linter(): ProfileLinter
}
