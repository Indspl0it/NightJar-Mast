package dev.nightjar.mast.ui.map.tower

import com.google.common.truth.Truth.assertThat
import org.junit.Test

class TowerTrustJsonTest {
    @Test
    fun `the user choice is read from the user stage`() {
        assertThat(TowerTrustJson.userChoice("{\"user\":\"trusted\"}")).isEqualTo(UserChoice.TRUSTED)
        assertThat(TowerTrustJson.userChoice("{\"user\":\"untrusted\"}")).isEqualTo(UserChoice.UNTRUSTED)
        assertThat(TowerTrustJson.userChoice("{\"seen\":true}")).isEqualTo(UserChoice.NONE)
        assertThat(TowerTrustJson.userChoice(null)).isEqualTo(UserChoice.NONE)
    }

    @Test
    fun `an untrusted mark is not a trusted choice`() {
        val trust = TowerTrustJson.withUserUntrusted(null)

        assertThat(TowerTrustJson.userUntrusted(trust)).isTrue()
        assertThat(TowerTrustJson.userTrusted(trust)).isFalse()
    }

    @Test
    fun `a new choice replaces the old one and keeps the other stages`() {
        val trusted = TowerTrustJson.withUserTrusted("{\"seen\":true}")

        assertThat(TowerTrustJson.withUserUntrusted(trusted)).isEqualTo("{\"user\":\"untrusted\",\"seen\":true}")
    }

    @Test
    fun `removing the user stage removes either choice and keeps the other stages`() {
        assertThat(TowerTrustJson.withoutUserTrusted("{\"user\":\"untrusted\",\"seen\":true}")).isEqualTo("{\"seen\":true}")
        assertThat(TowerTrustJson.withoutUserTrusted("{\"user\":\"untrusted\"}")).isNull()
    }

    @Test
    fun `the MNC digit stage is set, read and replaced and keeps the other stages`() {
        assertThat(TowerTrustJson.mncDigits(null)).isNull()
        assertThat(TowerTrustJson.mncDigits("{\"user\":\"untrusted\"}")).isNull()

        val once = TowerTrustJson.withMncDigits("{\"user\":\"untrusted\",\"seen\":true}", 3)
        assertThat(once).isEqualTo("{\"mnc_digits\":3,\"user\":\"untrusted\",\"seen\":true}")
        assertThat(TowerTrustJson.mncDigits(once)).isEqualTo(3)
        assertThat(TowerTrustJson.withMncDigits(once, 2)).isEqualTo("{\"mnc_digits\":2,\"user\":\"untrusted\",\"seen\":true}")
        assertThat(TowerTrustJson.withMncDigits(null, 3)).isEqualTo("{\"mnc_digits\":3}")
    }

    @Test
    fun `removing the user stage removes the MNC digit stage with it and keeps the other stages`() {
        assertThat(TowerTrustJson.withoutUserTrusted("{\"mnc_digits\":3,\"user\":\"untrusted\",\"seen\":true}")).isEqualTo("{\"seen\":true}")
        assertThat(TowerTrustJson.withoutUserTrusted("{\"mnc_digits\":3,\"user\":\"untrusted\"}")).isNull()
    }
}
