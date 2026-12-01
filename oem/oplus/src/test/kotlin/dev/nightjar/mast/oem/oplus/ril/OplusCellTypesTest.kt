package dev.nightjar.mast.oem.oplus.ril

import com.google.common.truth.Truth.assertThat
import nightjar.contract.v1.NetType
import org.junit.Test

class OplusCellTypesTest {
    @Test
    fun `a 5G cell is NR and every other cell is LTE`() {
        assertThat(OplusCellTypes.netTypeOf("nr")).isEqualTo(NetType.NET_TYPE_NR_SA)
        assertThat(OplusCellTypes.netTypeOf("lte")).isEqualTo(NetType.NET_TYPE_LTE)
        assertThat(OplusCellTypes.netTypeOf("")).isEqualTo(NetType.NET_TYPE_LTE)
    }
}
