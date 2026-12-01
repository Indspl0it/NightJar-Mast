package dev.nightjar.mast.app.wiring.capabilities

import android.os.Build
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import dev.nightjar.mast.app.wiring.bringup.InstallFactsSource
import dev.nightjar.mast.app.wiring.oem.MatchedDeviceProfile
import dev.nightjar.mast.app.wiring.oem.OplusSaModeModule
import dev.nightjar.mast.app.wiring.resume.ResumeSignal
import dev.nightjar.mast.app.wiring.startup.AppStartOrder
import dev.nightjar.mast.app.wiring.startup.AppStartScope
import dev.nightjar.mast.app.wiring.startup.AppStartTask
import dev.nightjar.mast.backend.bridgeclient.health.BridgeAvailabilityState
import dev.nightjar.mast.backend.bridgeclient.health.BridgeHealthMonitor
import dev.nightjar.mast.backend.bridgeclient.health.RootCheck
import dev.nightjar.mast.backend.iradio3.policy.Hal3RadioPolicy
import dev.nightjar.mast.core.api.action.ActionPlugin
import dev.nightjar.mast.core.api.feature.FeatureDescriptorSource
import dev.nightjar.mast.core.api.security.NjLog
import dev.nightjar.mast.dal.api.capability.CapabilityId
import dev.nightjar.mast.dal.registry.capability.CapabilityRegistry
import dev.nightjar.mast.dal.registry.capability.ProfileInput
import dev.nightjar.mast.enforcement.actions.disable_log_upload.LogUploadDevice
import dev.nightjar.mast.enforcement.actions.nv_hardening.NvFeatureMapSource
import dev.nightjar.mast.enforcement.mechanisms.rootbinder.RootBinderInvoker
import dev.nightjar.mast.enforcement.mechanisms.selection.SelectionChannelsPort
import dev.nightjar.mast.enforcement.mechanisms.selection.SelectionReading
import dev.nightjar.mast.hook.host.HookHost
import dev.nightjar.mast.oem.oplus.samode.OplusSaModeConfigSource
import dev.nightjar.mast.oem.oplus.samode.OplusSaModePort
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.transform
import java.util.Optional
import javax.inject.Provider
import javax.inject.Singleton

/**
 * The control mechanisms of the app and the runner that puts them into the capability registry.
 *
 * Each mechanism is one `@IntoSet` contribution. A port-based mechanism reads whether the app binds
 * its port in this build, so a control without an implementation stays "not provided" and a new
 * binding makes it available without a change here. A capability is offered only when an installed
 * action plug-in (the Hilt set of [ActionPlugin]) needs it, through its registration or its feature.
 */
@Module
@InstallIn(SingletonComponent::class)
object ControlCapabilityModule {
    private const val TAG = "NightJarControls"

    /** After the capability wiring, which starts the root check and the bridge client. */
    const val CONTROL_CAPABILITIES_ORDER: Int = AppStartOrder.CAPABILITY_WIRING + 2

    /** The last SIM slot that the selection channels check reads: the first two slots. */
    private const val SELECTION_PROBE_SLOTS: Int = 1

    @Provides
    @IntoSet
    fun rootBinderControls(): ControlMechanism = RootBinderControls

    @Provides
    @IntoSet
    fun oemSaModeControls(): ControlMechanism = OemSaModeControls

    @Provides
    @IntoSet
    fun selectionChannelControls(): ControlMechanism = SelectionChannelControls

    @Provides
    @IntoSet
    fun bridgeWriterControls(): ControlMechanism = BridgeWriterControls

    @Provides
    @IntoSet
    fun nvLocationControls(): ControlMechanism = NvLocationControls

    @Provides
    @IntoSet
    fun modemRestartControls(): ControlMechanism = ModemRestartControls

    @Provides
    @IntoSet
    fun logUploadControls(device: Optional<LogUploadDevice>): ControlMechanism = PortControls(
        id = "control_package_settings",
        capabilities = linkedSetOf(CapabilityId("ctl.package.disable"), CapabilityId("ctl.settings.bugreport_upload")),
        bound = device.isPresent,
        needs = PortControls.Needs.ROOT,
        // The uploader packages and settings come from the device profile.
        profileHas = { it.logUploadItems > 0 },
    )

    @Provides
    @Singleton
    fun controlCapabilityRunner(
        mechanisms: Set<@JvmSuppressWildcards ControlMechanism>,
        registry: CapabilityRegistry,
        monitor: BridgeHealthMonitor,
        invoker: RootBinderInvoker,
        matched: MatchedDeviceProfile,
        actions: Provider<Set<@JvmSuppressWildcards ActionPlugin>>,
        features: FeatureDescriptorSource,
        nvFeatures: NvFeatureMapSource,
        saModeSource: OplusSaModeConfigSource,
        saModePort: OplusSaModePort,
        hal: Hal3RadioPolicy,
        selection: SelectionChannelsPort,
        resume: ResumeSignal,
        @AppStartScope scope: CoroutineScope,
    ): ControlCapabilityRunner = ControlCapabilityRunner(
        mechanisms = mechanisms.sortedBy { it.id },
        registry = registry,
        facts = controlFacts(
            monitor,
            invoker,
            matched,
            nvFeatures,
            resume,
            saModeAnswers = {
                OplusSaModeModule.serviceAnswers(saModeSource, saModePort) || OplusSaModeModule.halAnswers(hal)
            },
            selectionAnswers = { selectionAnswers(selection) },
        ),
        profile = { matched.profile?.let { ProfileInput.from(it) } },
        // The actions are built off the main thread, at the first read.
        actionNeeds = { ControlCapabilityRunner.needsOf(actions.get(), features.descriptors()) },
        scope = scope,
        log = { message, error -> if (error == null) NjLog.i(TAG, message) else NjLog.w(TAG, message, error) },
    )

    @Provides
    @IntoSet
    fun controlCapabilityTask(runner: Provider<ControlCapabilityRunner>): AppStartTask = object : AppStartTask {
        override val name: String = "control_capabilities"
        override val order: Int = CONTROL_CAPABILITIES_ORDER

        override fun start() {
            runner.get().start()
        }
    }

    /** The facts of the control mechanisms, then each change. */
    private fun controlFacts(
        monitor: BridgeHealthMonitor,
        invoker: RootBinderInvoker,
        matched: MatchedDeviceProfile,
        nvFeatures: NvFeatureMapSource,
        resume: ResumeSignal,
        saModeAnswers: suspend () -> Boolean,
        selectionAnswers: suspend () -> Boolean,
    ): Flow<ControlFacts> {
        val profile = flow {
            val mapped: Map<String, List<String>> = try {
                nvFeatures.current()?.let { map -> map.featureIds.associateWith { id -> map.items(id).map { it.path } } }
                    .orEmpty()
            } catch (e: CancellationException) {
                throw e
            } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
                NjLog.w(TAG, "The modem hardening feature map cannot be read.", e)
                emptyMap()
            }
            val device = matched.profile
            emit(
                ControlProfileFacts.of(device).copy(
                    nvFeatures = mapped.keys,
                    liveNvFeatures = ControlProfileFacts.liveFeaturesOf(device?.nvAllowList.orEmpty(), mapped),
                ),
            )
        }
        val hook = HookHost.hub.processes.map { InstallFactsSource.hookLoaded(it) }.distinctUntilChanged()
        val broken = invoker.unavailable.map { it.keys.toSet() }.distinctUntilChanged()
        // The OEM 5G mode service and the system selection channels are asked when root access is granted,
        // and again at each event that can change the answer while the answer is "no": the bridge comes up,
        // or the app resumes. A "yes" is kept until root is lost.
        val saMode = askedOnEvents(monitor, resume) { askSaMode(saModeAnswers) }
        val selection = askedOnEvents(monitor, resume) { askSelection(selectionAnswers) }
        val probes = combine(saMode, selection) { sa, sel -> sa to sel }
        return combine(monitor.availability, hook, broken, profile, probes) {
                availability, hookLoaded, methods, facts, probe ->
            val (sa, sel) = probe
            ControlFacts(
                rootGranted = availability.rootCheck == RootCheck.GRANTED,
                bridge = availability.state,
                hookLoaded = hookLoaded,
                brokenBinderMethods = methods,
                profile = facts,
                sdkInt = Build.VERSION.SDK_INT,
                oemSaModeAnswers = sa,
                selectionChannelsAnswer = sel,
            )
        }
    }

    private sealed interface ProbeEvent {
        data class Availability(val rootGranted: Boolean, val bridge: BridgeAvailabilityState) : ProbeEvent

        data object Resumed : ProbeEvent
    }

    /**
     * The answers of [ask]: false without root, null while the first answer is pending, then the answer.
     * It asks when root is granted and again at an event that can change a "no": the bridge availability
     * changes (for example it comes up) or the app resumes. A "yes" is not asked again until root is lost.
     * There is no timer: only these events ask.
     */
    private fun askedOnEvents(
        monitor: BridgeHealthMonitor,
        resume: ResumeSignal,
        ask: suspend () -> Boolean,
    ): Flow<Boolean?> = flow {
        var granted = false
        var last: Boolean? = null
        merge(
            monitor.availability
                .map<_, ProbeEvent> { ProbeEvent.Availability(it.rootCheck == RootCheck.GRANTED, it.state) }
                .distinctUntilChanged(),
            resume.generation.map<_, ProbeEvent> { ProbeEvent.Resumed },
        ).collect { event ->
            when (event) {
                is ProbeEvent.Availability -> {
                    val rootChanged = event.rootGranted != granted
                    granted = event.rootGranted
                    when {
                        !granted -> {
                            last = false
                            emit(false)
                        }
                        rootChanged || last != true -> {
                            if (last == null) emit(null)
                            last = ask()
                            emit(last)
                        }
                    }
                }
                ProbeEvent.Resumed -> if (granted && last != true) {
                    last = ask()
                    emit(last)
                }
            }
        }
    }

    /** True when a read of the system selection channels of the first SIM slots gets an answer. */
    private suspend fun selectionAnswers(port: SelectionChannelsPort): Boolean =
        (0..SELECTION_PROBE_SLOTS).any { port.read(it) is SelectionReading.Specs }

    private suspend fun askSelection(selectionAnswers: suspend () -> Boolean): Boolean {
        val answers = try {
            selectionAnswers()
        } catch (e: CancellationException) {
            throw e
        } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
            NjLog.w(TAG, "The system selection channels check failed.", e)
            false
        }
        NjLog.i(TAG, "System selection channels answer: $answers")
        return answers
    }

    private suspend fun askSaMode(saModeAnswers: suspend () -> Boolean): Boolean {
        val answers = try {
            saModeAnswers()
        } catch (e: CancellationException) {
            throw e
        } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
            NjLog.w(TAG, "The OEM 5G mode service check failed.", e)
            false
        }
        NjLog.i(TAG, "OEM 5G mode service answers: $answers")
        return answers
    }
}
