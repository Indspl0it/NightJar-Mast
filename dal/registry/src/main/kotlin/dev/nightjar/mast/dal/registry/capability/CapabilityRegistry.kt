package dev.nightjar.mast.dal.registry.capability

import dev.nightjar.mast.dal.api.capability.CapabilityId
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Holds the merge inputs and the merged capability map.
 *
 * Every input change recomputes the map at once, in the calling thread, so the new map is on
 * [availability] before the update call returns. [availability] emits only when the map changes,
 * because a state flow drops a value that is equal to the current one. The map compares by content.
 *
 * Updates are serialized. A transform that throws leaves the inputs and both flows unchanged.
 */
class CapabilityRegistry(initial: MergeInputs = MergeInputs.EMPTY) {
    private val lock = Any()
    private var currentInputs: MergeInputs = initial
    private val first: MergeResult = CapabilityMerger.merge(initial)
    private val availabilityState = MutableStateFlow(first.availability)
    private val reportState = MutableStateFlow(first.report)

    /** The report of the last merge, before the refused providers are added. */
    private var mergeReport: MergeReport = first.report

    /** Providers that [putProvider] refused at its limit, at most [CapabilityMerger.MAX_RECORDED]. */
    private val refused = ArrayList<IgnoredInput>()
    private var refusedNotListed = 0

    /** The merged map: exactly one entry per capability. */
    val availability: StateFlow<Map<CapabilityId, MergedAvailability>> = availabilityState.asStateFlow()

    /** The decision trace of the last merge, for the Health screen. */
    val report: StateFlow<MergeReport> = reportState.asStateFlow()

    /** The inputs of the last merge. */
    val inputs: MergeInputs
        get() = synchronized(lock) { currentInputs }

    /** The merged availability of [id], or null when the map has no entry for it. */
    operator fun get(id: CapabilityId): MergedAvailability? = availabilityState.value[id]

    /**
     * Applies [transform] to the inputs and recomputes the map. Inputs equal to the current ones
     * change nothing. Returns the merge result for the new inputs.
     */
    fun update(transform: (MergeInputs) -> MergeInputs): MergeResult = synchronized(lock) {
        val next = transform(currentInputs)
        if (next == currentInputs) {
            return@synchronized MergeResult(availabilityState.value, reportState.value)
        }
        val merged = CapabilityMerger.merge(next)
        currentInputs = next
        mergeReport = merged.report
        val result = MergeResult(merged.availability, withRefused(merged.report))
        availabilityState.value = result.availability
        reportState.value = result.report
        result
    }

    /**
     * Replaces the provider with the same plug-in name and kind as [provider], or adds it. Use it
     * when a backend or extension probes again, for example after a bridge restart or a modem update.
     * A new provider above [MAX_HELD_PROVIDERS] is not added, so the inputs stay bounded. The report
     * then lists it as ignored over the limit, or counts it when the list is full.
     */
    fun putProvider(provider: ProviderInput): MergeResult = synchronized(lock) {
        val others = currentInputs.providers.filterNot { it.meta.id == provider.meta.id && it.kind == provider.kind }
        if (others.size < MAX_HELD_PROVIDERS) {
            return@synchronized update { it.copy(providers = others + provider) }
        }
        if (refused.size < CapabilityMerger.MAX_RECORDED) {
            val name = provider.meta.id.take(CapabilityMerger.MAX_NAME_LENGTH)
            refused += IgnoredInput(name, null, IgnoreCause.OVER_LIMIT)
        } else {
            refusedNotListed = saturatingAdd(refusedNotListed, 1)
        }
        reportState.value = withRefused(mergeReport)
        MergeResult(availabilityState.value, reportState.value)
    }

    /** Adds the refused providers to [report], keeping the list bound and counting the rest. */
    private fun withRefused(report: MergeReport): MergeReport {
        if (refused.isEmpty() && refusedNotListed == 0) return report
        val room = (CapabilityMerger.MAX_RECORDED - report.ignoredInputs.size).coerceAtLeast(0)
        val shown = refused.take(room)
        val notShown = saturatingAdd(refused.size - shown.size, refusedNotListed)
        return report.copy(
            ignoredInputs = report.ignoredInputs + shown,
            droppedCount = saturatingAdd(report.droppedCount, notShown),
        )
    }

    private fun saturatingAdd(a: Int, b: Int): Int {
        val sum = a.toLong() + b.toLong()
        return if (sum > Int.MAX_VALUE) Int.MAX_VALUE else sum.toInt()
    }

    /** Removes every provider with plug-in name [id]. */
    fun removeProvider(id: String): MergeResult = update { inputs ->
        inputs.copy(providers = inputs.providers.filterNot { it.meta.id == id })
    }

    /** Sets the selected device profile, or clears it with null. */
    fun setProfile(profile: ProfileInput?): MergeResult = update { it.copy(profile = profile) }

    /**
     * Sets the runtime probe result for [id], or clears it with null. A new capability above
     * [CapabilityMerger.MAX_RUNTIME_PROBES] is not added, so the inputs stay bounded.
     */
    fun setRuntimeProbe(id: CapabilityId, probe: RuntimeProbe?): MergeResult = update { inputs ->
        when {
            probe == null -> inputs.copy(runtime = inputs.runtime - id)
            id !in inputs.runtime && inputs.runtime.size >= CapabilityMerger.MAX_RUNTIME_PROBES -> inputs
            else -> inputs.copy(runtime = inputs.runtime + (id to probe))
        }
    }

    /** Sets the install state, for example when the boot module or the LSPosed hook loads. */
    fun setInstallState(install: InstallState): MergeResult = update { it.copy(install = install) }

    companion object {
        /**
         * The most providers that [putProvider] holds. It is above [CapabilityMerger.MAX_PROVIDERS],
         * so the merge report can still show the providers over the merge limit.
         */
        const val MAX_HELD_PROVIDERS: Int = CapabilityMerger.MAX_PROVIDERS * 2
    }
}
