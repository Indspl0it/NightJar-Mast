package dev.nightjar.mast.dal.api.provider

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.dal.api.model.BandPreference
import dev.nightjar.mast.dal.api.model.CommandOutcome
import dev.nightjar.mast.dal.api.model.EfReadResult
import dev.nightjar.mast.dal.api.model.ElementaryFile
import dev.nightjar.mast.dal.api.model.ExpectPrev
import dev.nightjar.mast.dal.api.model.MaskSet
import dev.nightjar.mast.dal.api.model.NetTypeSet
import dev.nightjar.mast.dal.api.model.NvAllowListEntry
import dev.nightjar.mast.dal.api.model.NvReadResult
import dev.nightjar.mast.dal.api.model.Plmn
import dev.nightjar.mast.dal.api.model.SuplConfig
import nightjar.contract.v1.NetType
import org.junit.Test
import kotlin.test.assertFailsWith

/** Checks the validation and the byte-content equality of the device layer model types. */
class ModelInvariantsTest {

    @Test
    fun maskSetAcceptsOnlyLowerCaseNames() {
        assertThat(MaskSet("baseline_2").name).isEqualTo("baseline_2")
        assertFailsWith<IllegalArgumentException> { MaskSet("") }
        assertFailsWith<IllegalArgumentException> { MaskSet("Baseline") }
        assertFailsWith<IllegalArgumentException> { MaskSet("base line") }
    }

    @Test
    fun plmnValidatesDigitsAndPrintsTheTextForm() {
        assertThat(Plmn("001", "01").toString()).isEqualTo("001-01")
        assertThat(Plmn("001", "001").toString()).isEqualTo("001-001")
        assertFailsWith<IllegalArgumentException> { Plmn("01", "01") }
        assertFailsWith<IllegalArgumentException> { Plmn("001", "1") }
        assertFailsWith<IllegalArgumentException> { Plmn("001", "0a") }
    }

    @Test
    fun netTypeSetRefusesTheUnknownType() {
        assertFailsWith<IllegalArgumentException> { NetTypeSet(setOf(NetType.NET_TYPE_UNSPECIFIED)) }
    }

    @Test
    fun netTypeSetAddsAndRemovesTypes() {
        val set = NetTypeSet(setOf(NetType.NET_TYPE_GSM, NetType.NET_TYPE_LTE))

        assertThat(NetType.NET_TYPE_GSM in set).isTrue()
        assertThat(NetType.NET_TYPE_GSM in set - NetType.NET_TYPE_GSM).isFalse()
        assertThat(NetType.NET_TYPE_NR_SA in set + NetType.NET_TYPE_NR_SA).isTrue()
    }

    @Test
    fun sha256ExpectationNeedsThirtyTwoBytes() {
        assertFailsWith<IllegalArgumentException> { ExpectPrev.Sha256(ByteArray(31)) }
        assertThat(ExpectPrev.Sha256(ByteArray(32))).isEqualTo(ExpectPrev.Sha256(ByteArray(32)))
    }

    @Test
    fun byteArrayValuesCompareByContent() {
        assertThat(NvReadResult.Present(byteArrayOf(1, 2))).isEqualTo(NvReadResult.Present(byteArrayOf(1, 2)))
        assertThat(NvReadResult.Present(byteArrayOf(1, 2))).isNotEqualTo(NvReadResult.Present(byteArrayOf(2, 1)))
        assertThat(EfReadResult.Present(byteArrayOf(7))).isEqualTo(EfReadResult.Present(byteArrayOf(7)))
        assertThat(ExpectPrev.Value(byteArrayOf(3))).isEqualTo(ExpectPrev.Value(byteArrayOf(3)))
        assertThat(CommandOutcome.Success(byteArrayOf(9))).isEqualTo(CommandOutcome.Success(byteArrayOf(9)))
        assertThat(ModemCommand.ServiceRead(1, 2, byteArrayOf(4)))
            .isEqualTo(ModemCommand.ServiceRead(1, 2, byteArrayOf(4)))
        assertThat(ModemCommand.ServiceRead(1, 2, byteArrayOf(4)).hashCode())
            .isEqualTo(ModemCommand.ServiceRead(1, 2, byteArrayOf(4)).hashCode())
    }

    @Test
    fun suplPortMustBeInRange() {
        assertFailsWith<IllegalArgumentException> { SuplConfig(true, "supl.example.org", 0, SuplConfig.Mode.MS_BASED) }
        assertThat(SuplConfig(true, null, null, SuplConfig.Mode.BOTH).port).isNull()
    }

    @Test
    fun bandPreferenceDefaultIsUnrestricted() {
        assertThat(BandPreference.UNRESTRICTED.isUnrestricted).isTrue()
        assertThat(BandPreference(lteBands = setOf(3)).isUnrestricted).isFalse()
    }

    @Test
    fun fiveGFilesAreBelowTheFiveGDedicatedFile() {
        assertThat(ElementaryFile.SUCI_CALC_INFO.parentDf).isEqualTo(0x5FC0)
        assertThat(ElementaryFile.UST.parentDf).isNull()
    }
}
