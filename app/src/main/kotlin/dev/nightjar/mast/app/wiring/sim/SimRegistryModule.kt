package dev.nightjar.mast.app.wiring.sim

import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import dev.nightjar.mast.app.wiring.startup.AppStartOrder
import dev.nightjar.mast.app.wiring.startup.AppStartScope
import dev.nightjar.mast.app.wiring.startup.AppStartTask
import dev.nightjar.mast.core.api.event.EventBus
import dev.nightjar.mast.core.api.event.EventFilter
import dev.nightjar.mast.backend.aosp.sim.IccidHasher
import dev.nightjar.mast.backend.aosp.sim.SimInfoRootReader
import dev.nightjar.mast.bridge.launcher.BridgeLauncher
import dev.nightjar.mast.core.api.event.EventType
import dev.nightjar.mast.core.api.security.NjLog
import dev.nightjar.mast.dal.api.provider.SimProvider
import dev.nightjar.mast.store.api.EventDao
import dev.nightjar.mast.store.api.IdentifierHasher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import javax.inject.Provider
import javax.inject.Singleton

/**
 * Binds the SIM registry and its slot lookup, and starts it at app start, before the recorder,
 * so the recorder finds the SIM rows of the slots. The registry follows the SIM change events and
 * the current slots of the SIM provider. It also binds the ICCID hasher of the framework backend.
 */
@Module
@InstallIn(SingletonComponent::class)
object SimRegistryModule {
    private const val TAG = "NightJarSim"

    /** Before the recorder: its samples need the SIM row ids. */
    const val ORDER: Int = AppStartOrder.RECORDER - 10

    @Provides
    @Singleton
    fun simRegistry(dao: EventDao): SimRegistry = SimRegistry(
        store = EventDaoSimRowStore(dao),
        log = SimRegistryLog { message, error -> NjLog.w(TAG, message, error) },
    )

    @Provides
    fun simIdLookup(registry: SimRegistry): SimIdLookup = registry

    /**
     * The ICCID hash of the framework SIM reads: the keyed identifier hash of the store, with the
     * per-install secret. A hasher failure (for example the secret is not ready yet) gives no hash.
     */
    @Provides
    fun iccidHasher(hasher: IdentifierHasher): IccidHasher = IccidHasher { iccid -> hasher.iccidHash(iccid) }

    /**
     * The root read of the subscription table for the eSIM profile collector: one `content query`
     * through the root shell. A projection that is not plain column names is refused (it never
     * reaches the shell), and a failed or denied root call gives null.
     */
    @Provides
    @Singleton
    fun simInfoRootReader(): SimInfoRootReader = SimInfoRootReader { projection ->
        if (!PROJECTION.matches(projection)) return@SimInfoRootReader null
        val result = try {
            BridgeLauncher.SuShell().run("content query --uri content://telephony/siminfo --projection $projection", SIMINFO_TIMEOUT_MS)
        } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
            null
        }
        result?.takeIf { it.exitCode == 0 }?.stdout
    }

    private val PROJECTION = Regex("[A-Za-z_]+(:[A-Za-z_]+)*")
    private const val SIMINFO_TIMEOUT_MS: Long = 10_000L

    @Provides
    @IntoSet
    fun simRegistryTask(
        registry: Provider<SimRegistry>,
        bus: Provider<EventBus>,
        simProvider: Provider<SimProvider>,
        @AppStartScope scope: CoroutineScope,
    ): AppStartTask = object : AppStartTask {
        override val name: String = "sim_registry"
        override val order: Int = ORDER

        override fun start() {
            val events = bus.get().events(EventFilter(types = setOf(EventType.SIM_CHANGED)))
            val sims = registry.get()
            scope.launch { sims.run(events) }
            // The SIMs in the phone now, also the ones that did not change since the last run and
            // so send no SIM change event. Hashed identities only, and no event is published.
            scope.launch { sims.follow(simProvider.get().slots, System::currentTimeMillis) }
        }
    }
}
