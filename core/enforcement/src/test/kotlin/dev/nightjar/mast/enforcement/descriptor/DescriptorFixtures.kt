package dev.nightjar.mast.enforcement.descriptor

import dev.nightjar.mast.core.api.action.ActionPlugin
import dev.nightjar.mast.core.api.action.ActualState
import dev.nightjar.mast.core.api.action.ApplyResult
import dev.nightjar.mast.core.api.action.ChangeKind
import dev.nightjar.mast.core.api.action.DesiredState
import dev.nightjar.mast.core.api.action.Plan
import dev.nightjar.mast.core.api.action.PlanOutcome
import dev.nightjar.mast.core.api.action.PreflightResult
import dev.nightjar.mast.core.api.action.RevertResult
import dev.nightjar.mast.core.api.action.Target
import dev.nightjar.mast.core.api.action.VerifyResult
import dev.nightjar.mast.core.api.model.entity.JournalRecord
import dev.nightjar.mast.dal.api.capability.Availability
import dev.nightjar.mast.dal.api.capability.AvailabilityConfidence
import dev.nightjar.mast.dal.api.capability.AvailabilityStatus
import dev.nightjar.mast.dal.api.capability.CapabilityId
import dev.nightjar.mast.dal.api.capability.InstallLevel
import dev.nightjar.mast.dal.api.plugin.CORE_API_LEVEL
import dev.nightjar.mast.dal.api.plugin.PluginMeta
import dev.nightjar.mast.dal.api.plugin.TxnId
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException

/** Descriptors, sources and helpers for the action descriptor tests. All values are synthetic. */
internal object DescriptorFixtures {
    /** The folder with the two sample descriptors in the test resources. */
    val samplesDir: File by lazy {
        val url = checkNotNull(DescriptorFixtures::class.java.classLoader?.getResource("actions/samples")) {
            "The sample descriptors are missing from the test resources."
        }
        File(url.toURI())
    }

    /** The text of the sample descriptor with [id]. */
    fun sample(id: String): String = File(samplesDir, "$id.yaml").readText(Charsets.UTF_8)

    /** The decoded sample descriptor with [id]. */
    fun sampleDescriptor(id: String): ActionDescriptor = ActionDescriptorYaml.decode(sample(id))

    const val NETWORK = "sample_network_block"
    const val MODEM = "sample_modem_setting"

    /** A valid minimal descriptor, for tests that change one line. */
    val MINIMAL: String = """
        id: minimal_action
        feature_id: minimal_feature
        requires:
          all: [ctl.net_type.disable_2g]
        min_install_level: L1
        status: proven
        cost: { text: "@string/minimal_cost", impact: none }
        revert: { type: automatic, text: "@string/minimal_revert" }
        applies: live
        risky: false
        writes_efs2: false
        levels: { watch: "off", guard: "on", lockdown: "on" }
    """.trimIndent()

    /** [yaml] with the first line that starts with [prefix] (after spaces) replaced by [line], keeping the indent. */
    fun replaceLine(yaml: String, prefix: String, line: String): String {
        val lines = yaml.lines().toMutableList()
        val index = lines.indexOfFirst { it.trimStart().startsWith(prefix) }
        check(index >= 0) { "No line starts with \"$prefix\"." }
        val indent = lines[index].takeWhile { it == ' ' }
        lines[index] = indent + line
        return lines.joinToString(separator = "\n")
    }

    /** [yaml] without the first line that starts with [prefix]. */
    fun removeLine(yaml: String, prefix: String): String {
        val lines = yaml.lines().toMutableList()
        val index = lines.indexOfFirst { it.trimStart().startsWith(prefix) }
        check(index >= 0) { "No line starts with \"$prefix\"." }
        lines.removeAt(index)
        return lines.joinToString(separator = "\n")
    }

    /** A source that lists [files] (file name to text) in the given order. */
    fun source(vararg files: Pair<String, String>): ActionAssetSource = ActionAssetSource {
        files.map { (name, text) ->
            ActionAsset("actions/$name", name) { ByteArrayInputStream(text.toByteArray(Charsets.UTF_8)) }
        }
    }

    /** A source whose entry [name] fails to open. */
    fun unreadable(name: String): ActionAsset = ActionAsset("actions/$name", name) { throw IOException("disk error") }

    fun cap(value: String): CapabilityId = CapabilityId(value)

    fun state(status: AvailabilityStatus, reasonKey: String = "", level: InstallLevel? = null): Availability =
        Availability(status, reasonKey, level, AvailabilityConfidence.PROBED)

    /** A snapshot where every ID in [usable] is available, at install level [level]. */
    fun snapshot(level: InstallLevel?, vararg usable: String): CapabilitySnapshot =
        CapabilitySnapshot(usable.associate { cap(it) to state(AvailabilityStatus.AVAILABLE) }, level)
}

/**
 * An action plug-in for the binding checks. The descriptor code reads only [meta] and [featureId].
 * The action steps are never called in these tests, so each one fails loudly.
 */
internal class BindingPlugin(
    id: String,
    override val featureId: String,
) : ActionPlugin {
    override val meta: PluginMeta = PluginMeta(id, 1, CORE_API_LEVEL..CORE_API_LEVEL, emptySet(), emptySet())
    override val signallingCost: Boolean = false

    override suspend fun changeKind(desired: DesiredState): ChangeKind = notUsed()

    override suspend fun observe(target: Target): ActualState = notUsed()

    override suspend fun plan(desired: DesiredState, actual: ActualState): PlanOutcome = notUsed()

    override suspend fun preflight(plan: Plan): PreflightResult = notUsed()

    override suspend fun apply(plan: Plan, txn: TxnId): ApplyResult = notUsed()

    override suspend fun verify(plan: Plan): VerifyResult = notUsed()

    override suspend fun revert(record: JournalRecord): RevertResult = notUsed()

    private fun notUsed(): Nothing = throw AssertionError("The descriptor tests never run an action step.")
}
