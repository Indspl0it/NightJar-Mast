package dev.nightjar.mast.baseline.place

import com.google.common.truth.Truth.assertThat
import org.junit.Test
import java.time.ZoneId
import java.time.ZoneOffset

class LocalZoneTest {

    @Test
    fun `a valid zone ID replaces the zone once`() {
        val zone = LocalZone(ZoneOffset.UTC)
        assertThat(zone.onZoneChanged("Asia/Kolkata")).isTrue()
        assertThat(zone.zone()).isEqualTo(ZoneId.of("Asia/Kolkata"))
        assertThat(zone.onZoneChanged(" Asia/Kolkata ")).isFalse()
        assertThat(zone.changeCount).isEqualTo(1)
    }

    @Test
    fun `a zone ID that is not valid keeps the current zone and is counted`() {
        val zone = LocalZone(ZoneId.of("Asia/Dubai"))
        assertThat(zone.onZoneChanged("Not/AZone")).isFalse()
        assertThat(zone.onZoneChanged("")).isFalse()
        assertThat(zone.zone()).isEqualTo(ZoneId.of("Asia/Dubai"))
        assertThat(zone.rejectedChanges).isEqualTo(2)
    }
}
