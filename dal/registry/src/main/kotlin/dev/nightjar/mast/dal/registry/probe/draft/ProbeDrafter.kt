package dev.nightjar.mast.dal.registry.probe.draft

import dev.nightjar.mast.dal.registry.chipset.ChipsetCatalog
import dev.nightjar.mast.dal.registry.chipset.EfsData
import dev.nightjar.mast.dal.registry.probe.checks.CapabilityProbe
import dev.nightjar.mast.dal.registry.probe.checks.ProbeSources
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * One finished draft.
 *
 * @property json The draft document text (see [DraftProfileBuilder]).
 * @property profileId The profile id of the draft, also its file name without `.json`.
 * @property warnings Why the draft is not ready to ship. A draft with warnings still runs at T3.
 * @property bridgeTrusted False when a release build runs a bridge without a known release
 *   signature. The host CLI refuses such a draft.
 */
class DraftResult(
    val json: String,
    val profileId: String,
    val warnings: List<DraftWarning>,
    val bridgeTrusted: Boolean,
)

/**
 * Makes a draft device profile of this phone: it runs the capability probe, reads the build
 * properties, the full QRTR service list, the modem file tree (names only), the OEM RIL surface,
 * the database identity and the bridge signature, and formats them.
 *
 * Read-only: it uses [CapabilityProbe] (read-only modem commands only), [ProbeSources] and
 * [DraftSources] reads, and an [EfsLister], which has no write function. It holds no reference to
 * a modem file store or a guarded writer.
 *
 * Every read has [readTimeout]. A read that fails, times out or gives nothing is recorded as
 * unknown, never as supported. One draft runs at a time; a second call waits for the first.
 *
 * @param f3MapForDigest Returns the id of the F3 map that lists a database SHA-256, or null.
 */
class ProbeDrafter(
    private val probe: CapabilityProbe,
    private val probeSources: ProbeSources,
    private val draftSources: DraftSources,
    private val efsLister: EfsLister,
    private val chipsets: ChipsetCatalog,
    private val f3MapForDigest: (String) -> String?,
    private val readTimeout: Duration = 5.seconds,
    private val clockMs: () -> Long = System::currentTimeMillis,
    private val efsWalkerFor: (EfsData) -> EfsTreeWalker = { EfsTreeWalker.forFamily(efsLister, it) },
) {
    private val mutex = Mutex()

    init {
        require(readTimeout.isPositive() && readTimeout.isFinite()) { "readTimeout must be positive: $readTimeout" }
    }

    /**
     * Makes the draft. Every draft read is caught and recorded as unknown. Only a failure of the
     * capability probe itself, or cancellation, comes out as an exception.
     */
    suspend fun draftProfile(): DraftResult = mutex.withLock {
        val createdAtMs = clockMs()
        coroutineScope {
            val report = async { probe.run(null) }
            val manufacturer = async { read { probeSources.systemProperty(PROP_MANUFACTURER) } }
            val model = async { read { probeSources.systemProperty(PROP_MODEL) } }
            val fingerprint = async { read { probeSources.systemProperty(PROP_FINGERPRINT) } }
            val buildId = async { read { probeSources.systemProperty(PROP_BUILD_ID) } }
            val qrtr = async { read { probeSources.qrtrServices() } }
            val socMaker = async { read { probeSources.systemProperty(CapabilityProbe.PROP_SOC_MANUFACTURER) } }
            // The chipset family names the modem file tree to list. A family with no such tree gets no walk.
            val tree = async {
                val family = chipsets.byMaker(socMaker.await()) ?: qrtr.await()?.let { chipsets.byDiagService(it) }
                val efs = family?.efs
                if (efs == null) EfsTree.NOT_WALKED else efsWalkerFor(efs).walk()
            }
            val services = async { read { draftSources.serviceList() } }
            val vintf = async { read { draftSources.vintfHals() } }
            val qdb = async { read { draftSources.qdbIdentity() } }
            val bridge = async { read { draftSources.bridgeIntegrity() } }

            val identity = qdb.await()
            val digest = identity?.sha256
            val mapId = digest?.let { d -> runCatchingPlain { f3MapForDigest(d) } }
            val document = DraftProfileBuilder.build(
                DraftInputs(
                    manufacturer = manufacturer.await(),
                    model = model.await(),
                    fingerprint = fingerprint.await(),
                    buildId = buildId.await(),
                    report = report.await(),
                    qrtrListed = qrtr.await(),
                    efsTree = tree.await(),
                    oemRil = OemRilScanner.scan(services.await(), vintf.await()),
                    qdbIdentity = identity,
                    f3MapId = mapId,
                    bridge = bridge.await(),
                    appDebuggable = draftSources.appDebuggable,
                    createdAtMs = createdAtMs,
                ),
                chipsets,
            )
            DraftResult(DraftJson.write(document.json), document.profileId, document.warnings, document.bridgeTrusted)
        }
    }

    /** Runs [block] within [readTimeout]. Returns null when it fails, times out or gives null. */
    private suspend fun <T : Any> read(block: suspend () -> T?): T? = try {
        withTimeoutOrNull(readTimeout) { block() }
    } catch (e: TimeoutCancellationException) {
        // A timeout inside the source. A timeout of the caller cancels it, and ensureActive throws.
        currentCoroutineContext().ensureActive()
        null
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        null
    }

    private inline fun <T : Any> runCatchingPlain(block: () -> T?): T? = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        null
    }

    companion object {
        const val PROP_MANUFACTURER: String = "ro.product.manufacturer"
        const val PROP_MODEL: String = "ro.product.model"
        const val PROP_FINGERPRINT: String = "ro.build.fingerprint"
        const val PROP_BUILD_ID: String = "ro.build.id"
    }
}
