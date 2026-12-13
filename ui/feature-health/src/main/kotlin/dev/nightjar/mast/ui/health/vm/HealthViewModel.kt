package dev.nightjar.mast.ui.health.vm

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.BindsOptionalOf
import dagger.Module
import dagger.hilt.InstallIn
import android.os.Build
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.components.SingletonComponent
import dev.nightjar.mast.core.api.feature.FeatureDescriptorSource
import dev.nightjar.mast.core.api.read.Coverage
import dev.nightjar.mast.core.api.security.NjLog
import kotlinx.coroutines.flow.distinctUntilChanged
import dev.nightjar.mast.dal.api.capability.CapabilityId
import dev.nightjar.mast.dal.api.capability.AvailabilityStatus
import dev.nightjar.mast.dal.api.capability.Availability
import dev.nightjar.mast.core.api.service.detection.CapabilityRegistry
import dev.nightjar.mast.core.api.read.HealthFeed
import dev.nightjar.mast.core.api.read.HealthStatus
import dev.nightjar.mast.core.api.read.SourceState
import dev.nightjar.mast.ui.health.state.lsposed.lsposedRowState
import dev.nightjar.mast.core.api.read.TimeSpan
import dev.nightjar.mast.core.api.service.control.RestartOutcome
import dev.nightjar.mast.core.api.store.BackupManifestStore
import dev.nightjar.mast.dal.api.provider.extra.HookPolicyChannel
import dev.nightjar.mast.dal.api.provider.extra.HookState
import dev.nightjar.mast.ui.health.state.bootgap.BootInstallOutcome
import dev.nightjar.mast.ui.health.state.bootgap.BootInstallPhase
import dev.nightjar.mast.ui.health.state.bootgap.BootInstallUi
import dev.nightjar.mast.ui.health.state.bootgap.BootModuleInstallPort
import dev.nightjar.mast.ui.health.state.lsposed.lsposedFeatures
import dev.nightjar.mast.ui.health.state.modemdown.ModemDownActions
import dev.nightjar.mast.ui.health.state.noroot.HealthRootSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.Clock
import java.time.LocalDate
import java.util.Optional
import javax.inject.Inject

/**
 * The Monitoring screen model. It reads the health feed when a module binds it. With no source it
 * shows the honest "not available" state. It never shows a threat verdict. It also keeps the page
 * (the screen, the restart list or the LSPosed guide) and starts the restart actions.
 */
@HiltViewModel
class HealthViewModel internal constructor(
    private val feed: HealthFeed?,
    private val clock: Clock,
    private val installer: BootModuleInstallPort? = null,
    modemRefusals: Flow<List<String>> = flowOf(emptyList()),
    modemLogsEncrypted: Flow<Boolean> = flowOf(false),
    databaseKeyInSoftware: Flow<Boolean> = flowOf(false),
    private val batteryUse: BatteryUseSource? = null,
    rootMissing: Flow<Boolean> = flowOf(false),
    hookStates: Flow<HookState?> = flowOf(null),
    private val featureSource: FeatureDescriptorSource? = null,
    private val storageUse: StorageUseSource? = null,
    private val actions: ModemDownActions? = null,
    private val fakeBaseStationSource: FakeBaseStationSource? = null,
    capabilitySources: Flow<List<CapabilitySourceUi>> = flowOf(emptyList()),
    oemFreezerLimit: Flow<Boolean> = flowOf(false),
    oemFreezerPauses: Flow<Long> = flowOf(0L),
) : ViewModel() {

    @Inject
    internal constructor(
        feed: Optional<HealthFeed>,
        installer: Optional<BootModuleInstallPort>,
        refusalSource: Optional<ModemRefusalSource>,
        logLimitSource: Optional<ModemLogLimitSource>,
        keyLevelSource: Optional<DatabaseKeyLevelSource>,
        batterySource: Optional<BatteryUseSource>,
        rootSource: Optional<HealthRootSource>,
        hookChannel: Optional<HookPolicyChannel>,
        featureSource: Optional<FeatureDescriptorSource>,
        storageSource: Optional<StorageUseSource>,
        actions: ModemDownActions,
        fakeBaseStations: Optional<FakeBaseStationSource>,
        registry: Optional<CapabilityRegistry>,
        freezerSource: Optional<OemFreezerLimitSource>,
        pauseSource: Optional<OemFreezerPauseSource>,
    ) : this(
        feed.orElse(null),
        Clock.systemDefaultZone(),
        installer.orElse(null),
        refusalSource.map { it.requests() }.orElse(flowOf(emptyList())),
        logLimitSource.map { it.messagesEncrypted() }.orElse(flowOf(false)),
        keyLevelSource.map { it.inSoftware() }.orElse(flowOf(false)),
        batterySource.orElse(null),
        rootSource.map { it.rootMissing }.orElse(flowOf(false)),
        hookChannel.map { channel -> channel.state.map<HookState, HookState?> { it } }.orElse(flowOf(null)),
        featureSource.orElse(null),
        storageSource.orElse(null),
        actions,
        fakeBaseStations.orElse(null),
        registry.map { capabilitySourcesOf(it) }.orElse(flowOf(emptyList())),
        freezerSource.map { it.pausesMonitoring() }.orElse(flowOf(false)),
        pauseSource.map { it.pausesSinceStart() }.orElse(flowOf(0L)),
    )

    private val page = MutableStateFlow(MonitoringPage.MAIN)

    private val installPhase = MutableStateFlow<BootInstallPhase>(BootInstallPhase.Idle)

    private val refusals: Flow<List<String>> = modemRefusals
        .map { names -> modemRefusalNames(names) }
        .onStart { emit(emptyList()) }
        .catch { error ->
            if (error is CancellationException) throw error
            logFailedRead("modem refusal", error)
            emit(emptyList())
        }

    private val logsEncrypted: Flow<Boolean> = modemLogsEncrypted
        .onStart { emit(false) }
        .catch { error ->
            if (error is CancellationException) throw error
            logFailedRead("modem log limit", error)
            emit(false)
        }

    /** The OEM app freezer limit. A failed read reads as no limit, which is neutral. */
    private val freezerLimit: Flow<Boolean> = oemFreezerLimit
        .onStart { emit(false) }
        .catch { error ->
            if (error is CancellationException) throw error
            logFailedRead("OEM app freezer limit", error)
            emit(false)
        }

    /** The pauses by the OEM app freezer since app start. A failed read reads as 0: no count line. */
    private val freezerPauses: Flow<Long> = oemFreezerPauses
        .onStart { emit(0L) }
        .catch { error ->
            if (error is CancellationException) throw error
            logFailedRead("OEM app freezer pauses", error)
            emit(0L)
        }

    private val keyInSoftware: Flow<Boolean> = databaseKeyInSoftware
        .onStart { emit(false) }
        .catch { error ->
            if (error is CancellationException) throw error
            logFailedRead("database key level", error)
            emit(false)
        }

    /** Root is missing only when the source says so. A failed source reads as "not missing" (not known). */
    private val rootGone: Flow<Boolean> = rootMissing
        .onStart { emit(false) }
        .catch { error ->
            if (error is CancellationException) throw error
            logFailedRead("root state", error)
            emit(false)
        }

    /** The hook channel state. A failed channel reads as no state, which is neutral. */
    private val hooks: Flow<HookState?> = hookStates
        .onStart { emit(null) }
        .catch { error ->
            if (error is CancellationException) throw error
            logFailedRead("hook channel", error)
            emit(null)
        }

    /**
     * The string keys of the features that the LSPosed plug-in adds: null at once (loading), then the
     * list. It is read once each time the screen state starts to be collected. A failed read gives no feature.
     */
    private val lsposedKeys: Flow<List<String>?> = featureSource?.let { source ->
        flow<List<String>?> {
            emit(null)
            val keys = try {
                lsposedFeatures(source.descriptors()).map { it.title.key }
            } catch (error: CancellationException) {
                throw error
            } catch (@Suppress("TooGenericExceptionCaught") error: Exception) {
                logFailedRead("LSPosed feature", error)
                emptyList()
            }
            emit(keys)
        }
    } ?: flowOf(emptyList())

    private val statuses: Flow<HealthStatus?> = feed?.let { source ->
        source.health()
            .map<HealthStatus, HealthStatus?> { it }
            .onStart { emit(null) }
            .catch { error ->
                if (error is CancellationException) throw error
                logFailedRead("health", error)
                emit(null)
            }
    } ?: flowOf(null)

    /**
     * The battery use: null (not known) at once, then the read value. It is read once each time the
     * screen state starts to be collected (the Monitoring screen opens), never on a timer and never by
     * another screen. A failed or invalid read stays null.
     */
    private val battery: Flow<Double?> = batteryUse?.let { source ->
        flow<Double?> {
            emit(null)
            val value = try {
                source.percentPerDay()?.takeIf { it.isFinite() && it >= 0.0 }
            } catch (error: CancellationException) {
                throw error
            } catch (@Suppress("TooGenericExceptionCaught") error: Exception) {
                logFailedRead("battery use", error)
                null
            }
            if (value != null) emit(value)
        }
    } ?: flowOf(null)

    /** The storage use: null (not known) at once, then the read value. It follows the same rule as [battery]. */
    private val storage: Flow<Long?> = storageUse?.let { source ->
        flow<Long?> {
            emit(null)
            val value = try {
                source.bytes()?.takeIf { it >= 0L }
            } catch (error: CancellationException) {
                throw error
            } catch (@Suppress("TooGenericExceptionCaught") error: Exception) {
                logFailedRead("storage use", error)
                null
            }
            if (value != null) emit(value)
        }
    } ?: flowOf(null)

    /**
     * The fake base station reports of the last 7 days: null (not known) at once, then the read value.
     * It follows the same rule as [battery]. A failed read stays null.
     */
    private val fakeBaseStations: Flow<FakeBaseStationUse?> = fakeBaseStationSource?.let { source ->
        flow<FakeBaseStationUse?> {
            emit(null)
            val value = try {
                source.lastWeek()
            } catch (error: CancellationException) {
                throw error
            } catch (@Suppress("TooGenericExceptionCaught") error: Exception) {
                logFailedRead("fake base station", error)
                null
            }
            if (value != null) emit(value)
        }
    } ?: flowOf(null)

    /** The capability-backed sources. A failed registry reads as no row, which is neutral. */
    private val capabilityRows: Flow<List<CapabilitySourceUi>> = capabilitySources
        .onStart { emit(emptyList()) }
        .catch { error ->
            if (error is CancellationException) throw error
            logFailedRead("capability registry", error)
            emit(emptyList())
        }

    /** What the restart actions report: busy, and the outcome of the last modem restart. */
    private val actionState: Flow<Pair<Boolean, RestartOutcome?>> =
        actions?.let { holder -> combine(holder.busy, holder.lastModemRestart) { busy, outcome -> busy to outcome } }
            ?: flowOf(false to null)

    /** The single screen state. */
    val uiState: StateFlow<HealthUiState> =
        combine(statuses, page, rootGone) { status, shown, rootIsGone ->
            val nowMs = clock.millis()
            HealthUiState(
                headline = healthHeadline(status, feed != null),
                modemData = status?.modemData,
                restartsThisWeek = status?.let { restartsThisWeek(it.restarts, nowMs) },
                batteryPercentPerDay = status?.batteryPercentPerDay,
                page = shown,
                problems = problemsOf(status),
                monitoringSinceMs = status?.monitoringSinceMs,
                access = accessOf(status, rootIsGone, hook = null),
                parts = partsOf(status),
                oemName = oemNameOf(Build.MANUFACTURER),
                canRestartMonitoring = actions?.canRestart == true,
                canRestartModem = actions?.canRestartModem == true,
                zone = clock.zone,
                nowMs = nowMs,
            )
        }.combine(hooks) { state, hook -> withHook(state, hook) }
            .combine(installPhase) { state, phase ->
                state.copy(bootInstall = BootInstallUi(available = installer != null, phase = phase))
            }.combine(refusals) { state, names ->
                state.copy(modemRefusals = names)
            }.combine(logsEncrypted) { state, encrypted ->
                state.copy(modemLogsEncrypted = encrypted)
            }.combine(keyInSoftware) { state, inSoftware ->
                state.copy(databaseKeyInSoftware = inSoftware)
            }.combine(lsposedKeys) { state, keys ->
                state.copy(lsposedFeatureKeys = keys)
            }.combine(actionState) { state, (busy, outcome) ->
                state.copy(actionBusy = busy, restartOutcome = outcome)
            }.combine(battery) { state, use ->
                // The screen read wins; a feed that carries a battery use (a fake or seed) still shows it.
                state.copy(batteryPercentPerDay = use ?: state.batteryPercentPerDay)
            }.combine(storage) { state, bytes ->
                state.copy(storageBytes = bytes)
            }.combine(fakeBaseStations) { state, use ->
                state.copy(fakeBaseStations = use)
            }.combine(capabilityRows) { state, rows ->
                state.copy(capabilitySources = rows)
            }.combine(freezerLimit) { state, limit ->
                state.copy(oemFreezerLimit = limit)
            }.combine(freezerPauses) { state, pauses ->
                state.copy(oemFreezerPauses = pauses.coerceAtLeast(0L))
            }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), initialState())

    /** Shows the list of modem restarts. */
    fun onOpenRestarts() {
        page.update { MonitoringPage.RESTARTS }
    }

    /** Shows the LSPosed install guide. */
    fun onOpenLsposedGuide() {
        page.update { MonitoringPage.LSPOSED_GUIDE }
    }

    /** Goes back from a page to the Monitoring screen. */
    fun onClosePage() {
        page.update { MonitoringPage.MAIN }
    }

    /**
     * Restarts monitoring (the root bridge). A tap while a restart runs does nothing. The restart runs
     * to its end when the screen goes away, because the actions live in the process.
     */
    fun onRestartMonitoring() {
        actions?.restart()
    }

    /** Restarts the modem. A tap while a restart runs does nothing. */
    fun onRestartModem() {
        actions?.restartModem()
    }

    /**
     * Installs the boot module. A second tap while an install runs does nothing. The install runs to
     * its end even when the screen goes away: a root install that stops half way would leave a
     * half-installed module, so it is not cancelled with the view model.
     */
    fun onInstallBootModule() {
        val port = installer ?: return
        // One atomic step: only an idle or failed row starts an install.
        val before = installPhase.getAndUpdate {
            if (it is BootInstallPhase.Idle || it is BootInstallPhase.Failed) BootInstallPhase.Running else it
        }
        if (before is BootInstallPhase.Running || before is BootInstallPhase.Installed) return
        viewModelScope.launch {
            val phase = withContext(NonCancellable) {
                try {
                    when (val outcome = port.install()) {
                        is BootInstallOutcome.Installed -> BootInstallPhase.Installed(outcome.restartNeeded)
                        is BootInstallOutcome.Failed -> BootInstallPhase.Failed(outcome.reason)
                    }
                } catch (error: CancellationException) {
                    throw error
                } catch (@Suppress("TooGenericExceptionCaught") error: Exception) {
                    NjLog.w(LOG_TAG, "The boot module install failed (${error.javaClass.simpleName}).", error)
                    BootInstallPhase.Failed("")
                }
            }
            installPhase.value = phase
        }
    }

    /** Logs a failed source read once. The screen then shows the neutral (not known) value of that source. */
    private fun logFailedRead(source: String, error: Throwable) {
        NjLog.w(LOG_TAG, "The $source read failed (${error.javaClass.simpleName}).", error)
    }

    /** The access list with the hook channel state, which is more exact than the health source of the hook. */
    private fun withHook(state: HealthUiState, hook: HookState?): HealthUiState =
        if (hook == null) state else state.copy(access = state.access.copy(lsposed = lsposedRowState(hook)))

    private fun initialState() = HealthUiState(
        headline = healthHeadline(null, feed != null),
        bootInstall = BootInstallUi(available = installer != null),
        canRestartMonitoring = actions?.canRestart == true,
        canRestartModem = actions?.canRestartModem == true,
        zone = clock.zone,
        nowMs = clock.millis(),
    )

    internal companion object {
        const val STOP_TIMEOUT_MS = 5_000L

        /** The log tag of the Monitoring screen, the same as the health source. */
        const val LOG_TAG: String = "NightJarHealth"

        /** The capabilities whose state says that Android reports cells, signal and registration. */
        val ANDROID_RADIO_CAPABILITIES: List<CapabilityId> = listOf(CapabilityId("obs.cell.serving"))

        /** The capabilities whose state says that encryption and identity reports reach NightJar. */
        val SECURITY_EVENT_CAPABILITIES: List<CapabilityId> = listOf(
            CapabilityId("obs.hal.security_algorithm"),
            CapabilityId("obs.nas.cipher_alg"),
            CapabilityId("obs.nas.identity_request"),
        )

        /** The two capability-backed sources, from the registry. */
        fun capabilitySourcesOf(registry: CapabilityRegistry): Flow<List<CapabilitySourceUi>> =
            registry.availability.map { all ->
                listOf(
                    CapabilitySourceUi(CapabilitySourceKind.ANDROID_RADIO, stateOf(all, ANDROID_RADIO_CAPABILITIES)),
                    CapabilitySourceUi(CapabilitySourceKind.SECURITY_EVENTS, stateOf(all, SECURITY_EVENT_CAPABILITIES)),
                )
            }.distinctUntilChanged()

        /**
         * The best state of [ids]: live when one is available, partly when one is degraded, not
         * available when the registry knows none of them and none works.
         */
        fun stateOf(all: Map<CapabilityId, Availability>, ids: List<CapabilityId>): SourceState {
            val statuses = ids.mapNotNull { all[it]?.status }
            return when {
                statuses.any { it == AvailabilityStatus.AVAILABLE } -> SourceState.LIVE
                statuses.any { it == AvailabilityStatus.DEGRADED } -> SourceState.DEGRADED
                else -> SourceState.NOT_AVAILABLE
            }
        }
    }
}

/** Declares the optional Monitoring sources. */
@Module
@InstallIn(SingletonComponent::class)
internal abstract class HealthSourcesModule {
    @BindsOptionalOf
    abstract fun healthFeed(): HealthFeed

    @BindsOptionalOf
    abstract fun backupManifestStore(): BackupManifestStore

    @BindsOptionalOf
    abstract fun modemRefusalSource(): ModemRefusalSource

    @BindsOptionalOf
    abstract fun stockSnapshotSource(): StockSnapshotSource

    @BindsOptionalOf
    abstract fun modemLogLimitSource(): ModemLogLimitSource

    @BindsOptionalOf
    abstract fun databaseKeyLevelSource(): DatabaseKeyLevelSource

    @BindsOptionalOf
    abstract fun oemFreezerLimitSource(): OemFreezerLimitSource

    @BindsOptionalOf
    abstract fun oemFreezerPauseSource(): OemFreezerPauseSource

    @BindsOptionalOf
    abstract fun batteryUseSource(): BatteryUseSource

    @BindsOptionalOf
    abstract fun storageUseSource(): StorageUseSource

    @BindsOptionalOf
    abstract fun hookPolicyChannel(): HookPolicyChannel

    @BindsOptionalOf
    abstract fun featureDescriptorSource(): FeatureDescriptorSource

    @BindsOptionalOf
    abstract fun fakeBaseStationSource(): FakeBaseStationSource

    @BindsOptionalOf
    abstract fun capabilityRegistry(): CapabilityRegistry
}

/**
 * The requests that this phone's modem refuses, as the bridge reports them. The app binds it to the
 * bridge health. The names are the request kinds as the bridge writes them, for example
 * `nas_subscription_bind`.
 */
fun interface ModemRefusalSource {
    /** The refused requests now. A list can only grow while a session lasts. */
    fun requests(): Flow<List<String>>
}

/**
 * The battery use of NightJar for the Monitoring screen. The app binds it to a root read, which is slow
 * and can show a superuser notice, so only the Monitoring screen calls it, once per opening.
 */
fun interface BatteryUseSource {
    /** The battery use in percent per day, or null when it cannot be read. */
    suspend fun percentPerDay(): Double?
}

/**
 * The space that the data of NightJar uses (the database and its files), for the Monitoring screen.
 * The app binds it to a read of the data folder. The screen reads it once per opening. Without a
 * source, the Storage row does not show.
 */
fun interface StorageUseSource {
    /** The used space in bytes, or null when it cannot be read. */
    suspend fun bytes(): Long?
}

/**
 * The fake base station reports of the OEM modem check, for the Monitoring screen. The app binds it to
 * the stored findings of that check. The screen shows the row only while LSPosed is active, because the
 * reports come through the hook. The screen reads it once per opening.
 */
fun interface FakeBaseStationSource {
    /** The reports of the last 7 days, or null when they cannot be read. */
    suspend fun lastWeek(): FakeBaseStationUse?
}

/**
 * Says whether the modem of this phone encrypts the message contents in its logs, from the device
 * profile of the phone. The app binds it to the matched profile. Without a source, or when the
 * profile does not say so, the screen shows no such limit.
 */
fun interface ModemLogLimitSource {
    /** True while the device profile says that message contents are encrypted in the modem logs. */
    fun messagesEncrypted(): Flow<Boolean>
}

/**
 * Says whether an OEM app freezer can pause monitoring with the screen off: the device profile says that the phone
 * has one, and the hook that keeps NightJar out of it is not installed. The app binds it to the profile and the hook
 * health. Without a source, or on a phone whose profile names no such freezer, the screen shows no such limit.
 */
fun interface OemFreezerLimitSource {
    /** True while the OEM app freezer can pause monitoring with the screen off. It emits at each change. */
    fun pausesMonitoring(): Flow<Boolean>
}

/**
 * Counts how often the OEM app freezer paused NightJar since the app started: each bridge session that ended because
 * the app read nothing. The app binds it to the bridge client. Without a source the count is 0 and the screen names
 * no pauses.
 */
fun interface OemFreezerPauseSource {
    /** The pauses since app start. It starts at 0, never goes down, and emits at each change. */
    fun pausesSinceStart(): Flow<Long>
}

/**
 * Says whether the key that protects the database key of NightJar is kept in software on this
 * phone, as the Keystore reports it. The app binds it to the Keystore. Without a source, or when
 * the Keystore does not say, the screen shows no such limit.
 */
fun interface DatabaseKeyLevelSource {
    /** True while the Keystore says that the database key is kept in software. */
    fun inSoftware(): Flow<Boolean>
}

/**
 * The refused-request codes to show for [names]: each code once, in the order of first mention,
 * trimmed and in lower case. A blank name is dropped. The screen turns a code into a plain
 * sentence and never shows the code itself.
 */
fun modemRefusalNames(names: List<String>): List<String> = names
    .map { it.trim().lowercase() }
    .filter { it.isNotEmpty() }
    .distinct()

/** The OEM name for display, or null when Android gives none. A name in lower case gets a capital. */
internal fun oemNameOf(manufacturer: String?): String? {
    val name = manufacturer?.trim().orEmpty()
    if (name.isEmpty() || name.equals("unknown", ignoreCase = true)) return null
    return if (name == name.lowercase()) name.replaceFirstChar { it.uppercase() } else name
}
