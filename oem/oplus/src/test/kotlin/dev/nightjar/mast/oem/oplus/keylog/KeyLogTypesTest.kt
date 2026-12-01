package dev.nightjar.mast.oem.oplus.keylog

import com.google.common.truth.Truth.assertThat
import org.junit.Test
import kotlin.test.assertFailsWith

class KeyLogTypesTest {
    @Test
    fun `reads both kinds from the profile item`() {
        val types = KeyLogTypes.fromProfile(mapOf("fake_bs_blocked" to 70L, "frequent_paging" to 141L))

        assertThat(types).isEqualTo(KeyLogTypes(70, 141))
        assertThat(types.kindOf(70)).isEqualTo(KeyLogKind.FAKE_BS_BLOCKED)
        assertThat(types.kindOf(141)).isEqualTo(KeyLogKind.FREQUENT_PAGING)
        assertThat(types.kindOf(71)).isNull()
        assertThat(types.isEmpty).isFalse()
    }

    @Test
    fun `an absent or empty item names no kind`() {
        assertThat(KeyLogTypes.fromProfile(null)).isEqualTo(KeyLogTypes.NONE)
        assertThat(KeyLogTypes.fromProfile(emptyMap())).isEqualTo(KeyLogTypes.NONE)
        assertThat(KeyLogTypes.NONE.isEmpty).isTrue()
        assertThat(KeyLogTypes.NONE.kindOf(0)).isNull()
    }

    @Test
    fun `values outside the signed 32-bit range are ignored`() {
        val types = KeyLogTypes.fromProfile(
            mapOf("fake_bs_blocked" to Int.MAX_VALUE.toLong() + 1, "frequent_paging" to -1L),
        )

        assertThat(types).isEqualTo(KeyLogTypes.NONE)
        assertThat(KeyLogTypes.fromProfile(mapOf("fake_bs_blocked" to Int.MAX_VALUE.toLong())).fakeBsBlocked)
            .isEqualTo(Int.MAX_VALUE)
        assertThat(KeyLogTypes.fromProfile(mapOf("frequent_paging" to 0L)).frequentPaging).isEqualTo(0)
    }

    @Test
    fun `one number for both kinds is ambiguous and names no kind`() {
        assertThat(KeyLogTypes.fromProfile(mapOf("fake_bs_blocked" to 70L, "frequent_paging" to 70L)))
            .isEqualTo(KeyLogTypes.NONE)
    }

    @Test
    fun `other item names are ignored`() {
        val types = KeyLogTypes.fromProfile(mapOf("fake_bs_blocked" to 70L, "unknown_kind" to 5L))

        assertThat(types).isEqualTo(KeyLogTypes(70, null))
        assertThat(types.names(KeyLogKind.FAKE_BS_BLOCKED)).isTrue()
        assertThat(types.names(KeyLogKind.FREQUENT_PAGING)).isFalse()
    }

    @Test
    fun `the constructor rejects negative or duplicate numbers`() {
        assertFailsWith<IllegalArgumentException> { KeyLogTypes(-1, null) }
        assertFailsWith<IllegalArgumentException> { KeyLogTypes(null, -5) }
        assertFailsWith<IllegalArgumentException> { KeyLogTypes(9, 9) }
    }
}
