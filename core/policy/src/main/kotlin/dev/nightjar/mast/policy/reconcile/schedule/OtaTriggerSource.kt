package dev.nightjar.mast.policy.reconcile.schedule

import dev.nightjar.mast.core.api.event.EventBus
import dev.nightjar.mast.core.api.event.EventFilter
import dev.nightjar.mast.core.api.event.EventType
import dev.nightjar.mast.core.api.security.NjLog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import java.io.IOException

/** Gives the build fingerprint of the phone software. The app reads it from the system build. */
fun interface BuildFingerprintSource {
    /** The current build fingerprint, or null when it cannot be read. */
    fun current(): String?
}

/**
 * The builds that the reconciler saw last.
 *
 * @property fingerprint The phone build fingerprint, or null when none was seen.
 * @property extBuildId The modem firmware build ID (`EXT_BUILD_ID`), or null when none was seen.
 */
@Serializable
data class BuildMarker(
    @SerialName("fingerprint") val fingerprint: String? = null,
    @SerialName("ext_build_id") val extBuildId: String? = null,
)

/** Keeps the [BuildMarker] across restarts. [FileBuildMarkerStore] is the file implementation. */
interface BuildMarkerStore {
    /** The stored marker, or null when none is stored or the stored one cannot be read. */
    suspend fun load(): BuildMarker?

    /**
     * Stores [marker].
     *
     * @throws IOException when it cannot be stored.
     */
    suspend fun save(marker: BuildMarker)
}

/**
 * Asks for a pass of every SIM when the phone build or the modem firmware build changed since the
 * last value that it stored (a system update can reset modem settings).
 *
 * - At the start it compares the build fingerprint with the stored one. A different fingerprint
 *   asks for a pass. The first start, with nothing stored, only stores the value: the boot source
 *   already asks for a pass then.
 * - After that it watches the modem build information on the bus. A modem build ID that differs
 *   from a stored one asks for a pass. An empty or too long build ID is ignored.
 *
 * A marker that cannot be stored is logged; the request still goes out, and the next start
 * compares with the older stored value, which can only cause one extra pass.
 */
class OtaTriggerSource(
    private val fingerprint: BuildFingerprintSource,
    private val markers: BuildMarkerStore,
    private val bus: EventBus,
) : ReconcileTriggerSource {
    override val name: String = "ota"

    override fun triggers(): Flow<ReconcileTrigger> = flow {
        var marker = markers.load() ?: BuildMarker()
        val build = clean(fingerprint.current())
        if (build != null && build != marker.fingerprint) {
            val known = marker.fingerprint != null
            marker = marker.copy(fingerprint = build)
            store(marker)
            if (known) emitOta()
        }
        bus.events(FILTER).collect { event ->
            val id = clean(event.modem_build_info?.ext_build_id) ?: return@collect
            if (id == marker.extBuildId) return@collect
            val known = marker.extBuildId != null
            marker = marker.copy(extBuildId = id)
            store(marker)
            if (known) emitOta()
        }
    }

    private suspend fun FlowCollector<ReconcileTrigger>.emitOta() {
        emit(ReconcileTrigger(TriggerCause.OTA))
    }

    private suspend fun store(marker: BuildMarker) {
        try {
            markers.save(marker)
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            NjLog.w(TAG, "The build marker could not be stored.", e)
        }
    }

    companion object {
        /** The longest build value that the source keeps. A longer value is not a real build ID. */
        const val MAX_BUILD_LENGTH: Int = 256

        private const val TAG: String = "OtaTriggerSource"

        private val FILTER = EventFilter(types = setOf(EventType.MODEM_BUILD_INFO))

        /** [value] without surrounding blanks, or null when it is empty or too long. */
        private fun clean(value: String?): String? =
            value?.trim()?.takeIf { it.isNotEmpty() && it.length <= MAX_BUILD_LENGTH }
    }
}
