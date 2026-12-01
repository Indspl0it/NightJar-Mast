package dev.nightjar.mast.app.wiring.detectioninputs

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.SystemClock
import android.telephony.SubscriptionManager
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import dev.nightjar.mast.app.wiring.resume.ResumeSignal
import dev.nightjar.mast.app.wiring.roottoggle.RootSavedWifi
import dev.nightjar.mast.backend.bridgeclient.command.BridgeCommands
import dev.nightjar.mast.backend.qualcomm.uim.UimFileReader
import dev.nightjar.mast.bridge.launcher.BridgeLauncher
import dev.nightjar.mast.core.api.event.EventBus
import dev.nightjar.mast.core.api.event.EventFilter
import dev.nightjar.mast.core.api.event.EventType
import dev.nightjar.mast.core.api.service.platform.PreferenceStore
import dev.nightjar.mast.dal.api.provider.ObservationProvider
import dev.nightjar.mast.enforcement.actions.carrier_app_inventory.CarrierAppInventoryAction
import dev.nightjar.mast.recorder.location.LocationPrefs
import dev.nightjar.mast.store.api.LocationDao
import dev.nightjar.mast.store.api.StoreHealth
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicReference
import javax.inject.Provider
import javax.inject.Singleton

/**
 * Claims the detector inputs that app parts serve, so the capability registry knows them and the
 * detectors that need them can start:
 *
 * - `core_context`: the enforcement journal, the marking of NightJar's own
 *   network type changes, the learned 2G presence, two active SIMs, the cell history, the bundled
 *   country table and the familiar Wi-Fi networks ([ContextClaims]).
 * - `app_inputs`: the call state that the call context publishes and the own position fixes of the
 *   location sampler, which this provider sends on the bus ([AppInputClaims]).
 * - `process_deaths`: crashes, ANRs and deaths of the telephony processes from the event log
 *   ([ProcessDeathInput]).
 *
 * The provider runner probes both with the backends and pumps their events to the bus.
 */
@Module
@InstallIn(SingletonComponent::class)
object DetectionInputsModule {
    const val CONTEXT_PLUGIN_ID: String = "core_context"
    const val APP_INPUTS_PLUGIN_ID: String = "app_inputs"
    const val MODEM_TIME_PLUGIN_ID: String = "modem_time"
    const val SIM_FILES_PLUGIN_ID: String = "sim_files"
    const val CARRIER_PRIVILEGE_PLUGIN_ID: String = "carrier_privilege_events"
    const val PROCESS_DEATH_PLUGIN_ID: String = "process_deaths"
    private val SIM_SLOTS: List<Int> = listOf(0, 1)
    private const val WIFI_READ_TIMEOUT_MS: Long = 10_000L

    @Provides
    @IntoSet
    @Singleton
    fun contextClaims(
        @ApplicationContext context: Context,
        store: StoreHealth,
        preferences: PreferenceStore,
    ): ObservationProvider = ClaimProvider(
        pluginId = CONTEXT_PLUGIN_ID,
        backendId = "core",
        claims = listOf(
            Claim(ContextClaims.JOURNAL) { ContextClaims.storeBacked(ContextClaims.JOURNAL, store.state.value) },
            Claim(ContextClaims.OWN_NET_TYPE_CHANGE) { ContextClaims.ownNetTypeChange() },
            Claim(ContextClaims.TWO_G_LEARNED) {
                ContextClaims.twoGLearned(store.state.value, preferences.get(LocationPrefs.USE_LOCATION).first())
            },
            Claim(ContextClaims.DUAL_SIM) { ContextClaims.dualSim(activeSubscriptions(context)) },
            Claim(ContextClaims.CELL_HISTORY) { ContextClaims.storeBacked(ContextClaims.CELL_HISTORY, store.state.value) },
            Claim(ContextClaims.COUNTRY_PROFILE) { ContextClaims.countryProfile() },
            Claim(ContextClaims.TRUSTED_WIFI) { ContextClaims.storeBacked(ContextClaims.TRUSTED_WIFI, store.state.value) },
        ),
    )

    @Provides
    @IntoSet
    @Singleton
    fun appInputClaims(
        @ApplicationContext context: Context,
        preferences: PreferenceStore,
        locations: LocationDao,
    ): ObservationProvider = ClaimProvider(
        pluginId = APP_INPUTS_PLUGIN_ID,
        backendId = AppInputClaims.BACKEND,
        claims = listOf(
            Claim(AppInputClaims.CALL_STATE) {
                AppInputClaims.callState(granted(context, Manifest.permission.READ_PHONE_STATE))
            },
            Claim(AppInputClaims.WIFI_SSID) {
                AppInputClaims.wifiSsid(
                    withContext(Dispatchers.IO) {
                        try {
                            BridgeLauncher.SuShell().run(RootSavedWifi.SCRIPT, WIFI_READ_TIMEOUT_MS)
                        } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
                            null
                        }
                    },
                )
            },
            Claim(AppInputClaims.POSITION) {
                AppInputClaims.position(
                    useLocation = preferences.get(LocationPrefs.USE_LOCATION).first(),
                    locationPermission = granted(context, Manifest.permission.ACCESS_FINE_LOCATION),
                )
            },
        ),
        eventSource = AppInputClaims.positionEvents(
            latest = locations.observeLatestFix(),
            wallMs = System::currentTimeMillis,
            elapsedNs = SystemClock::elapsedRealtimeNanos,
        ),
    )

    /** The network time of the modem through the bridge ([NitzInput]). */
    @Provides
    @IntoSet
    @Singleton
    fun modemTimeClaims(
        @ApplicationContext context: Context,
        commands: BridgeCommands,
        bus: Provider<EventBus>,
        resume: ResumeSignal,
    ): ObservationProvider {
        val seen = AtomicReference(NitzInput.Seen.NOTHING)
        return ClaimProvider(
            pluginId = MODEM_TIME_PLUGIN_ID,
            backendId = AppInputClaims.BACKEND,
            claims = listOf(Claim(NitzInput.CAPABILITY) { NitzInput.availability(seen.get()) }),
            eventSource = NitzInput.events(
                request = {
                    commands.qmiRequest(NitzInput.NAS_SERVICE, NitzInput.GET_NETWORK_TIME, ByteArray(0), NitzInput.TIMEOUT_MS)
                },
                wallMs = System::currentTimeMillis,
                elapsedNs = SystemClock::elapsedRealtimeNanos,
                seen = { seen.set(it) },
                // A burst of events sends one more request at most.
                triggers = merge(
                    resume.generation.map { },
                    busTriggers(bus, NitzInput.TRIGGER_TYPES),
                    TelephonyChangeEvents.clockChanges(context),
                ).conflate(),
            ),
        )
    }

    /** The SIM file reader of the Qualcomm backend (QMI UIM), over the bridge read list. */
    private fun qmiSimFileReader(commands: BridgeCommands): SimFilesInput.SimFileReader {
        val uim = UimFileReader { service, message, tlvs ->
            commands.qmiRequest(service, message, tlvs, SimFilesInput.TIMEOUT_MS)
        }
        return SimFilesInput.SimFileReader { slot, file ->
            when (val read = uim.read(slot, file.fileId, file.path, file.record)) {
                is UimFileReader.FileRead.Data -> SimFilesInput.FileRead.Data(read.bytes)
                UimFileReader.FileRead.Refused -> SimFilesInput.FileRead.Refused
                UimFileReader.FileRead.Unavailable -> SimFilesInput.FileRead.Unavailable
            }
        }
    }

    /** One value for each bus event of one of [types]. The bus is looked up when the flow starts. */
    private fun busTriggers(bus: Provider<EventBus>, types: Set<EventType>): Flow<Unit> =
        flow { emitAll(bus.get().events(EventFilter(types = types)).map { }) }

    /** The SIM files that a REFRESH can change, through the bridge ([SimFilesInput]). */
    @Provides
    @IntoSet
    @Singleton
    fun simFileClaims(
        @ApplicationContext context: Context,
        commands: BridgeCommands,
        bus: Provider<EventBus>,
        resume: ResumeSignal,
    ): ObservationProvider {
        val seen = AtomicReference(SimFilesInput.Seen.NOTHING)
        return ClaimProvider(
            pluginId = SIM_FILES_PLUGIN_ID,
            backendId = AppInputClaims.BACKEND,
            claims = listOf(Claim(SimFilesInput.CAPABILITY) { SimFilesInput.availability(seen.get()) }),
            eventSource = SimFilesInput.events(
                slots = { SIM_SLOTS },
                reader = qmiSimFileReader(commands),
                wallMs = System::currentTimeMillis,
                elapsedNs = SystemClock::elapsedRealtimeNanos,
                seen = { seen.set(it) },
                triggers = merge(
                    resume.generation.map { },
                    TelephonyChangeEvents.subscriptions(context),
                    // A REFRESH reloads the SIM: the files can be read when the SIM reaches LOADED.
                    TelephonyChangeEvents.simLoaded(context),
                    busTriggers(bus, SimFilesInput.TRIGGER_TYPES),
                ).conflate(),
            ),
        )
    }

    /**
     * The carrier privilege events from the carrier app inventory ([CarrierPrivilegeInput]). The
     * capability claim stays with the carrier privilege control claim, so this provider claims
     * nothing.
     */
    @Provides
    @IntoSet
    @Singleton
    fun carrierPrivilegeEvents(
        @ApplicationContext context: Context,
        inventory: CarrierAppInventoryAction,
        resume: ResumeSignal,
    ): ObservationProvider = ClaimProvider(
        pluginId = CARRIER_PRIVILEGE_PLUGIN_ID,
        backendId = AppInputClaims.BACKEND,
        claims = emptyList(),
        eventSource = CarrierPrivilegeInput.events(
            inventory = inventory.inventory,
            refresh = { inventory.refreshInventory() },
            signer = { name -> withContext(Dispatchers.IO) { CarrierPrivilegeInput.signerFacts(context.packageManager, name) } },
            wallMs = System::currentTimeMillis,
            elapsedNs = SystemClock::elapsedRealtimeNanos,
            refreshOn = TelephonyChangeEvents.carrierInventory(context, resume),
        ),
    )

    /**
     * Crashes, ANRs and deaths of the telephony processes from one long-lived root event log
     * stream ([ProcessDeathInput]).
     */
    @Provides
    @IntoSet
    @Singleton
    fun processDeathClaims(resume: ResumeSignal): ObservationProvider {
        val seen = AtomicReference(ProcessDeathInput.Seen.NOTHING)
        return ClaimProvider(
            pluginId = PROCESS_DEATH_PLUGIN_ID,
            backendId = AppInputClaims.BACKEND,
            claims = listOf(Claim(ProcessDeathInput.CAPABILITY) { ProcessDeathInput.availability(seen.get()) }),
            eventSource = ProcessDeathInput.events(
                shell = BridgeLauncher.SuShell(),
                io = Dispatchers.IO,
                wallMs = System::currentTimeMillis,
                elapsedNs = SystemClock::elapsedRealtimeNanos,
                seen = { seen.set(it) },
                resume = resume,
            ),
        )
    }

    private fun granted(context: Context, permission: String): Boolean =
        context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

    /** The number of active subscriptions, or null when the phone permission is missing. */
    private fun activeSubscriptions(context: Context): Int? {
        if (!granted(context, Manifest.permission.READ_PHONE_STATE)) return null
        val manager = context.getSystemService(SubscriptionManager::class.java) ?: return 0
        return try {
            manager.activeSubscriptionInfoCount
        } catch (e: SecurityException) {
            null
        }
    }
}
