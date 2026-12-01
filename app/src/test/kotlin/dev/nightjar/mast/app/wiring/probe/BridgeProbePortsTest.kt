package dev.nightjar.mast.app.wiring.probe

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeHealth
import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeState
import dev.nightjar.mast.dal.api.model.ChannelState
import dev.nightjar.mast.dal.api.model.ModemRunState
import dev.nightjar.mast.dal.api.model.QdbStatus
import dev.nightjar.mast.dal.registry.qdb.F3MapMatch
import kotlinx.coroutines.test.runTest
import nightjar.contract.v1.Health
import org.junit.Test
import java.nio.file.Files

class BridgeProbePortsTest {

    @Test
    fun channelIsReadyOnlyWhileTheBridgeIsUp() {
        assertThat(BridgeModemCommandChannel.channelState(BridgeHealth(BridgeState.UP, sessionId = 1L)))
            .isEqualTo(ChannelState.READY)
        assertThat(BridgeModemCommandChannel.channelState(BridgeHealth(BridgeState.CONNECTING)))
            .isEqualTo(ChannelState.CONNECTING)
        assertThat(BridgeModemCommandChannel.channelState(BridgeHealth(BridgeState.DOWN)))
            .isEqualTo(ChannelState.DISCONNECTED)
    }

    @Test
    fun modemRunStateComesFromTheModemProcessorState() {
        fun up(state: String) = BridgeHealth(BridgeState.UP, sessionId = 1L, status = Health(remoteproc_state = state))

        assertThat(BridgeModemInfo.runState(up("running"))).isEqualTo(ModemRunState.RUNNING)
        assertThat(BridgeModemInfo.runState(up("crashed"))).isEqualTo(ModemRunState.CRASHED)
        assertThat(BridgeModemInfo.runState(up(""))).isEqualTo(ModemRunState.UNKNOWN)
        assertThat(BridgeModemInfo.runState(BridgeHealth(BridgeState.DOWN))).isEqualTo(ModemRunState.UNKNOWN)
    }

    @Test
    fun versionDirectoryIsTheFifthField() {
        assertThat(BridgeModemInfo.versionDirectory("Jan 1 2026\n10:00\nJan 1 2026\n10:00\nMPSS.TEST.1\n"))
            .isEqualTo("MPSS.TEST.1")
        assertThat(BridgeModemInfo.versionDirectory("short")).isNull()
    }

    @Test
    fun recordStoreWritesAndReadsBack() = runTest {
        val folder = Files.createTempDirectory("probe").toFile()
        try {
            val store = FileProbeRecordStore(folder.resolve("record.json"))
            assertThat(store.read()).isNull()

            store.write("{\"a\":1}")

            assertThat(store.read()).isEqualTo("{\"a\":1}")
        } finally {
            folder.deleteRecursively()
        }
    }

    @Test
    fun qdbStatusComesFromTheF3MapBuildPrefixes() {
        val map = F3MapMatch(mapId = "mpss-de-7.0", version = 1, buildPrefix = "MPSS.DE.7.0", qdbSha256 = emptySet())
        val other = map.copy(mapId = "mpss-hi-4.0", buildPrefix = "MPSS.HI.4.0")

        assertThat(BridgeModemInfo.qdbStatusOf("MPSS.DE.7.0-02698-PAKALA_GEN_PACK-1", listOf(other, map)))
            .isEqualTo(QdbStatus.MATCHED)
        assertThat(BridgeModemInfo.qdbStatusOf("MPSS.DE.7.0-02698", listOf(other))).isEqualTo(QdbStatus.MISMATCHED)
        assertThat(BridgeModemInfo.qdbStatusOf("", listOf(map))).isEqualTo(QdbStatus.MISSING)
        assertThat(BridgeModemInfo.qdbStatusOf("MPSS.DE.7.0-02698", emptyList())).isEqualTo(QdbStatus.MISSING)
    }
}
