package dev.nightjar.mast.app.wiring.onboarding

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import dev.nightjar.mast.backend.bridgeclient.health.BridgeAvailability
import dev.nightjar.mast.backend.bridgeclient.health.BridgeAvailabilityState
import dev.nightjar.mast.backend.bridgeclient.health.BridgeHealthMonitor
import dev.nightjar.mast.backend.bridgeclient.health.RootCheck
import dev.nightjar.mast.core.api.feature.FeatureDescriptor
import dev.nightjar.mast.core.api.feature.FeatureDescriptorSource
import dev.nightjar.mast.core.api.service.detection.CapabilityRegistry
import dev.nightjar.mast.dal.api.capability.Availability
import dev.nightjar.mast.dal.api.capability.AvailabilityStatus
import dev.nightjar.mast.dal.api.capability.CapabilityCatalog
import dev.nightjar.mast.dal.api.capability.CapabilityId
import dev.nightjar.mast.dal.api.capability.CapabilityRequirement
import dev.nightjar.mast.dal.api.capability.InstallLevel
import dev.nightjar.mast.dal.api.capability.Tier
import dev.nightjar.mast.dal.api.provider.extra.HookPolicyChannel
import dev.nightjar.mast.dal.api.provider.extra.HookState
import dev.nightjar.mast.ui.onboarding.check.model.CapabilityCheck
import dev.nightjar.mast.ui.onboarding.check.model.DeviceCheckSource
import dev.nightjar.mast.ui.onboarding.check.model.FeatureAvailability
import dev.nightjar.mast.ui.onboarding.check.model.ProbeResult
import dev.nightjar.mast.ui.onboarding.check.model.ProbeSnapshot
import dev.nightjar.mast.ui.onboarding.check.model.RootState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import java.util.Optional
import dev.nightjar.mast.core.api.service.detection.FeatureAvailability as RegistryFeature

/** What the device check reads from the app, at one moment. */
data class AppDeviceCheckInputs(
    val bridge: BridgeAvailability,
    val tier: Tier?,
    val installLevels: Set<InstallLevel>,
    val availability: Map<CapabilityId, Availability>,
    val hook: HookState?,
)

/** One feature descriptor with the plain title that the screen shows. */
data class TitledFeature(val descriptor: FeatureDescriptor, val title: String)

/**
 * Turns the app state into the device check probe. Pure, so the rules have unit tests.
 *
 * - The probe runs until the root check has a result.
 * - Root: granted gives granted; denied, or no `su` on the phone, gives denied (the no-root banner);
 *   a check that did not finish gives not granted.
 * - Tier: the tier of the capability registry. Before the registry assigns one, the lowest tier
 *   (framework only) is shown, never a higher one.
 * - Modem data: the root bridge is up with the modem diagnostic port. Network type control: its
 *   capability is available.
 * - Boot module: level 2 is present; not known before the registry reports a tier or a level.
 * - LSPosed: the hook is active or degraded; absent is no; starting or no hook channel is not known.
 * - Features: each descriptor resolved against the registry. A feature works without root when
 *   every capability it names typically works at the framework-only tier.
 */
object AppDeviceCheckRules {
    val NET_TYPE_CONTROL: CapabilityId = CapabilityId("ctl.net_type.allowed_types")

    fun snapshot(
        inputs: AppDeviceCheckInputs,
        features: List<TitledFeature>,
        resolve: (CapabilityRequirement) -> RegistryFeature,
    ): ProbeSnapshot {
        val root = inputs.bridge.rootCheck ?: return ProbeSnapshot.Running
        val known = inputs.tier != null || inputs.installLevels.isNotEmpty()
        val result = ProbeResult(
            tier = inputs.tier ?: Tier.T5,
            root = rootState(root),
            modemData = CapabilityCheck(available = inputs.bridge.state == BridgeAvailabilityState.UP),
            radioControl = CapabilityCheck(available = usable(inputs.availability[NET_TYPE_CONTROL])),
            bootModuleInstalled = if (known) InstallLevel.L2 in inputs.installLevels else null,
            lsposedActive = when (inputs.hook) {
                HookState.ACTIVE, HookState.DEGRADED -> true
                HookState.ABSENT -> false
                HookState.LOADING, null -> null
            },
            features = features.map { feature(it, resolve) },
        )
        return ProbeSnapshot.Done(result)
    }

    fun rootState(check: RootCheck): RootState = when (check) {
        RootCheck.GRANTED -> RootState.GRANTED
        RootCheck.DENIED, RootCheck.ABSENT -> RootState.DENIED
        RootCheck.UNKNOWN -> RootState.NOT_GRANTED
    }

    fun worksWithoutRoot(requirement: CapabilityRequirement): Boolean {
        val ids = requirement.all + requirement.any
        if (ids.isEmpty()) return false
        return ids.all { id -> CapabilityCatalog[id]?.typicalTiers?.contains(Tier.T5) == true }
    }

    private fun feature(feature: TitledFeature, resolve: (CapabilityRequirement) -> RegistryFeature): FeatureAvailability {
        val descriptor = feature.descriptor
        val resolved = try {
            resolve(descriptor.requires)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            RegistryFeature.Unknown
        }
        return FeatureAvailability(
            id = descriptor.id,
            title = feature.title,
            available = resolved is RegistryFeature.Available,
            reason = null,
            minInstallLevel = descriptor.minInstallLevel,
            worksWithoutRoot = worksWithoutRoot(descriptor.requires),
        )
    }

    private fun usable(availability: Availability?): Boolean =
        availability?.status == AvailabilityStatus.AVAILABLE || availability?.status == AvailabilityStatus.DEGRADED
}

/**
 * The device check source of the app: the root check of the bridge monitor, the capability
 * registry (tier, install levels, capabilities), the LSPosed hook state and the feature
 * descriptors. It emits again whenever one of them changes.
 *
 * "Try again" runs the root check again: `su` asks the root manager, and with root the monitor
 * starts the bridge. The registry follows by itself.
 *
 * "Grant root" runs the same check, which shows the root manager prompt. A root manager that
 * remembers an earlier "deny" answers at once and shows no prompt, so when root is still not
 * granted after the check, [openRootManager] opens the root manager app, where the user can allow
 * NightJar.
 */
class AppDeviceCheckSource(
    private val bridge: Flow<BridgeAvailability>,
    private val registry: CapabilityRegistry,
    private val hookState: Flow<HookState?>,
    private val features: suspend () -> List<TitledFeature>,
    private val recheckRoot: suspend () -> BridgeAvailability,
    private val openRootManager: () -> Boolean = { false },
) : DeviceCheckSource {
    override val probe: Flow<ProbeSnapshot> = flow {
        val titled = try {
            features()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            emptyList()
        }
        val inputs = combine(bridge, registry.tier, registry.installLevels, registry.availability, hookState) { b, t, l, a, h ->
            AppDeviceCheckInputs(b, t, l, a, h)
        }
        inputs.collect { emit(AppDeviceCheckRules.snapshot(it, titled, registry::resolve)) }
    }.distinctUntilChanged()

    override suspend fun rerun() {
        recheckRoot()
    }

    override suspend fun requestRoot() {
        val after = recheckRoot()
        if (after.rootCheck == RootCheck.DENIED) {
            try {
                openRootManager()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // No root manager app could open. The root row still says "not granted".
            }
        }
    }
}

/**
 * Opens the app of the root manager, so that the user can allow NightJar there. Root managers
 * name no standard screen, so this opens the main screen of the first known root manager app that
 * starts. Returns false when none starts.
 */
object RootManagerLauncher {
    /** The root manager apps, in the order they are tried. */
    val PACKAGES: List<String> = listOf(
        "com.topjohnwu.magisk",
        "me.weishu.kernelsu",
        "com.rifsxd.ksunext",
        "me.bmax.apatch",
    )

    fun open(context: Context): Boolean {
        for (pkg in PACKAGES) {
            val intent = Intent(Intent.ACTION_MAIN)
                .addCategory(Intent.CATEGORY_LAUNCHER)
                .setPackage(pkg)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            try {
                context.startActivity(intent)
                return true
            } catch (_: ActivityNotFoundException) {
                // Not installed, or hidden by the root manager. Try the next one.
            } catch (_: SecurityException) {
                // The app refuses outside starts. Try the next one.
            }
        }
        return false
    }
}

/** Binds the device check to the real checks of the app. */
@Module
@InstallIn(SingletonComponent::class)
object DeviceCheckWiringModule {
    @Provides
    fun deviceCheckSource(
        @ApplicationContext context: Context,
        monitor: BridgeHealthMonitor,
        registry: CapabilityRegistry,
        hooks: Optional<HookPolicyChannel>,
        descriptors: Optional<FeatureDescriptorSource>,
    ): DeviceCheckSource = AppDeviceCheckSource(
        bridge = monitor.availability,
        registry = registry,
        hookState = hooks.map<Flow<HookState?>> { it.state }.orElse(flowOf(null)),
        features = {
            descriptors.orElse(null)?.descriptors().orEmpty()
                .distinctBy { it.id }
                .sortedBy { it.id }
                .mapNotNull { descriptor -> titleOf(context, descriptor.title.key)?.let { TitledFeature(descriptor, it) } }
        },
        recheckRoot = { monitor.recheckRoot() },
        openRootManager = { RootManagerLauncher.open(context) },
    )

    /** The text of the string resource [key], or null when the app has no such string. */
    private fun titleOf(context: Context, key: String): String? {
        @Suppress("DiscouragedApi")
        val id = context.resources.getIdentifier(key, "string", context.packageName)
        return if (id != 0) context.getString(id) else null
    }
}
