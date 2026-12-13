package dev.nightjar.mast.app.wiring.oem

import android.content.Context
import android.os.Build
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import dev.nightjar.mast.app.wiring.bridge.runningDevice
import dev.nightjar.mast.app.wiring.bringup.BringUpWiringModule
import dev.nightjar.mast.app.wiring.resume.ResumeSignal
import dev.nightjar.mast.app.wiring.startup.AppStartScope
import dev.nightjar.mast.app.wiring.startup.AppStartTask
import dev.nightjar.mast.core.api.event.EventBus
import dev.nightjar.mast.core.api.security.NjLog
import dev.nightjar.mast.dal.api.model.DeviceProfileView
import dev.nightjar.mast.dal.api.provider.OemExtension
import dev.nightjar.mast.dal.api.provider.extra.HookPolicyChannel
import dev.nightjar.mast.dal.api.provider.extra.HookState
import dev.nightjar.mast.dal.registry.capability.CapabilityRegistry
import dev.nightjar.mast.dal.registry.lint.ProfileLinter
import dev.nightjar.mast.dal.registry.profile.AndroidAssetProfileSource
import dev.nightjar.mast.dal.registry.profile.DeviceProfile
import dev.nightjar.mast.dal.registry.profile.DeviceProfileLoader
import dev.nightjar.mast.dal.registry.profile.OemValue
import dev.nightjar.mast.dal.registry.profile.ProfileMatcher
import dev.nightjar.mast.dal.registry.profile.toView
import dev.nightjar.mast.hook.host.HookObservationProvider
import dev.nightjar.mast.oem.oplus.ext.OplusHookEventSource
import dev.nightjar.mast.oem.oplus.ext.OplusExtension
import dev.nightjar.mast.oem.oplus.ext.OplusProfileFacts
import dev.nightjar.mast.oem.oplus.ext.OplusProfileItems
import dev.nightjar.mast.oem.oplus.ext.OplusProfileSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.filter
import nightjar.contract.v1.PipelineHealth
import nightjar.contract.v1.Source
import java.util.Optional
import javax.inject.Provider
import javax.inject.Singleton

/**
 * The matched device profile of this phone, read once from the bundled profiles.
 *
 * @param load Reads the matched profile and its view. Called at most once, at the first use. A
 *   throw counts as no match.
 */
class MatchedDeviceProfile(load: () -> Pair<DeviceProfile, DeviceProfileView>?) {
    private val matched: Pair<DeviceProfile, DeviceProfileView>? by lazy {
        try {
            load()
        } catch (e: Exception) {
            NjLog.w(TAG, "The device profile could not be read.", e)
            null
        }
    }

    /** The matched profile, or null when no bundled profile matches this phone. */
    val profile: DeviceProfile? get() = matched?.first

    /** The view of the matched profile for plug-ins, or null when no profile matches. */
    val view: DeviceProfileView? get() = matched?.second

    private companion object {
        const val TAG = "NightJarOem"
    }
}

/** The OPLUS fields of [profile] when its ID is [profileId], else null. */
internal fun oplusFactsOf(profile: DeviceProfile?, profileId: String): OplusProfileFacts? {
    if (profile == null || profile.profile != profileId) return null
    return OplusProfileFacts.from(profile.oemExtension, oplusItemsOf(profile.oem))
}

/**
 * The items of the `oplus` group in the OEM data of a device profile, for the OPLUS parsers. Null
 * when the profile has no such group. The only place of the app that reads the profile model for
 * OPLUS items.
 */
internal fun oplusItemsOf(oem: Map<String, Map<String, OemValue>>?): OplusProfileItems? {
    val group = oem?.get(OplusExtension.VENDOR) ?: return null
    return object : OplusProfileItems {
        override fun ids(name: String): Map<String, Long>? = (group[name] as? OemValue.Ids)?.ids

        override fun texts(name: String): List<String>? = (group[name] as? OemValue.Texts)?.texts
    }
}

/**
 * Gives the OPLUS extension its app-side inputs:
 * - the profile source: the OPLUS fields of the matched bundled profile;
 * - the hook event source: the raw key-log events of the hook provider. The bus already gets the
 *   translated key-log events through [KeyLogTranslatingProvider], so the extension's own event
 *   stream is not added to the bus (it would count each key-log event twice). The extension uses the
 *   source for its capability probe;
 * - the OEM extension runner ([OemExtensionRunner]) at app start: it activates every OEM extension
 *   for the matched profile, probes them into the capability registry and puts their events on the
 *   bus, so the OPLUS Health card shows on a phone whose profile names the OPLUS extension.
 *
 * On a phone with another profile, or no profile, the extension stays inactive and no core
 * feature changes.
 */
@Module
@InstallIn(SingletonComponent::class)
object OplusSourcesModule {
    @Provides
    @Singleton
    fun matchedDeviceProfile(@ApplicationContext context: Context): MatchedDeviceProfile = MatchedDeviceProfile {
        val loader = DeviceProfileLoader(AndroidAssetProfileSource(context.assets), ProfileLinter())
        val identity = runningDevice()
        val loaded = ProfileMatcher.match(identity, loader.load().accepted) ?: return@MatchedDeviceProfile null
        loaded.profile to loaded.toView(identity, Build.DEVICE.orEmpty(), Build.VERSION.SDK_INT)
    }

    @Provides
    @Singleton
    fun oplusProfileSource(matched: MatchedDeviceProfile): OplusProfileSource =
        OplusProfileSource { profileId -> oplusFactsOf(matched.profile, profileId) }

    @Provides
    @Singleton
    fun oplusHookEventSource(provider: HookObservationProvider): OplusHookEventSource =
        OplusHookEventSource { provider.events().filter { it.source == Source.SOURCE_OKL } }

    @Provides
    @Singleton
    fun oemExtensionRunner(
        extensions: Set<@JvmSuppressWildcards OemExtension>,
        registry: CapabilityRegistry,
        bus: EventBus,
        matched: MatchedDeviceProfile,
        hooks: Optional<HookPolicyChannel>,
        resume: ResumeSignal,
        @AppStartScope scope: CoroutineScope,
    ): OemExtensionRunner = OemExtensionRunner(
        extensions = extensions.sortedBy { it.meta.id },
        registry = registry,
        bus = bus,
        profile = { matched.view },
        hookState = hooks.map<Flow<HookState>> { it.state }.orElse(OemExtensionRunner.NO_HOOK),
        hookStatuses = hooks.map<Flow<Map<String, PipelineHealth>>> { it.hookStatuses }
            .orElse(OemExtensionRunner.NO_STATUSES),
        scope = scope,
        resume = resume,
        log = { message, error -> NjLog.i(TAG, message, error) },
    )

    /**
     * Starts the OEM extension runner with the observation backends, after every other task, so
     * each reader of the event bus collects before the first event. Reading the profile touches
     * the disk, so the task runs on the start-up thread.
     */
    @Provides
    @IntoSet
    fun oemExtensionTask(runner: Provider<OemExtensionRunner>): AppStartTask = object : AppStartTask {
        override val name: String = RUNNER_TASK
        override val order: Int = BringUpWiringModule.PROVIDER_RUNNER_ORDER

        override fun start() {
            runner.get().start()
        }
    }

    /** The name of the runner task in logs. */
    const val RUNNER_TASK: String = "oem_extension_runner"

    private const val TAG = "NightJarOem"
}
