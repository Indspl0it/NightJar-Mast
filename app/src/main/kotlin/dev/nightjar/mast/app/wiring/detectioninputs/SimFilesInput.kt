package dev.nightjar.mast.app.wiring.detectioninputs

import dev.nightjar.mast.core.api.event.EventType
import dev.nightjar.mast.dal.api.capability.Availability
import dev.nightjar.mast.dal.api.capability.AvailabilityStatus
import dev.nightjar.mast.dal.api.capability.CapabilityId
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import nightjar.contract.v1.Confidence
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.SimFileChanged
import nightjar.contract.v1.Source
import okio.ByteString.Companion.toByteString
import java.security.MessageDigest

/**
 * The SIM files that a SIM toolkit REFRESH can change, read through a [SimFileReader] (on Qualcomm
 * the QMI UIM reads of the chipset backend, through the bridge read list).
 *
 * At each trigger each watched file is read and hashed with SHA-256. A trigger is an event after
 * which a file can have changed: a SIM toolkit command, a SIM change, a registration change, a
 * change of the subscription list, a SIM that reaches the LOADED state, the app resuming (see
 * [TRIGGER_TYPES]). No timer and no settle wait reads the files. A hash that differs from the last one gives one `SimFileChanged` event with both
 * hashes; the file content never leaves this object. The first read after a start is only
 * remembered. The REFRESH detector pairs the change with a REFRESH command of the last ten
 * minutes.
 *
 * The files and their IDs are the standard USIM files of 3GPP TS 31.102, the same on every card.
 *
 * Claim: available once a file read worked, unavailable when the bridge refuses the read, not
 * verified otherwise (no SIM, bridge down).
 */
internal object SimFilesInput {
    val CAPABILITY: CapabilityId = CapabilityId("obs.sim.files")

    const val TIMEOUT_MS: Long = 3_000L

    /** The bus events after which a watched file can have changed. */
    val TRIGGER_TYPES: Set<EventType> = setOf(
        EventType.SIM_CHANGED,
        EventType.REGISTRATION_STATE,
    )

    private const val SEQ_PER_MS: Long = 1_000L
    private const val SEQ_OFFSET: Long = 500L

    private val USIM: List<Int> = listOf(0x3F00, 0x7FFF)
    private val USIM_5GS: List<Int> = listOf(0x3F00, 0x7FFF, 0x5FC0)

    /** One watched file. A record file is read by its first record. */
    data class Watched(val ef: SimFileChanged.Ef, val fileId: Int, val path: List<Int>, val record: Boolean) {
        val pathText: String = (path + fileId).joinToString("/") { "%04X".format(it) }
    }

    val WATCHED: List<Watched> = listOf(
        Watched(SimFileChanged.Ef.EF_PLMNWACT, 0x6F60, USIM, record = false),
        Watched(SimFileChanged.Ef.EF_OPLMNWACT, 0x6F61, USIM, record = false),
        Watched(SimFileChanged.Ef.EF_HPLMNWACT, 0x6F62, USIM, record = false),
        Watched(SimFileChanged.Ef.EF_FPLMN, 0x6F7B, USIM, record = false),
        Watched(SimFileChanged.Ef.EF_SMSP, 0x6F42, USIM, record = true),
        Watched(SimFileChanged.Ef.EF_CFIS, 0x6FCB, USIM, record = true),
        Watched(SimFileChanged.Ef.EF_SUCI_CALC_INFO, 0x4F07, USIM_5GS, record = false),
    )

    /** The result of reading one watched file. The chipset code behind [SimFileReader] makes it. */
    sealed interface FileRead {
        /** The file content. It is only for hashing. */
        class Data(val bytes: ByteArray) : FileRead

        /** The bridge or the modem refuses the read. */
        data object Refused : FileRead

        /** No data: no SIM in the slot, no reply, or a reply that is not whole. */
        data object Unavailable : FileRead
    }

    /**
     * Reads one watched file of the SIM in a slot. The chipset backend implements it (QMI UIM on
     * Qualcomm), so this object holds no service number, message number or wire format.
     */
    fun interface SimFileReader {
        suspend fun read(slot: Int, file: Watched): FileRead
    }

    enum class Seen { NOTHING, READ, NO_READ, REFUSED }

    fun availability(seen: Seen): Availability = when (seen) {
        Seen.READ -> probed(CAPABILITY, AvailabilityStatus.AVAILABLE)
        Seen.REFUSED -> probed(CAPABILITY, AvailabilityStatus.UNAVAILABLE)
        Seen.NOTHING, Seen.NO_READ -> notVerified()
    }

    fun sha256(data: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(data)

    /**
     * Reads every watched file of each slot in [slots] with [reader] at
     * each value of [triggers], and emits a `SimFileChanged` event for each file whose hash changed.
     * [triggers] gives one value at start and one at each event that can change a file. [seen]
     * receives the result of each round.
     */
    fun events(
        slots: () -> List<Int>,
        reader: SimFileReader,
        wallMs: () -> Long,
        elapsedNs: () -> Long,
        seen: (Seen) -> Unit,
        triggers: Flow<Unit>,
    ): Flow<NormalizedEvent> = flow {
        val last = HashMap<Pair<Int, SimFileChanged.Ef>, ByteArray>()
        var lastSeq = 0L
        triggers.collect {
            var round = Seen.NO_READ
            for (slot in slots()) {
                for (file in WATCHED) {
                    val data = when (val read = reader.read(slot, file)) {
                        is FileRead.Data -> read.bytes
                        FileRead.Refused -> {
                            if (round == Seen.NO_READ) round = Seen.REFUSED
                            null
                        }
                        FileRead.Unavailable -> null
                    } ?: continue
                    round = Seen.READ
                    val hash = sha256(data)
                    val key = slot to file.ef
                    val before = last.put(key, hash)
                    if (before != null && !before.contentEquals(hash)) {
                        val now = wallMs()
                        lastSeq = maxOf(lastSeq + 1, now * SEQ_PER_MS + SEQ_OFFSET)
                        emit(event(slot, file, before, hash, now, elapsedNs(), lastSeq))
                    }
                }
            }
            seen(round)
        }
    }

    @Suppress("LongParameterList")
    fun event(
        slot: Int,
        file: Watched,
        before: ByteArray,
        after: ByteArray,
        nowMs: Long,
        nowNs: Long,
        seq: Long,
    ): NormalizedEvent = NormalizedEvent(
        seq = seq,
        ts_elapsed_ns = nowNs,
        sim = slot,
        source = Source.SOURCE_QMI,
        confidence = Confidence.CONFIDENCE_HIGH,
        backend = AppInputClaims.BACKEND,
        ts_wall_ms = nowMs,
        sim_file_changed = SimFileChanged(
            ef = file.ef,
            path = file.pathText,
            old_sha256 = before.toByteString(),
            new_sha256 = after.toByteString(),
            after_refresh = false,
        ),
    )
}
