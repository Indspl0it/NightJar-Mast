package dev.nightjar.mast.contract.gaps

import com.squareup.wire.ProtoAdapter
import nightjar.contract.v1.Command
import nightjar.contract.v1.DiagFloodCounters
import nightjar.contract.v1.EnforcementEvent
import nightjar.contract.v1.Health
import nightjar.contract.v1.JournalMirror
import nightjar.contract.v1.NetworkTypeGetResult
import nightjar.contract.v1.RemoteprocStateResult
import nightjar.contract.v1.RingStatsResult
import nightjar.contract.v1.SocketAuditResult
import nightjar.contract.v1.SystemCommandResult
import nightjar.contract.v1.WriteResult
import okio.ByteString
import okio.ByteString.Companion.decodeHex
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Round trips of the bridge messages that give the read commands their result messages, the
 * reconnect command, the modem log flood counters in Health, and the journal mirror fields that tie
 * an entry to a SIM and to a modem build. All identifiers are synthetic.
 */
class BridgeResultMessagesRoundTripTest {

    private fun <T : Any> roundTrip(adapter: ProtoAdapter<T>, value: T): T {
        val back = adapter.decode(adapter.encode(value))
        assertEquals(value, back)
        return back
    }

    @Test
    fun theReconnectCommandUsesKindTwentySix() {
        assertEquals(26, Command.Kind.KIND_RECONNECT.value)
        // id 4, then kind 26 (0x1a): field 2 varint.
        val command = Command(id = 4L, kind = Command.Kind.KIND_RECONNECT)
        assertEquals("0804101a".decodeHex(), command.encodeByteString())
        assertEquals(command, Command.ADAPTER.decode("0804101a".decodeHex()))
    }

    @Test
    fun theReadKindsKeepTheirNumbers() {
        assertEquals(14, Command.Kind.KIND_REMOTEPROC_STATE.value)
        assertEquals(15, Command.Kind.KIND_SOCKET_AUDIT.value)
        assertEquals(17, Command.Kind.KIND_NETWORK_TYPE_GET.value)
        assertEquals(18, Command.Kind.KIND_RING_STATS.value)
    }

    @Test
    fun remoteprocStateListsEachProcessor() {
        val result = RemoteprocStateResult(
            procs = listOf(
                RemoteprocStateResult.Proc(name = "modem", state = "running"),
                RemoteprocStateResult.Proc(name = "adsp", state = "offline"),
            ),
        )
        assertEquals(2, roundTrip(RemoteprocStateResult.ADAPTER, result).procs.size)
        assertEquals(ByteString.EMPTY, RemoteprocStateResult().encodeByteString())
    }

    @Test
    fun socketAuditKeepsTheHoldersAndTheTruncationFlag() {
        val result = SocketAuditResult(
            holders = listOf(
                SocketAuditResult.Holder(uid = 1001, pid = 812, process = "com.android.phone", socket = "qrtr"),
                SocketAuditResult.Holder(uid = 10123, pid = 4411, process = "dev.nightjar.mast", socket = "qrtr"),
            ),
            truncated = true,
        )
        val back = roundTrip(SocketAuditResult.ADAPTER, result)
        assertTrue(back.truncated)
        assertEquals(listOf(812, 4411), back.holders.map { it.pid })
        assertFalse(SocketAuditResult.ADAPTER.decode(ByteString.EMPTY).truncated)
    }

    @Test
    fun aResultThatCouldNotSaveTheOldValueSaysSo() {
        val write = WriteResult(txn_id = 7L, status = WriteResult.Status.STATUS_WRITTEN, old_value_not_saved = true)
        assertTrue(roundTrip(WriteResult.ADAPTER, write).old_value_not_saved)
        assertFalse(WriteResult.ADAPTER.decode(ByteString.EMPTY).old_value_not_saved)

        val system = SystemCommandResult(request_id = 8L, old_value_not_saved = true)
        assertTrue(roundTrip(SystemCommandResult.ADAPTER, system).old_value_not_saved)
        assertFalse(SystemCommandResult.ADAPTER.decode(ByteString.EMPTY).old_value_not_saved)
    }

    @Test
    fun networkTypeGetKeepsEachReasonAndWhetherItWasRead() {
        val result = NetworkTypeGetResult(
            sims = listOf(
                NetworkTypeGetResult.Sim(
                    sim = 0,
                    user_bitmask = 0xFFFFFL,
                    user_known = true,
                    enable_2g_bitmask = 0xFFFFEL,
                    enable_2g_known = true,
                ),
                NetworkTypeGetResult.Sim(sim = 1, user_known = false, enable_2g_known = false),
            ),
        )
        val back = roundTrip(NetworkTypeGetResult.ADAPTER, result)
        assertEquals(0xFFFFFL, back.sims[0].user_bitmask)
        assertFalse(back.sims[1].user_known)
    }

    @Test
    fun ringStatsKeepsUnsignedCounters() {
        val result = RingStatsResult(
            capacity_bytes = 8_388_608L,
            used_bytes = 4_194_304L,
            fill_pct = 50,
            events_total = Long.MIN_VALUE,
            dropped_total = 3L,
            oldest_seq = 100L,
            newest_seq = 900L,
        )
        val back = roundTrip(RingStatsResult.ADAPTER, result)
        // A counter above the signed range survives.
        assertEquals(Long.MIN_VALUE, back.events_total)
    }

    @Test
    fun healthCarriesTheFloodCountersOnFieldTen() {
        // Field 10, length-delimited: tag 0x52. The message holds frames_total = 1.
        val health = Health(diag_flood = DiagFloodCounters(frames_total = 1L))
        assertEquals("52020801".decodeHex(), health.encodeByteString())
        assertEquals(health, Health.ADAPTER.decode("52020801".decodeHex()))
        // A bridge that has no log stream open sends no counters.
        assertEquals(null, Health.ADAPTER.decode(ByteString.EMPTY).diag_flood)
    }

    @Test
    fun healthCarriesTheUnsupportedRequestsOnFieldEleven() {
        // Field 11, length-delimited: tag 0x5A. One entry, "nas".
        val health = Health(unsupported_requests = listOf("nas"))
        assertEquals("5A036E6173".decodeHex(), health.encodeByteString())
        assertEquals(health, Health.ADAPTER.decode("5A036E6173".decodeHex()))
        assertEquals(emptyList<String>(), Health.ADAPTER.decode(ByteString.EMPTY).unsupported_requests)
    }

    @Test
    fun floodCountersKeepTheSourcesAndTheOpenBurst() {
        val counters = DiagFloodCounters(
            frames_total = 120_000L,
            bytes_total = 9_000_000L,
            peak_frames_per_s = 2_700,
            peak_bytes_per_s = 190_000,
            open_burst_frames = 57_000L,
            streams_opened = 2,
            top_sources = listOf(
                DiagFloodCounters.Source(source_id = 0x1D15, frames = 40_000L, bytes = 3_000_000L),
                DiagFloodCounters.Source(source_id = 21, frames = 30_000L, bytes = 1_200_000L),
            ),
        )
        val back = roundTrip(DiagFloodCounters.ADAPTER, counters)
        assertEquals(57_000L, back.open_burst_frames)
        assertEquals(listOf(0x1D15, 21), back.top_sources.map { it.source_id })
    }

    @Test
    fun aJournalMirrorEntryKeepsTheSimKeyTheNewValueAndTheBuild() {
        val entry = JournalMirror.Entry(
            txn_id = 12L,
            action_id = "block_2g",
            target = "nettype:enable_2g",
            prev_bytes = "00".decodeHex(),
            state = EnforcementEvent.Phase.PHASE_COMMITTED,
            sim_key = "a1b2c3d4e5f60718a1b2c3d4e5f60718",
            new_bytes = "01".decodeHex(),
            new_absent = false,
            build = "MPSS.DE.7.0",
        )
        val back = roundTrip(JournalMirror.ADAPTER, JournalMirror(entries = listOf(entry)))
        assertEquals("MPSS.DE.7.0", back.entries.single().build)
        assertEquals("01".decodeHex(), back.entries.single().new_bytes)
    }

    @Test
    fun anOlderJournalMirrorEntryReadsWithEmptyNewFields() {
        // An entry from a peer that does not know the new fields: txn_id 5 and nothing else.
        val old = JournalMirror.Entry.ADAPTER.decode("0805".decodeHex())
        assertEquals("", old.sim_key)
        assertEquals("", old.build)
        assertEquals(ByteString.EMPTY, old.new_bytes)
        assertFalse(old.new_absent)
    }
}
