package dev.nightjar.mast.dal.api.fakes

import dev.nightjar.mast.dal.api.capability.Availability
import dev.nightjar.mast.dal.api.capability.CapabilityId
import dev.nightjar.mast.dal.api.model.DeviceProfileView
import dev.nightjar.mast.dal.api.model.ProbeContext
import dev.nightjar.mast.dal.api.plugin.Plugin
import dev.nightjar.mast.dal.api.plugin.PluginMeta
import dev.nightjar.mast.dal.api.provider.OemExtension
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.update
import nightjar.contract.v1.NormalizedEvent

/**
 * An in-memory [OemExtension].
 *
 * [matches] is true for a profile whose `profileId` is in [matchingProfileIds]. [events] emits the
 * scripted events and then the events from [append], in order, and stays open like a live source.
 * Every collector receives the same events in the same order. An injected fault makes [probe] throw
 * [FakeFaultException].
 *
 * @param vendor The device family name.
 * @param matchingProfileIds The device profile IDs that this extension supports.
 * @param probeResult The map that [probe] returns.
 * @param events The scripted events.
 * @param actions The action plug-ins that [actions] returns.
 * @param uiContributionIds The IDs that [uiContributionIds] returns.
 */
public class FakeOemExtension(
    override val vendor: String = "fake_vendor",
    matchingProfileIds: Set<String> = emptySet(),
    probeResult: Map<CapabilityId, Availability> = emptyMap(),
    events: List<NormalizedEvent> = emptyList(),
    actions: List<Plugin> = emptyList(),
    uiContributionIds: Set<String> = emptySet(),
    override val meta: PluginMeta = fakeMeta("fake_oem_extension"),
) : OemExtension {
    private val log = MutableStateFlow(events.toList())
    private val profileIds: Set<String> = matchingProfileIds.toSet()
    private val actionList: List<Plugin> = actions.toList()
    private val uiIds: Set<String> = uiContributionIds.toSet()

    /** The calls on this fake. */
    public val callLog: FakeCallLog = FakeCallLog()

    /** The injected faults, keyed by method name. */
    public val faults: FakeFaults = FakeFaults(METHODS)

    /** The map that [probe] returns. */
    @Volatile public var probeResult: Map<CapabilityId, Availability> = probeResult.toMap()

    /** Appends [event] to the event list. Running and later collectors receive it in order. */
    public fun append(event: NormalizedEvent) {
        log.update { it + event }
    }

    override fun matches(profile: DeviceProfileView): Boolean {
        callLog.record("matches", profile)
        return profile.profileId in profileIds
    }

    override suspend fun probe(ctx: ProbeContext): Map<CapabilityId, Availability> {
        callLog.record("probe", ctx)
        val fault = faults.take("probe")
        if (fault != null) {
            if (fault == FakeFault.Hang) awaitCancellation()
            throw FakeFaultException(fault, "probe")
        }
        return probeResult
    }

    override fun events(): Flow<NormalizedEvent> {
        callLog.record("events")
        return eventFlow()
    }

    private fun eventFlow(): Flow<NormalizedEvent> = flow {
        var index = 0
        while (true) {
            val snapshot = log.first { it.size > index }
            emit(snapshot[index])
            index += 1
        }
    }

    override fun actions(): List<Plugin> {
        callLog.record("actions")
        return actionList
    }

    override fun uiContributionIds(): Set<String> {
        callLog.record("uiContributionIds")
        return uiIds
    }

    public companion object {
        /** The method names that accept faults. */
        public val METHODS: Set<String> = setOf("probe")
    }
}
