package dev.nightjar.mast.app.wiring.contextbus

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.context.state.AlgorithmKey
import dev.nightjar.mast.context.state.AttachTrigger
import dev.nightjar.mast.context.state.ContextRecord
import dev.nightjar.mast.context.state.ContextSnapshot
import dev.nightjar.mast.context.state.Disconnect
import dev.nightjar.mast.context.state.OwnChangeSource
import dev.nightjar.mast.context.state.OwnNetTypeChange
import dev.nightjar.mast.context.state.RejectInfo
import dev.nightjar.mast.context.state.RejectProtection
import dev.nightjar.mast.context.state.SignalSample
import dev.nightjar.mast.context.state.Stamped
import dev.nightjar.mast.core.api.model.detection.Familiarity
import dev.nightjar.mast.core.api.model.detection.NegotiatedAlgorithms
import dev.nightjar.mast.core.api.model.detection.TwoGPresence
import dev.nightjar.mast.dal.api.model.Plmn
import dev.nightjar.mast.dal.api.plugin.SimSlot
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import nightjar.contract.v1.CellKey
import nightjar.contract.v1.CipherAlg
import nightjar.contract.v1.IntegrityAlg
import nightjar.contract.v1.Layer
import nightjar.contract.v1.NetType
import nightjar.contract.v1.RegistrationState
import nightjar.contract.v1.RejectReceived
import nightjar.contract.v1.SecurityState
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

@OptIn(ExperimentalCoroutinesApi::class)
class FileContextSnapshotStoreTest {

    @get:Rule
    val temp = TemporaryFolder()

    private val home = Plmn("001", "01")

    /** A record with every field set, synthetic values only. */
    private fun fullRecord(sim: Int = 0) = ContextRecord(
        sim = SimSlot(sim),
        servingPlmn = Stamped(Plmn("001", "01"), atNs = 10L),
        netType = Stamped(NetType.NET_TYPE_LTE, atNs = 11L),
        cellKey = Stamped(
            CellKey(net_type = NetType.NET_TYPE_LTE, mcc = "001", mnc = "01", tac_or_lac = 1, cell_id = 1L),
            atNs = 12L,
        ),
        tac = Stamped(1L, atNs = 13L),
        arfcn = Stamped(1300, atNs = 14L, stale = true),
        band = Stamped("B3", atNs = 15L),
        rsrpDbm = Stamped(-95, atNs = 16L),
        sinrDb = Stamped(12.5, atNs = 17L),
        roaming = Stamped(false, atNs = 18L),
        countryMcc = Stamped("001", atNs = 19L),
        twoGPresence = Stamped(TwoGPresence.TWO_G_NORMAL_HERE, atNs = 20L),
        securityState = Stamped(SecurityState.SECURITY_STATE_NAS_SECURE, atNs = 21L),
        algorithms = mapOf(
            AlgorithmKey(Layer.LAYER_NAS, NetType.NET_TYPE_LTE) to Stamped(
                NegotiatedAlgorithms(CipherAlg.CIPHER_ALG_EEA2, IntegrityAlg.INTEGRITY_ALG_EIA2),
                atNs = 22L,
            ),
            AlgorithmKey(Layer.LAYER_AS, NetType.NET_TYPE_LTE) to Stamped(
                NegotiatedAlgorithms(cipher = null, integrity = null),
                atNs = 23L,
            ),
        ),
        registrationState = Stamped(RegistrationState.State.STATE_REGISTERED_HOME, atNs = 24L),
        lastReject = RejectInfo(
            cause = 15,
            protection = RejectProtection.UNPROTECTED,
            procedure = RejectReceived.Procedure.PROCEDURE_ATTACH,
            atNs = 25L,
        ),
        disconnects = listOf(Disconnect(27L, 28L), Disconnect(29L, null)),
        droppedDisconnects = 3L,
        lastLongDisconnect = Disconnect(27L, 28L),
        familiarity = Stamped(Familiarity(cellDaysSeen = 4, familiarArea = true, familiarWifiInRange = false), 30L),
        signalHistory = listOf(SignalSample(31L, -100, NetType.NET_TYPE_LTE)),
        lastHighNetTypeLossNs = 32L,
        ownNetTypeChanges = listOf(OwnNetTypeChange(33L, OwnChangeSource.NIGHTJAR)),
        lastAttachTrigger = Stamped(AttachTrigger.BOOT, atNs = 34L),
        lastEventNs = 35L,
    )

    private fun snapshot(record: ContextRecord) = ContextSnapshot.of(record, wallMs = 1_000L, elapsedNs = 2_000L)

    @Test
    fun `every field survives a round trip`() {
        val original = snapshot(fullRecord())

        val decoded = ContextSnapshotCodec.decode(ContextSnapshotCodec.encode(original))

        assertThat(decoded).isEqualTo(original)
    }

    @Test
    fun `an empty record survives a round trip`() {
        val original = snapshot(ContextRecord(SimSlot(1)))

        assertThat(ContextSnapshotCodec.decode(ContextSnapshotCodec.encode(original))).isEqualTo(original)
    }

    @Test
    fun `the home network is never in the bytes`() {
        val withHome = fullRecord().copy(homePlmn = Plmn("001", "999"))
        val bytes = ContextSnapshotCodec.encode(snapshot(withHome))

        assertThat(String(bytes, Charsets.ISO_8859_1)).doesNotContain("999")
        assertThat(ContextSnapshotCodec.decode(bytes)?.record?.homePlmn).isNull()
    }

    @Test
    fun `damaged short long and foreign input reads as nothing`() {
        val bytes = ContextSnapshotCodec.encode(snapshot(fullRecord()))

        val flipped = bytes.copyOf().also { it[bytes.size / 2] = (it[bytes.size / 2].toInt() xor 0x01).toByte() }
        assertThat(ContextSnapshotCodec.decode(flipped)).isNull()
        assertThat(ContextSnapshotCodec.decode(bytes.copyOf(bytes.size - 1))).isNull()
        assertThat(ContextSnapshotCodec.decode(bytes + byteArrayOf(0))).isNull()
        assertThat(ContextSnapshotCodec.decode(ByteArray(0))).isNull()
        assertThat(ContextSnapshotCodec.decode(ByteArray(ContextSnapshotCodec.MAX_BYTES + 1))).isNull()
        assertThat(ContextSnapshotCodec.decode("not a snapshot".toByteArray())).isNull()
    }

    @Test
    fun `the store saves and loads each slot in its own file`() = runTest {
        val folder = File(temp.root, "context")
        val store = FileContextSnapshotStore(folder, StandardTestDispatcher(testScheduler))
        val first = snapshot(fullRecord(sim = 0).copy(homePlmn = home))
        val second = snapshot(ContextRecord(SimSlot(1)))

        store.save(first)
        store.save(second)

        assertThat(store.load(SimSlot(0))).isEqualTo(first)
        assertThat(store.load(SimSlot(0))?.record?.homePlmn).isNull()
        assertThat(store.load(SimSlot(1))).isEqualTo(second)
        assertThat(store.load(SimSlot(2))).isNull()
        assertThat(store.failedSaves).isEqualTo(0L)
        // Only the two snapshot files are left: no temporary file.
        assertThat(folder.list()?.sorted()).containsExactly("sim0.ctx", "sim1.ctx")
    }

    @Test
    fun `a later save replaces the earlier one`() = runTest {
        val store = FileContextSnapshotStore(temp.root, StandardTestDispatcher(testScheduler))
        store.save(snapshot(ContextRecord(SimSlot(0))))
        val newer = ContextSnapshot.of(fullRecord(), wallMs = 5_000L, elapsedNs = 6_000L)

        store.save(newer)

        assertThat(store.load(SimSlot(0))).isEqualTo(newer)
    }

    @Test
    fun `a damaged too large or misplaced file loads as nothing`() = runTest {
        val store = FileContextSnapshotStore(temp.root, StandardTestDispatcher(testScheduler))
        File(temp.root, "sim0.ctx").writeBytes(byteArrayOf(1, 2, 3))
        File(temp.root, "sim1.ctx").writeBytes(ByteArray(ContextSnapshotCodec.MAX_BYTES + 10))
        // A snapshot of slot 0 in the file of slot 2 is not used for slot 2.
        File(temp.root, "sim2.ctx").writeBytes(ContextSnapshotCodec.encode(snapshot(fullRecord(sim = 0))))

        assertThat(store.load(SimSlot(0))).isNull()
        assertThat(store.load(SimSlot(1))).isNull()
        assertThat(store.load(SimSlot(2))).isNull()
        assertThat(store.load(SimSlot(3))).isNull()
        assertThat(store.load(SimSlot.DEVICE)).isNull()
    }

    @Test
    fun `a save into a folder that cannot be made is counted and does not throw`() = runTest {
        val blocker = temp.newFile("blocker")
        val store = FileContextSnapshotStore(File(blocker, "context"), StandardTestDispatcher(testScheduler))

        store.save(snapshot(ContextRecord(SimSlot(0))))

        assertThat(store.failedSaves).isEqualTo(1L)
        assertThat(store.load(SimSlot(0))).isNull()
    }

    @Test
    fun `slots past the limit are neither saved nor loaded`() = runTest {
        val store = FileContextSnapshotStore(temp.root, StandardTestDispatcher(testScheduler))

        store.save(snapshot(ContextRecord(SimSlot(9))))

        assertThat(temp.root.list()).isEmpty()
        assertThat(store.load(SimSlot(9))).isNull()
    }
}
