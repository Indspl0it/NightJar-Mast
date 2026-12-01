package dev.nightjar.mast.oem.oplus.ext

import dev.nightjar.mast.dal.api.capability.Availability
import dev.nightjar.mast.dal.api.capability.AvailabilityConfidence
import dev.nightjar.mast.dal.api.capability.AvailabilityStatus
import dev.nightjar.mast.dal.api.capability.CapabilityId
import dev.nightjar.mast.dal.api.capability.CapabilityReasons
import dev.nightjar.mast.dal.api.capability.InstallLevel
import dev.nightjar.mast.dal.api.model.DeviceProfileView
import dev.nightjar.mast.dal.api.model.ProbeContext
import dev.nightjar.mast.dal.api.plugin.CORE_API_LEVEL
import dev.nightjar.mast.dal.api.plugin.Plugin
import dev.nightjar.mast.dal.api.plugin.PluginMeta
import dev.nightjar.mast.dal.api.provider.OemExtension
import dev.nightjar.mast.dal.api.provider.extra.HookPolicyChannel
import dev.nightjar.mast.dal.api.provider.extra.HookState
import dev.nightjar.mast.oem.oplus.keylog.KeyLogEventTranslator
import dev.nightjar.mast.oem.oplus.keylog.KeyLogKind
import dev.nightjar.mast.oem.oplus.ril.OplusRilCapabilities
import dev.nightjar.mast.oem.oplus.ril.OplusScenes
import dev.nightjar.mast.oem.oplus.ril.SubsysRadioMethod
import dev.nightjar.mast.oem.oplus.ui.OplusFakeBsContribution
import dev.nightjar.mast.oem.oplus.ui.OplusHealthSummary
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import nightjar.contract.v1.Confidence
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.PipelineHealth
import nightjar.contract.v1.Source
import java.util.concurrent.atomic.AtomicLong

/**
 * The OPLUS OEM extension: the OnePlus key-log events and the OPLUS RIL extensions, delivered by
 * the LSPosed hook.
 *
 * Activation: the extension is active only when the device profile names `oplus` as its OEM
 * extension ([matches] or [probe] with that profile). Without a profile source, or for another
 * profile, it is not active: [events] gives nothing, [uiContributionIds] is empty and every
 * capability of [CAPABILITIES] is unavailable with the reason "OEM absent". Core features never
 * depend on it.
 *
 * Capabilities ([probe]), checked in this order, the first failing check gives the result:
 * 1. The profile names `oplus`, else unavailable ([CapabilityReasons.OEM_ABSENT]).
 * 2. The install level is L3 and the hook module is present, else unavailable
 *    ([CapabilityReasons.NEEDS_LSPOSED], level L3).
 * 3. The hook module is starting: unverified ([CapabilityReasons.NOT_PROBED]).
 * 4. The hook that serves the capability is installed and healthy, else unavailable with the
 *    reason `hook_unresolved:<hook id>`.
 * 5. Key-log capabilities: the profile names the type and a hook event source exists, else
 *    unavailable ([CapabilityReasons.OEM_ABSENT] or [CapabilityReasons.NEEDS_LSPOSED]).
 * 6. RIL capabilities: the profile lists every `ISubsysRadio` method of the capability
 *    ([OplusProfileFacts.subsysMethods]) and, for the redirect skip, its scene number. Else
 *    unavailable ([CapabilityReasons.OEM_ABSENT]): the call does not work on this build, has no
 *    revert, or has no read-back. The pseudo-cell mode has no method on this extension: it is
 *    always unavailable ([CapabilityReasons.OEM_ABSENT]).
 * 7. Otherwise available.
 *
 * Events ([events]), while active: one hook health event each time an OPLUS hook becomes
 * unresolved or works again. The key-log events are not in this stream: the app puts them on the
 * bus once, through the hook provider with the key-log translation, so this extension does not
 * translate them a second time. The hook event source only tells the probe that key-log events
 * can arrive.
 *
 * Actions: none. The RIL primitives are used by the enforcement actions through their own channel.
 *
 * @param profiles the profile source, or null when the app binds none.
 * @param hooks the hook module channel, or null when the app binds none (hook absent).
 * @param hookEvents the hook event source, or null when the app binds none. Without it the
 *   key-log capabilities are unavailable.
 * @param elapsedNanos the clock of the health events, in nanoseconds of elapsed real time.
 */
class OplusExtension(
    private val profiles: OplusProfileSource?,
    private val hooks: HookPolicyChannel?,
    private val hookEvents: OplusHookEventSource?,
    private val elapsedNanos: () -> Long,
) : OemExtension {
    override val vendor: String = VENDOR

    override val meta: PluginMeta = PluginMeta(
        id = PLUGIN_ID,
        version = VERSION,
        apiLevels = CORE_API_LEVEL..CORE_API_LEVEL,
        requires = emptySet(),
        provides = CAPABILITIES,
    )

    private val activeFacts = MutableStateFlow<OplusProfileFacts?>(null)
    private val healthSeq = AtomicLong()

    /** The facts of the active profile, or null while the extension is not active. */
    val active: StateFlow<OplusProfileFacts?> = activeFacts.asStateFlow()

    override fun matches(profile: DeviceProfileView): Boolean = activate(profile) != null

    override suspend fun probe(ctx: ProbeContext): Map<CapabilityId, Availability> {
        val facts = ctx.profile?.let { activate(it) }
        if (ctx.profile == null) activeFacts.value = null
        val state = if (hooks == null) HookState.ABSENT else hooks.state.value
        val statuses = hooks?.hookStatuses?.value.orEmpty()
        return CAPABILITIES.associateWith { availability(it, facts, ctx.installLevel, state, statuses, hookEvents != null) }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    override fun events(): Flow<NormalizedEvent> = activeFacts.flatMapLatest { facts ->
        if (facts == null) emptyFlow() else healthEvents()
    }

    override fun actions(): List<Plugin> = emptyList()

    override fun uiContributionIds(): Set<String> =
        if (activeFacts.value != null) {
            setOf(OplusHealthSummary.CONTRIBUTION_ID, OplusFakeBsContribution.CONTRIBUTION_ID)
        } else {
            emptySet()
        }

    /** The facts of [profile] when it names `oplus`, else null. Updates the active state. Never throws. */
    private fun activate(profile: DeviceProfileView): OplusProfileFacts? {
        val facts = try {
            profiles?.facts(profile.profileId)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }?.takeIf { it.isOplus }
        activeFacts.value = facts
        return facts
    }

    private fun healthEvents(): Flow<NormalizedEvent> {
        val channel = hooks ?: return emptyFlow()
        return flow {
            var previous: Map<String, HookFit> = emptyMap()
            combine(channel.state, channel.hookStatuses) { state, statuses -> fitByHook(state, statuses) }.collect { now ->
                for ((hook, fit) in now) {
                    val before = previous[hook]
                    // A healthy hook at first sight is not news. Every change is.
                    if (before == fit || (before == null && fit == HookFit.OK)) continue
                    emit(healthEvent(hook, fit))
                }
                previous = now
            }
        }
    }

    /**
     * The health event of [hook]. A hook that works is OK. A hook whose target does not exist on
     * this firmware, or that no process installed, is a limit of this phone: it is OK with the
     * unresolved detail, never DEGRADED. Only a hook that installed and then fails is DEGRADED.
     */
    private fun healthEvent(hook: String, fit: HookFit): NormalizedEvent {
        val now = elapsedNanos().coerceAtLeast(0L)
        return NormalizedEvent(
            seq = healthSeq.incrementAndGet(),
            ts_elapsed_ns = now,
            sim = DEVICE_SIM,
            source = Source.SOURCE_OKL,
            confidence = Confidence.CONFIDENCE_HIGH,
            backend = KeyLogEventTranslator.BACKEND,
            pipeline_health = PipelineHealth(
                component = PipelineHealth.Component.COMPONENT_HOOK,
                component_id = hook,
                state = if (fit == HookFit.FAULT) PipelineHealth.State.STATE_DEGRADED else PipelineHealth.State.STATE_OK,
                detail_code = if (fit == HookFit.OK) "" else unresolvedReason(hook),
                since_elapsed_ns = now,
            ),
        )
    }

    companion object {
        /** The OEM extension name in the device profile, and the vendor name. */
        const val VENDOR: String = "oplus"

        const val PLUGIN_ID: String = "oem_oplus"
        const val VERSION: Int = 1

        /** The hook that reads the OPLUS key-log messages in the phone process. */
        const val KEYLOG_HOOK: String = "oplus_keylog"

        /**
         * The hook that makes the privileged `ISubsysRadio` calls in `com.oplus.subsys`: it serves
         * every RIL capability of this extension (ARFCN filter, cell lock, redirect skip). Its id
         * is the one the hook module reports in the hook statuses.
         */
        const val SUBSYS_RADIO_HOOK: String = "oplus_subsys_radio"

        /** Every OPLUS hook whose health this extension follows. */
        private val HOOKS: List<String> = listOf(KEYLOG_HOOK, SUBSYS_RADIO_HOOK)

        /** The fake base station blocked event of the key log. */
        val FAKE_BS_BLOCKED: CapabilityId = CapabilityId("oem.fakebs.blocked_event")

        /** The frequent paging event of the key log (paging on the SIM that is not the data SIM). */
        val FREQUENT_PAGING: CapabilityId = CapabilityId("oem.paging.frequent_no_dds")

        /** Every capability that this extension serves. */
        val CAPABILITIES: Set<CapabilityId> = setOf(
            FAKE_BS_BLOCKED,
            FREQUENT_PAGING,
            OplusRilCapabilities.FILTER_ARFCN,
            OplusRilCapabilities.LOCK_CELL,
            OplusRilCapabilities.IGNORE_23G,
            OplusRilCapabilities.PSEUDO_CELL,
        )

        private const val DEVICE_SIM = -1
        private const val UNRESOLVED_PREFIX = "hook_unresolved:"

        /** The reason key of a capability whose hook [hook] did not resolve. */
        fun unresolvedReason(hook: String): String = UNRESOLVED_PREFIX + hook

        /** The hook that serves [capability]. */
        internal fun hookOf(capability: CapabilityId): String =
            if (capability == FAKE_BS_BLOCKED || capability == FREQUENT_PAGING) KEYLOG_HOOK else SUBSYS_RADIO_HOOK

        /**
         * For each OPLUS hook, true when it is unresolved: not installed in any process, or not
         * healthy. Empty while the hook module is absent or starting: nothing is known then.
         */
        internal fun unresolvedByHook(state: HookState, statuses: Map<String, PipelineHealth>): Map<String, Boolean> {
            if (state != HookState.ACTIVE && state != HookState.DEGRADED) return emptyMap()
            return HOOKS.associateWith { statuses[it]?.state != PipelineHealth.State.STATE_OK }
        }

        /**
         * For each OPLUS hook, how it fits this phone. Empty while the hook module is absent or
         * starting: nothing is known then.
         * - [HookFit.OK]: the hook works.
         * - [HookFit.MISSING]: no process installed it, or its target does not exist on this
         *   firmware. A limit of the phone, not a fault.
         * - [HookFit.FAULT]: the hook installed but is degraded, down for another reason or
         *   switched itself off.
         */
        internal fun fitByHook(state: HookState, statuses: Map<String, PipelineHealth>): Map<String, HookFit> {
            if (state != HookState.ACTIVE && state != HookState.DEGRADED) return emptyMap()
            return HOOKS.associateWith { hook ->
                val health = statuses[hook]
                when {
                    health == null -> HookFit.MISSING
                    health.state == PipelineHealth.State.STATE_OK -> HookFit.OK
                    health.state == PipelineHealth.State.STATE_DOWN && health.detail_code == DETAIL_UNRESOLVED -> HookFit.MISSING
                    else -> HookFit.FAULT
                }
            }
        }

        /** The detail code the hook link gives a hook whose target does not exist on this firmware. */
        internal const val DETAIL_UNRESOLVED: String = "unresolved"

        /** The availability of [capability]. See the class description for the order of the checks. */
        internal fun availability(
            capability: CapabilityId,
            facts: OplusProfileFacts?,
            level: InstallLevel,
            state: HookState,
            statuses: Map<String, PipelineHealth>,
            hasHookEvents: Boolean = true,
        ): Availability {
            if (facts == null || !facts.isOplus) return unavailable(CapabilityReasons.OEM_ABSENT, null)
            if (level < InstallLevel.L3 || state == HookState.ABSENT) return unavailable(CapabilityReasons.NEEDS_LSPOSED, InstallLevel.L3)
            if (state == HookState.LOADING) {
                return Availability(AvailabilityStatus.UNVERIFIED, CapabilityReasons.NOT_PROBED, null, AvailabilityConfidence.INFERRED)
            }
            val hook = hookOf(capability)
            if (unresolvedByHook(state, statuses)[hook] != false) return unavailable(unresolvedReason(hook), null)
            val kind = when (capability) {
                FAKE_BS_BLOCKED -> KeyLogKind.FAKE_BS_BLOCKED
                FREQUENT_PAGING -> KeyLogKind.FREQUENT_PAGING
                else -> null
            }
            if (kind != null) {
                if (!facts.keyLogTypes.names(kind)) return unavailable(CapabilityReasons.OEM_ABSENT, null)
                if (!hasHookEvents) return unavailable(CapabilityReasons.NEEDS_LSPOSED, InstallLevel.L3)
            } else if (!rilSupported(capability, facts)) {
                // The pseudo cell mode has no request path on this OEM radio layer. This extension is
                // the one claimer of the capability, so it also gives the one reason text.
                val reason = if (capability == OplusRilCapabilities.PSEUDO_CELL) NOT_IMPLEMENTED_REASON else CapabilityReasons.OEM_ABSENT
                return unavailable(reason, null)
            }
            return Availability(AvailabilityStatus.AVAILABLE, AVAILABLE_REASON, null, AvailabilityConfidence.PROBED)
        }

        /**
         * True when the profile lists every method of the RIL [capability] and, for the redirect
         * skip, its scene number. The pseudo-cell mode has no method here, so it is never supported.
         */
        internal fun rilSupported(capability: CapabilityId, facts: OplusProfileFacts): Boolean {
            if (capability == OplusRilCapabilities.PSEUDO_CELL) return false
            val methods = SubsysRadioMethod.entries.filter { it.capability == capability }.map { it.methodName }
            if (methods.isEmpty() || !facts.subsysMethods.containsAll(methods)) return false
            return capability != OplusRilCapabilities.IGNORE_23G || OplusScenes.ignoreRedirectScene(facts) != null
        }

        private const val AVAILABLE_REASON = "ok"

        /** The reason of a capability that this phone has no request path for. */
        internal const val NOT_IMPLEMENTED_REASON: String = "cap_reason_not_implemented"

        private fun unavailable(reason: String, level: InstallLevel?) =
            Availability(AvailabilityStatus.UNAVAILABLE, reason, level, AvailabilityConfidence.PROBED)
    }
}

/** How an OPLUS hook fits this phone. See [OplusExtension.fitByHook]. */
internal enum class HookFit { OK, MISSING, FAULT }
