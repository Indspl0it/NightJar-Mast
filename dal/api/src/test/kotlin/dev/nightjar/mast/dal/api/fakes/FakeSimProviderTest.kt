package dev.nightjar.mast.dal.api.fakes

import app.cash.turbine.test
import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.dal.api.model.EfReadResult
import dev.nightjar.mast.dal.api.model.ElementaryFile
import dev.nightjar.mast.dal.api.model.EsimProfile
import dev.nightjar.mast.dal.api.model.Plmn
import dev.nightjar.mast.dal.api.model.SimInfo
import dev.nightjar.mast.dal.api.plugin.SimSlot
import kotlinx.coroutines.test.runTest
import nightjar.contract.v1.CarrierPrivilegeObserved
import nightjar.contract.v1.IdHash
import nightjar.contract.v1.SuciProvisioning
import org.junit.Test
import kotlin.test.assertFailsWith

class FakeSimProviderTest {
    private val sim0 = SimSlot(0)
    private val sim1 = SimSlot(1)
    private val present = SimInfo(sim0, present = true, iccidHash = null, imsiHash = null, esim = false)
    private val empty = SimInfo(sim1, present = false, iccidHash = null, imsiHash = null, esim = false)

    // Synthetic test network only.
    private val testPlmn = Plmn("001", "01")

    @Test
    fun readsReturnTheConfiguredValuesForAPresentSim() = runTest {
        val sims = FakeSimProvider(listOf(present, empty))
        val suci = SuciProvisioning(scheme_id = 1, hn_key_present = true)
        val privilege = CarrierPrivilegeObserved(package_ = "org.example.carrier")
        sims.setEf(sim0, ElementaryFile.FPLMN, EfReadResult.Present(byteArrayOf(1, 2)))
        sims.setEf(sim0, ElementaryFile.LOCI, EfReadResult.AccessDenied)
        sims.setHomePlmn(sim0, testPlmn)
        sims.setSuciProvisioning(sim0, suci)
        sims.setCarrierPrivilegedPackages(sim0, listOf(privilege))

        assertThat(sims.readEf(sim0, ElementaryFile.FPLMN)).isEqualTo(EfReadResult.Present(byteArrayOf(1, 2)))
        assertThat(sims.readEf(sim0, ElementaryFile.LOCI)).isEqualTo(EfReadResult.AccessDenied)
        assertThat(sims.readEf(sim0, ElementaryFile.UST)).isEqualTo(EfReadResult.NotFound)
        assertThat(sims.homePlmn(sim0)).isEqualTo(testPlmn)
        assertThat(sims.suciProvisioning(sim0)).isEqualTo(suci)
        assertThat(sims.carrierPrivilegedPackages(sim0)).containsExactly(privilege)
    }

    @Test
    fun absentOrUnknownSlotGivesNoSimValues() = runTest {
        val sims = FakeSimProvider(listOf(present, empty))
        sims.setHomePlmn(sim1, testPlmn)
        assertThat(sims.readEf(sim1, ElementaryFile.AD)).isInstanceOf(EfReadResult.Error::class.java)
        assertThat(sims.homePlmn(sim1)).isNull()
        assertThat(sims.suciProvisioning(SimSlot(5))).isNull()
        assertThat(sims.carrierPrivilegedPackages(sim1)).isEmpty()
    }

    @Test
    fun deviceSlotIsAProgrammingError() = runTest {
        val sims = FakeSimProvider(listOf(present))
        assertFailsWith<IllegalArgumentException> { sims.readEf(SimSlot.DEVICE, ElementaryFile.AD) }
        assertFailsWith<IllegalArgumentException> { sims.homePlmn(SimSlot.DEVICE) }
        assertFailsWith<IllegalArgumentException> { sims.setHomePlmn(SimSlot.DEVICE, testPlmn) }
    }

    @Test
    fun slotListRejectsDuplicatesAndTheDeviceSlot() {
        assertFailsWith<IllegalArgumentException> { FakeSimProvider(listOf(present, present)) }
        assertFailsWith<IllegalArgumentException> { FakeSimProvider(listOf(present.copy(slot = SimSlot.DEVICE))) }
        assertFailsWith<IllegalArgumentException> { FakeSimProvider().setSlots(listOf(empty, empty)) }
    }

    @Test
    fun slotChangesReachTheFlow() = runTest {
        val sims = FakeSimProvider(listOf(present))
        sims.slots.test {
            assertThat(awaitItem()).containsExactly(present)
            sims.setSlots(listOf(present.copy(present = false)))
            assertThat(awaitItem().single().present).isFalse()
            cancelAndIgnoreRemainingEvents()
        }
        assertThat(sims.readEf(sim0, ElementaryFile.AD)).isInstanceOf(EfReadResult.Error::class.java)
    }

    @Test
    fun injectedFaultsMapToTheResultTypes() = runTest {
        val sims = FakeSimProvider(listOf(present))
        sims.setHomePlmn(sim0, testPlmn)
        sims.faults.failNext("readEf", FakeFault.Unsupported)
        sims.faults.failNext("readEf", FakeFault.Timeout)
        sims.faults.failNext("homePlmn", FakeFault.Unavailable)
        sims.faults.failNext("suciProvisioning", FakeFault.Timeout)
        sims.faults.failNext("esimProfiles", FakeFault.Unavailable)
        sims.faults.failNext("carrierPrivilegedPackages", FakeFault.Failed())

        assertThat(sims.readEf(sim0, ElementaryFile.AD)).isEqualTo(EfReadResult.Unsupported)
        assertThat(sims.readEf(sim0, ElementaryFile.AD)).isEqualTo(EfReadResult.Error("timeout"))
        assertThat(sims.homePlmn(sim0)).isNull()
        assertThat(sims.suciProvisioning(sim0)).isNull()
        assertFailsWith<FakeFaultException> { sims.esimProfiles() }
        assertFailsWith<FakeFaultException> { sims.carrierPrivilegedPackages(sim0) }
        assertThat(sims.homePlmn(sim0)).isEqualTo(testPlmn)
    }

    @Test
    fun esimProfilesAreReturnedAndSettersRemoveValues() = runTest {
        val sims = FakeSimProvider(listOf(present))
        assertThat(sims.esimProfiles()).isEmpty()
        sims.setHomePlmn(sim0, testPlmn)
        sims.setHomePlmn(sim0, null)
        assertThat(sims.homePlmn(sim0)).isNull()
        sims.setSuciProvisioning(sim0, SuciProvisioning(scheme_id = 0))
        sims.setSuciProvisioning(sim0, null)
        assertThat(sims.suciProvisioning(sim0)).isNull()
        assertThat(sims.callLog.methods()).containsExactly("esimProfiles", "homePlmn", "suciProvisioning").inOrder()
    }

    @Test
    fun esimProfileListIsReturnedInOrder() = runTest {
        val sims = FakeSimProvider()
        val first = esimProfile(enabled = true)
        val second = esimProfile(enabled = false)
        sims.setEsimProfiles(listOf(first, second))
        assertThat(sims.esimProfiles()).containsExactly(first, second).inOrder()
    }

    @Test
    fun efBytesAreCopied() = runTest {
        val sims = FakeSimProvider(listOf(present))
        val bytes = byteArrayOf(1)
        sims.setEf(sim0, ElementaryFile.AD, EfReadResult.Present(bytes))
        bytes[0] = 2
        (sims.readEf(sim0, ElementaryFile.AD) as EfReadResult.Present).bytes[0] = 3
        assertThat(sims.readEf(sim0, ElementaryFile.AD)).isEqualTo(EfReadResult.Present(byteArrayOf(1)))
    }

    private fun esimProfile(enabled: Boolean) = EsimProfile(
        iccidHash = IdHash(),
        providerName = null,
        enabled = enabled,
        profileClass = EsimProfile.ProfileClass.OPERATIONAL,
    )
}
