package dev.nightjar.mast.app.wiring.health

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeHealth
import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeState
import dev.nightjar.mast.dal.api.model.QdbStatus
import dev.nightjar.mast.dal.api.plugin.PluginMeta
import dev.nightjar.mast.ui.health.state.modemdown.ModemTableState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import nightjar.contract.v1.ModemBuildInfo
import org.junit.Test

class QdbModemTableSourceTest {

    @Test
    fun `each status maps to a banner state`() {
        assertThat(QdbModemTableSource.stateOf(QdbStatus.MATCHED)).isEqualTo(ModemTableState.MATCHED)
        assertThat(QdbModemTableSource.stateOf(QdbStatus.MISMATCHED)).isEqualTo(ModemTableState.MISMATCHED)
        assertThat(QdbModemTableSource.stateOf(QdbStatus.EXTRACTABLE)).isEqualTo(ModemTableState.MISMATCHED)
        assertThat(QdbModemTableSource.stateOf(QdbStatus.MISSING)).isEqualTo(ModemTableState.UNKNOWN)
    }

    @Test
    fun `a bridge that is not up gives an unknown state`() = runTest {
        val health = MutableStateFlow(BridgeHealth(BridgeState.DOWN))
        val source = QdbModemTableSource(modemInfo = failingModemInfo(), health = health)
        assertThat(source.table.first()).isEqualTo(ModemTableState.UNKNOWN)
    }

    @Test
    fun `a read error gives an unknown state`() = runTest {
        val health = MutableStateFlow(BridgeHealth(BridgeState.UP, sessionId = 1L))
        val source = QdbModemTableSource(modemInfo = failingModemInfo(), health = health)
        assertThat(source.table.first()).isEqualTo(ModemTableState.UNKNOWN)
    }

    private fun failingModemInfo() = object : dev.nightjar.mast.dal.api.provider.ModemInfoProvider {
        override val meta: PluginMeta = PluginMeta("test_modem_info", 1, 1..1, emptySet(), emptySet())
        override suspend fun buildInfo(): ModemBuildInfo = error("no modem")
        override val modemState: kotlinx.coroutines.flow.StateFlow<dev.nightjar.mast.dal.api.model.ModemRunState> =
            MutableStateFlow(dev.nightjar.mast.dal.api.model.ModemRunState.entries.first())
        override suspend fun qdbStatus(): QdbStatus = error("no modem")
    }
}
