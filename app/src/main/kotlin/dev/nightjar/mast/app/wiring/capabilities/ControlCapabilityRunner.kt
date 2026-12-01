package dev.nightjar.mast.app.wiring.capabilities

import dev.nightjar.mast.core.api.action.ActionPlugin
import dev.nightjar.mast.core.api.feature.FeatureDescriptor
import dev.nightjar.mast.dal.api.capability.Availability
import dev.nightjar.mast.dal.api.capability.CapabilityId
import dev.nightjar.mast.dal.api.capability.CapabilityKind
import dev.nightjar.mast.dal.api.plugin.CORE_API_LEVEL
import dev.nightjar.mast.dal.api.plugin.PluginMeta
import dev.nightjar.mast.dal.registry.capability.CapabilityRegistry
import dev.nightjar.mast.dal.registry.capability.ProfileInput
import dev.nightjar.mast.dal.registry.capability.ProviderInput
import dev.nightjar.mast.dal.registry.capability.ProviderKind
import dev.nightjar.mast.dal.registry.capability.isUsable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Puts the control mechanisms of this phone into the capability registry.
 *
 * A control capability is usable only when both are true:
 * - its mechanism is present on this phone (the claim of its [ControlMechanism]), and
 * - an installed action plug-in needs it ([actionNeeds]), so a switch on the screen always has an
 *   action behind it. A capability that no action needs gets the claim [ControlClaims.NO_ACTION].
 *
 * Order of work:
 * - At start it sets the matched device profile in the registry ([CapabilityRegistry.setProfile]).
 *   No match, or a profile that cannot be read, sets no profile.
 * - It reads the capabilities that the installed actions need. A read that fails gives none.
 * - Then, at each change of the [facts] (root check, bridge state, hook, broken binder methods),
 *   it puts one provider per mechanism into the registry. Each one replaces the last claims of
 *   that mechanism, so the Protect and modem rule screens follow the registry.
 * - A mechanism whose claims throw marks all its capabilities as failed. The other mechanisms are
 *   not affected.
 *
 * The runner changes nothing on the phone. It only reports what the app can change.
 */
class ControlCapabilityRunner(
    private val mechanisms: List<ControlMechanism>,
    private val registry: CapabilityRegistry,
    private val facts: Flow<ControlFacts>,
    private val profile: () -> ProfileInput?,
    private val actionNeeds: suspend () -> Set<CapabilityId>,
    private val scope: CoroutineScope,
    private val log: (String, Throwable?) -> Unit = { _, _ -> },
) {
    private val started = AtomicBoolean(false)

    /** The control capabilities that the installed actions need. Empty until [start] read them. */
    @Volatile
    var needs: Set<CapabilityId> = emptySet()
        private set

    /** Starts the runner. Returns false when it was already started. */
    fun start(): Boolean {
        if (!started.compareAndSet(false, true)) return false
        scope.launch {
            applyProfile()
            needs = loadNeeds()
            facts.distinctUntilChanged().collect { publish(it) }
        }
        return true
    }

    private fun applyProfile() {
        val selected = try {
            profile()
        } catch (e: CancellationException) {
            throw e
        } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
            log("The device profile could not be read for the capability registry.", e)
            null
        }
        try {
            registry.setProfile(selected)
            log("Device profile ${selected?.profileId ?: "none"} set in the capability registry.", null)
        } catch (e: RuntimeException) {
            log("The registry refused the device profile.", e)
        }
    }

    private suspend fun loadNeeds(): Set<CapabilityId> = try {
        actionNeeds().also { log("The installed actions need ${it.size} control capabilities.", null) }
    } catch (e: CancellationException) {
        throw e
    } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
        log("The capabilities of the installed actions could not be read. No control is offered.", e)
        emptySet()
    }

    /** Puts the claims of every mechanism for [facts] into the registry. */
    fun publish(facts: ControlFacts) {
        val needed = needs
        var usable = 0
        for (mechanism in mechanisms) {
            val input = inputFor(mechanism, facts, needed)
            usable += input.claims.values.count { it.status.isUsable() }
            try {
                registry.putProvider(input)
            } catch (e: RuntimeException) {
                log("The registry refused the control mechanism ${mechanism.id}.", e)
            }
        }
        log(
            "Control mechanisms: $usable usable capabilities, root ${facts.rootGranted}, bridge ${facts.bridge}, " +
                "hook ${facts.hookLoaded}.",
            null,
        )
    }

    companion object {
        /** The plug-in version of the control mechanism providers. */
        const val PROVIDER_VERSION: Int = 1

        /**
         * The registry input of [mechanism] for [facts]. Only the capabilities of the mechanism are
         * claimed. A control capability outside [needs] gets [ControlClaims.NO_ACTION]. Claims that throw
         * give a failed claim for each capability.
         */
        fun inputFor(mechanism: ControlMechanism, facts: ControlFacts, needs: Set<CapabilityId>): ProviderInput {
            val owned: Set<CapabilityId> = mechanism.capabilities
            val raw: Map<CapabilityId, Availability> = try {
                mechanism.claims(facts)
            } catch (@Suppress("TooGenericExceptionCaught") e: RuntimeException) {
                owned.associateWith { ControlClaims.PROBE_FAILED }
            }
            val claims = LinkedHashMap<CapabilityId, Availability>()
            for (id in owned) {
                val claim = raw[id]
                when {
                    // Only control capabilities are counted in the needs; an OEM capability
                    // keeps the claim of its mechanism.
                    id !in needs && id.kind == CapabilityKind.CTL -> claims[id] = ControlClaims.NO_ACTION
                    claim != null -> claims[id] = claim
                }
            }
            return ProviderInput(
                meta = PluginMeta(
                    id = mechanism.id,
                    version = PROVIDER_VERSION,
                    apiLevels = CORE_API_LEVEL..CORE_API_LEVEL,
                    requires = emptySet(),
                    provides = owned,
                ),
                kind = ProviderKind.BACKEND,
                claims = claims,
            )
        }

        /**
         * The control capabilities that [actions] need: the capabilities in each action's
         * registration, and the required and alternative capabilities of the feature that each
         * action serves, from [features]. Only control capabilities (`ctl.*`) count.
         */
        fun needsOf(actions: Collection<ActionPlugin>, features: Collection<FeatureDescriptor>): Set<CapabilityId> {
            val byFeature = features.groupBy { it.id }
            val out = LinkedHashSet<CapabilityId>()
            for (action in actions) {
                out += action.meta.requires
                for (feature in byFeature[action.featureId].orEmpty()) {
                    out += feature.requires.all
                    out += feature.requires.any
                }
            }
            return out.filterTo(LinkedHashSet()) { it.kind == CapabilityKind.CTL }
        }
    }
}
