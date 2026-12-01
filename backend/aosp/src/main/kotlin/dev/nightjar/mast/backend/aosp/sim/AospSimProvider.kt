package dev.nightjar.mast.backend.aosp.sim

import android.content.Context
import dev.nightjar.mast.dal.api.capability.CapabilityId
import dev.nightjar.mast.dal.api.model.EfReadResult
import dev.nightjar.mast.dal.api.model.ElementaryFile
import dev.nightjar.mast.dal.api.model.EsimProfile
import dev.nightjar.mast.dal.api.model.Plmn
import dev.nightjar.mast.dal.api.model.SimInfo
import dev.nightjar.mast.dal.api.plugin.CORE_API_LEVEL
import dev.nightjar.mast.dal.api.plugin.PluginMeta
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.dal.api.provider.SimProvider
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import nightjar.contract.v1.CarrierPrivilegeObserved
import nightjar.contract.v1.SuciProvisioning
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.cancellation.CancellationException

/**
 * The SIM provider of the framework backend. It serves the SIM identity capability only: the
 * current state of each slot, with the keyed ICCID hash and never the raw ICCID.
 *
 * - It reads the slots with the same framework source, hasher and change rules as the SIM change
 *   collector. A SIM that did not change is in [slots] from the first read, so the app can know
 *   the SIMs that are in the phone at start without a SIM change event.
 * - [slots] is empty until the first read. A slot that the framework does not report in a definite
 *   state is left out. A slot that is missing from one reading keeps its last state.
 * - A read that fails, or a denied permission, keeps the last slots and is counted in
 *   [readFailures]. Unknown never reads as "no SIM": the slots are only replaced by a good read.
 * - It reads again at each framework SIM change. When the framework gives no change triggers,
 *   only the first read is made.
 * - The other functions serve capabilities that this provider does not list in [meta]: the SIM
 *   files read gives [EfReadResult.Unsupported], the concealed identity gives null, and the eSIM
 *   profile and carrier privilege lists throw [UnsupportedOperationException], because an empty
 *   list would read as "none". The home network comes from the last read.
 *
 * Call [start] once to begin the reads.
 */
class AospSimProvider internal constructor(
    private val source: SimStateSource,
    private val hasher: IccidHasher,
    private val readDispatcher: CoroutineDispatcher,
) : SimProvider {

    override val meta: PluginMeta = PluginMeta(
        id = PLUGIN_ID,
        version = PLUGIN_VERSION,
        apiLevels = CORE_API_LEVEL..CORE_API_LEVEL,
        requires = emptySet(),
        provides = setOf(SIM_IDENTITY),
    )

    private val started = AtomicBoolean(false)
    private val failures = AtomicLong(0L)
    private val tracker = SimChangeTracker()
    private val mutableSlots = MutableStateFlow<List<SimInfo>>(emptyList())

    @Volatile
    private var homes: Map<Int, Plmn> = emptyMap()

    override val slots: StateFlow<List<SimInfo>> = mutableSlots.asStateFlow()

    /** How many reads failed or were denied. */
    val readFailures: Long get() = failures.get()

    /**
     * Starts the reads in [scope]: one at once, then one after each SIM change. Returns false when
     * it was already started.
     */
    fun start(scope: CoroutineScope): Boolean {
        if (!started.compareAndSet(false, true)) return false
        scope.launch {
            source.changes()
                .onStart { emit(SimTrigger.CHANGE) }
                .catch {
                    // The change triggers failed: the slots keep the last good read.
                    failures.incrementAndGet()
                }
                .conflate()
                .collect { refresh() }
        }
        return true
    }

    /** Reads the slots once. Only this provider's single read job calls it, one call at a time. */
    internal suspend fun refresh() {
        val read = try {
            withContext(readDispatcher) { source.read() }
        } catch (e: CancellationException) {
            throw e
        } catch (e: RuntimeException) {
            SimRead.Failed(e.javaClass.simpleName)
        }
        when (read) {
            SimRead.PermissionDenied, is SimRead.Failed -> failures.incrementAndGet()
            is SimRead.Slots -> {
                // The changes are the collector's job. Here only the state of each slot counts.
                tracker.update(read.slots.map { slotIdentityOf(it, hasher) }, read.confirmedSlotCount)
                homes = tracker.stored()
                    .mapNotNull { (slot, identity) -> identity.homePlmn?.let { slot to it } }
                    .toMap()
                mutableSlots.value = tracker.snapshot()
            }
        }
    }

    override suspend fun readEf(sim: SimSlot, ef: ElementaryFile): EfReadResult = EfReadResult.Unsupported

    override suspend fun homePlmn(sim: SimSlot): Plmn? = if (sim.isDevice) null else homes[sim.index]

    override suspend fun suciProvisioning(sim: SimSlot): SuciProvisioning? = null

    override suspend fun esimProfiles(): List<EsimProfile> =
        throw UnsupportedOperationException("The framework SIM provider does not list eSIM profiles.")

    override suspend fun carrierPrivilegedPackages(sim: SimSlot): List<CarrierPrivilegeObserved> =
        throw UnsupportedOperationException("The framework SIM provider does not list carrier privileges.")

    companion object {
        /** The plug-in id of this provider. */
        const val PLUGIN_ID: String = "aosp_sim"

        private const val PLUGIN_VERSION: Int = 1

        /** The capability that this provider serves. */
        val SIM_IDENTITY: CapabilityId = CapabilityId("obs.sim.identity")

        /**
         * The provider over the framework SIM state of [context]. With [rootReader], an ICCID that
         * the framework hides comes from the subscription table (see [RootIccidSimStateSource]).
         * Call [start] to begin the reads.
         */
        fun create(
            context: Context,
            hasher: IccidHasher,
            readDispatcher: CoroutineDispatcher,
            rootReader: SimInfoRootReader? = null,
        ): AospSimProvider =
            AospSimProvider(simStateSource(context, rootReader), hasher, readDispatcher)

        /** The framework SIM state of [context], with the root ICCID fill when [rootReader] is set. */
        internal fun simStateSource(context: Context, rootReader: SimInfoRootReader?): SimStateSource {
            val framework = AndroidSimStateSource(context.applicationContext)
            return if (rootReader == null) framework else RootIccidSimStateSource(framework, rootReader)
        }
    }
}
