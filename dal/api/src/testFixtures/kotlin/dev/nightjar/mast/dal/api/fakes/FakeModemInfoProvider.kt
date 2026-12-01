package dev.nightjar.mast.dal.api.fakes

import dev.nightjar.mast.dal.api.model.ModemRunState
import dev.nightjar.mast.dal.api.model.QdbStatus
import dev.nightjar.mast.dal.api.plugin.PluginMeta
import dev.nightjar.mast.dal.api.provider.ModemInfoProvider
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import nightjar.contract.v1.ModemBuildInfo

/**
 * An in-memory [ModemInfoProvider].
 *
 * An injected fault on a read throws [FakeFaultException], because no read of this interface has a
 * "cannot tell" value.
 */
public class FakeModemInfoProvider(
    buildInfo: ModemBuildInfo = ModemBuildInfo(ext_build_id = "TEST.BUILD.1", baseband_version = "TEST-1.0"),
    qdbStatus: QdbStatus = QdbStatus.MATCHED,
    initialState: ModemRunState = ModemRunState.RUNNING,
    override val meta: PluginMeta = fakeMeta("fake_modem_info"),
) : ModemInfoProvider {
    private val mutableState = MutableStateFlow(initialState)

    /** The calls on this fake. */
    public val callLog: FakeCallLog = FakeCallLog()

    /** The injected faults, keyed by method name. */
    public val faults: FakeFaults = FakeFaults(METHODS)

    /** The value that [buildInfo] returns. */
    @Volatile public var build: ModemBuildInfo = buildInfo

    /** The value that [qdbStatus] returns. */
    @Volatile public var qdb: QdbStatus = qdbStatus

    override val modemState: StateFlow<ModemRunState> = mutableState.asStateFlow()

    /** Sets the run state. */
    public fun setState(state: ModemRunState) {
        mutableState.value = state
    }

    /** Sets the run state to [ModemRunState.CRASHED]. */
    public fun crash() {
        mutableState.value = ModemRunState.CRASHED
    }

    override suspend fun buildInfo(): ModemBuildInfo {
        callLog.record("buildInfo")
        throwFault("buildInfo")
        return build
    }

    override suspend fun qdbStatus(): QdbStatus {
        callLog.record("qdbStatus")
        throwFault("qdbStatus")
        return qdb
    }

    private suspend fun throwFault(method: String) {
        val fault = faults.take(method) ?: return
        if (fault == FakeFault.Hang) awaitCancellation()
        throw FakeFaultException(fault, method)
    }

    public companion object {
        /** The method names that accept faults. */
        public val METHODS: Set<String> = setOf("buildInfo", "qdbStatus")
    }
}
