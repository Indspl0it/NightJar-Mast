package dev.nightjar.mast.dal.api.fakes

import app.cash.turbine.test
import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.dal.api.model.ModemRunState
import dev.nightjar.mast.dal.api.model.QdbStatus
import kotlinx.coroutines.test.runTest
import nightjar.contract.v1.ModemBuildInfo
import org.junit.Test
import kotlin.test.assertFailsWith

class FakeModemInfoProviderTest {
    @Test
    fun returnsConfiguredBuildAndQdbStatus() = runTest {
        val build = ModemBuildInfo(ext_build_id = "TEST.BUILD.2", baseband_version = "TEST-2.0", qdb_matched = false)
        val info = FakeModemInfoProvider(buildInfo = build, qdbStatus = QdbStatus.EXTRACTABLE)
        assertThat(info.buildInfo()).isEqualTo(build)
        assertThat(info.qdbStatus()).isEqualTo(QdbStatus.EXTRACTABLE)
        info.qdb = QdbStatus.MATCHED
        assertThat(info.qdbStatus()).isEqualTo(QdbStatus.MATCHED)
        assertThat(info.callLog.methods()).containsExactly("buildInfo", "qdbStatus", "qdbStatus").inOrder()
    }

    @Test
    fun crashSetsTheRunStateAndTheFlowReportsIt() = runTest {
        val info = FakeModemInfoProvider()
        info.modemState.test {
            assertThat(awaitItem()).isEqualTo(ModemRunState.RUNNING)
            info.crash()
            assertThat(awaitItem()).isEqualTo(ModemRunState.CRASHED)
            info.setState(ModemRunState.RUNNING)
            assertThat(awaitItem()).isEqualTo(ModemRunState.RUNNING)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun injectedFaultsThrow() = runTest {
        val info = FakeModemInfoProvider()
        info.faults.failNext("buildInfo", FakeFault.Timeout)
        info.faults.failNext("qdbStatus", FakeFault.Unavailable)
        assertThat(assertFailsWith<FakeFaultException> { info.buildInfo() }.fault).isEqualTo(FakeFault.Timeout)
        assertFailsWith<FakeFaultException> { info.qdbStatus() }
        assertThat(info.qdbStatus()).isEqualTo(QdbStatus.MATCHED)
    }
}
