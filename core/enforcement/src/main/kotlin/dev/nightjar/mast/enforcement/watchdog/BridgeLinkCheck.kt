package dev.nightjar.mast.enforcement.watchdog

import dagger.Binds
import dagger.BindsOptionalOf
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import dev.nightjar.mast.core.api.action.ActionPlugin
import dev.nightjar.mast.core.api.action.PreflightResult
import dev.nightjar.mast.dal.api.capability.CapabilityId
import dev.nightjar.mast.dal.api.plugin.RefuseReason
import dev.nightjar.mast.enforcement.runtime.ActionFacts
import dev.nightjar.mast.enforcement.runtime.PreflightCheck
import dev.nightjar.mast.enforcement.runtime.PreflightContext
import javax.inject.Inject
import javax.inject.Provider

/**
 * Refuses a new plan of an action that needs the bridge while the bridge watchdog says the bridge
 * is lost.
 *
 * An action needs the bridge when its declared capabilities ([dev.nightjar.mast.dal.api.plugin.PluginMeta.requires])
 * hold one of [BRIDGE_CAPABILITIES]. Every other action runs while the bridge is lost: the root
 * helper network-type changes, the MMI forwarding erase, the hook and settings toggles. When such
 * an action does use the bridge after all, its own call fails and the action reports that failure.
 * An action ID that no bound action has counts as not needing the bridge, for the same reason.
 */
class BridgeLinkCheck internal constructor(
    private val needsBridge: (ActionFacts) -> Boolean,
    private val state: () -> BridgeLinkState,
) : PreflightCheck {
    /**
     * The action set comes through a [Provider]: actions can depend on parts of the enforcement
     * runtime, and the runtime holds this check. It is first read at the first check, after the
     * graph is built, and the declared capabilities are cached per action ID from then on.
     */
    @Inject
    constructor(watchdog: BridgeWatchdog, actions: Provider<Set<@JvmSuppressWildcards ActionPlugin>>) : this(
        needsBridge = BridgeNeeds(actions)::of,
        state = { watchdog.state.value },
    )

    override val name: String = NAME

    /** True while the watchdog says that the bridge is lost or not connected yet. */
    override val systemDown: Boolean get() = state() !is BridgeLinkState.Connected

    override suspend fun check(context: PreflightContext): PreflightResult {
        val current = state()
        if (current is BridgeLinkState.Connected) return PreflightResult.Ready
        if (!needsBridge(context.action)) return PreflightResult.Ready
        val reason = (current as BridgeLinkState.Degraded).reason
        return PreflightResult.Refused(RefuseReason.NOT_AVAILABLE, "the bridge is not connected: $reason")
    }

    /** Looks up, once, which bound actions declare a bridge capability. */
    private class BridgeNeeds(private val actions: Provider<Set<ActionPlugin>>) {
        // Built on the first check. A set of IDs; concurrent first checks build the same value.
        @Volatile
        private var bridgeActions: Set<String>? = null

        fun of(facts: ActionFacts): Boolean {
            val ids = bridgeActions ?: actions.get()
                .filter { needsBridge(it.meta.requires) }
                .mapTo(HashSet()) { it.meta.id }
                .also { bridgeActions = it }
            return facts.actionId in ids
        }
    }

    companion object {
        /** The check name in abort reasons. */
        const val NAME: String = "bridge_link"

        /**
         * The catalog capabilities that only the bridge gives: the guarded modem setting writer and
         * its reads, the partition backup, the DIAG log mask, the modem configuration selection and
         * the egress firewall. They match the controls that wait for the bridge in the app. The
         * enforcement module cannot import the app, so `BridgeCapabilityAgreementTest` in the app
         * keeps the two lists equal.
         */
        val BRIDGE_CAPABILITIES: Set<CapabilityId> = setOf(
            CapabilityId("ctl.nv.write"),
            CapabilityId("ctl.nv.delete"),
            CapabilityId("ctl.nv.write_live"),
            CapabilityId("ctl.backup.partitions"),
            CapabilityId("ctl.diag.mask"),
            CapabilityId("ctl.pdc.select"),
            CapabilityId("ctl.firewall.egress"),
            CapabilityId("ctl.location.mdt"),
            CapabilityId("ctl.location.lpp"),
            CapabilityId("ctl.location.supl_legacy"),
            CapabilityId("obs.efs.read"),
        )

        /** True when [requires] holds a capability that only the bridge gives. */
        fun needsBridge(requires: Set<CapabilityId>): Boolean = requires.any { it in BRIDGE_CAPABILITIES }
    }
}

/** Adds [BridgeLinkCheck] to the preflight set and declares the optional [BridgeLink]. */
@Module
@InstallIn(SingletonComponent::class)
abstract class WatchdogModule {
    @Binds
    @IntoSet
    abstract fun bridgeLinkCheck(check: BridgeLinkCheck): PreflightCheck

    @BindsOptionalOf
    abstract fun bridgeLink(): BridgeLink
}
