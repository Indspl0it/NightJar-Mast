package dev.nightjar.mast.app.wiring.readmodels

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.research.nv.NvEncoding
import dev.nightjar.mast.research.nv.NvPolicy
import org.junit.Test

class DeviceProfileNvRulesTest {
    @Test
    fun encodingTokensReadByTheirFirstWord() {
        assertThat(DeviceProfileNvRules.encodingOf("u8_bool")).isEqualTo(NvEncoding.U8)
        assertThat(DeviceProfileNvRules.encodingOf("U32")).isEqualTo(NvEncoding.U32)
        assertThat(DeviceProfileNvRules.encodingOf("ascii")).isEqualTo(NvEncoding.ASCII)
        assertThat(DeviceProfileNvRules.encodingOf("float")).isNull()
    }

    @Test
    fun anUnknownPhoneHasNoRules() {
        val policy = DeviceProfileNvRules { null }.policy("/nv/item_files/modem/x")
        assertThat(policy).isEqualTo(NvPolicy(allowListed = false, encoding = null, label = null))
    }
}
