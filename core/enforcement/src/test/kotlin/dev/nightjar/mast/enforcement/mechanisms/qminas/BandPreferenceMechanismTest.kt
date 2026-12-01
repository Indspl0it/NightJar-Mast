package dev.nightjar.mast.enforcement.mechanisms.qminas

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.action.ApplyResult
import dev.nightjar.mast.core.api.action.RevertResult
import dev.nightjar.mast.dal.api.model.BandPreference
import dev.nightjar.mast.dal.api.model.NetTypeReason
import dev.nightjar.mast.dal.api.model.NetTypeSet
import dev.nightjar.mast.dal.api.model.RadioPowerState
import dev.nightjar.mast.dal.api.model.TransparencyState
import dev.nightjar.mast.dal.api.plugin.CORE_API_LEVEL
import dev.nightjar.mast.dal.api.plugin.ControlResult
import dev.nightjar.mast.dal.api.plugin.PluginMeta
import dev.nightjar.mast.dal.api.plugin.RefuseReason
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.dal.api.plugin.TxnId
import dev.nightjar.mast.dal.api.provider.RadioPolicyProvider
import kotlinx.coroutines.test.runTest
import nightjar.contract.v1.CellKey
import org.junit.Test
import kotlin.time.Duration

class BandPreferenceMechanismTest {
    private val sim = SimSlot(0)
    private val txn = TxnId(3)
    private val noLte3 = BandPreference(lteBands = setOf(1, 5, 40))

    /** A bridge fake of the NAS band preference: only the band calls are used. */
    private class FakeNas : RadioPolicyProvider {
        val bands = mutableMapOf<SimSlot, BandPreference>()
        val sets = mutableListOf<BandPreference>()
        var refuse: ControlResult? = null
        var ignoreSet = false
        var readThrows = false

        override val meta = PluginMeta("fake_nas", 1, CORE_API_LEVEL..CORE_API_LEVEL, emptySet(), emptySet())

        override suspend fun bandPreference(sim: SimSlot): BandPreference {
            if (readThrows) error("qmi timeout")
            return bands[sim] ?: BandPreference.UNRESTRICTED
        }

        override suspend fun setBandPreference(sim: SimSlot, pref: BandPreference, txn: TxnId): ControlResult {
            sets += pref
            refuse?.let { return it }
            if (!ignoreSet) bands[sim] = pref
            return ControlResult.Done(null)
        }

        override suspend fun allowedNetTypes(sim: SimSlot): NetTypeSet = unused()
        override suspend fun setAllowedNetTypes(sim: SimSlot, netTypes: NetTypeSet, reason: NetTypeReason, txn: TxnId) =
            unused<ControlResult>()
        override suspend fun nullCipherAllowed(): Boolean? = unused()
        override suspend fun setNullCipherAllowed(allowed: Boolean, txn: TxnId): ControlResult = unused()
        override suspend fun transparency(): TransparencyState = unused()
        override suspend fun setTransparency(identifierDisclosure: Boolean, securityAlgorithms: Boolean, txn: TxnId) =
            unused<ControlResult>()
        override suspend fun n1Mode(sim: SimSlot): Boolean? = unused()
        override suspend fun setN1Mode(sim: SimSlot, enabled: Boolean, txn: TxnId): ControlResult = unused()
        override suspend fun radioPower(): RadioPowerState = unused()
        override suspend fun setAirplaneMode(on: Boolean, txn: TxnId): ControlResult = unused()
        override suspend fun requestReselection(sim: SimSlot, txn: TxnId): ControlResult = unused()
        override suspend fun avoidCell(sim: SimSlot, cell: CellKey, duration: Duration, txn: TxnId) =
            unused<ControlResult>()
        override suspend fun clearAvoidCell(sim: SimSlot, cell: CellKey, txn: TxnId): ControlResult = unused()
        override suspend fun restartModem(txn: TxnId): ControlResult = unused()

        private fun <T> unused(): T = throw UnsupportedOperationException("not used by the band adapter")
    }

    private val nas = FakeNas()
    private val mechanism = BandPreferenceMechanism(nas)

    @Test
    fun `apply captures, sets and reads back, and revert restores`() = runTest {
        val prev = mechanism.capture(sim)!!
        assertThat(prev).isEqualTo(BandPreference.UNRESTRICTED)

        assertThat(mechanism.apply(sim, prev, noLte3, txn)).isEqualTo(ApplyResult.Applied(null))
        assertThat(nas.bands[sim]).isEqualTo(noLte3)

        assertThat(mechanism.revert(sim, prev, noLte3, txn)).isEqualTo(RevertResult.Reverted(null))
        assertThat(nas.bands[sim]).isEqualTo(BandPreference.UNRESTRICTED)
    }

    @Test
    fun `apply refuses when the preference changed since the capture`() = runTest {
        val prev = mechanism.capture(sim)!!
        nas.bands[sim] = BandPreference(nrBands = setOf(78))

        val result = mechanism.apply(sim, prev, noLte3, txn)
        assertThat((result as ApplyResult.Refused).reason).isEqualTo(RefuseReason.PREV_MISMATCH)
        assertThat(nas.sets).isEmpty()
    }

    @Test
    fun `a set that does not hold is uncertain`() = runTest {
        nas.ignoreSet = true

        assertThat(mechanism.apply(sim, BandPreference.UNRESTRICTED, noLte3, txn))
            .isEqualTo(ApplyResult.Uncertain(BandPreferenceMechanism.READ_BACK_MISMATCH))
    }

    @Test
    fun `revert does nothing when the kept value is back and refuses after a foreign change`() = runTest {
        assertThat(mechanism.revert(sim, BandPreference.UNRESTRICTED, noLte3, txn))
            .isInstanceOf(RevertResult.NothingToRevert::class.java)

        nas.bands[sim] = BandPreference(gsmBands = setOf(900))
        assertThat((mechanism.revert(sim, BandPreference.UNRESTRICTED, noLte3, txn) as RevertResult.Refused).reason)
            .isEqualTo(RefuseReason.PREV_MISMATCH)
    }

    @Test
    fun `a provider refusal passes through and a read failure fails`() = runTest {
        nas.refuse = ControlResult.Refused(RefuseReason.RATE_LIMITED, "limited")
        assertThat(mechanism.apply(sim, BandPreference.UNRESTRICTED, noLte3, txn))
            .isEqualTo(ApplyResult.Refused(RefuseReason.RATE_LIMITED, "limited"))

        nas.readThrows = true
        assertThat(mechanism.capture(sim)).isNull()
        assertThat(mechanism.apply(sim, BandPreference.UNRESTRICTED, noLte3, txn))
            .isInstanceOf(ApplyResult.Failed::class.java)
    }

    @Test
    fun `no provider is unsupported`() = runTest {
        val none = BandPreferenceMechanism(null)

        assertThat(none.capture(sim)).isNull()
        assertThat(none.apply(sim, BandPreference.UNRESTRICTED, noLte3, txn)).isEqualTo(ApplyResult.Unsupported)
    }
}
