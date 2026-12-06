package dev.nightjar.mast.core.api.model

import com.google.common.truth.Truth.assertThat
import org.junit.Test

class AreaKeyTest {

    @Test
    fun gpsAreaIsTheFiveCharacterGeohash() {
        // Two well known geohash test positions.
        assertThat(AreaKey.gps(42.605, -5.603)?.text).isEqualTo("gps:ezs42")
        assertThat(AreaKey.gps(57.64911, 10.40744)?.text).isEqualTo("gps:u4pru")
        assertThat(AreaKey.gps(42.605, -5.603)?.kind).isEqualTo(AreaKey.Kind.GPS)
    }

    @Test
    fun twoPositionsInTheSameCellGiveOneKey() {
        val a = AreaKey.gps(42.6050, -5.6030)
        val b = AreaKey.gps(42.6051, -5.6031)
        assertThat(a).isEqualTo(b)
        assertThat(a.hashCode()).isEqualTo(b.hashCode())
    }

    @Test
    fun aFarPositionGivesAnotherKey() {
        assertThat(AreaKey.gps(42.605, -5.603)).isNotEqualTo(AreaKey.gps(57.64911, 10.40744))
    }

    @Test
    fun gpsAreaHandlesTheEdgesOfTheGrid() {
        assertThat(AreaKey.gps(90.0, 180.0)).isNotNull()
        assertThat(AreaKey.gps(-90.0, -180.0)).isNotNull()
        assertThat(AreaKey.gps(0.0, 0.0)?.text).hasLength("gps:".length + AreaKey.GPS_PRECISION)
    }

    @Test
    fun gpsAreaRejectsAPositionThatIsNotValid() {
        assertThat(AreaKey.gps(Double.NaN, 0.0)).isNull()
        assertThat(AreaKey.gps(0.0, Double.POSITIVE_INFINITY)).isNull()
        assertThat(AreaKey.gps(90.0001, 0.0)).isNull()
        assertThat(AreaKey.gps(0.0, -180.0001)).isNull()
    }

    @Test
    fun towerAreaIsTheNetworkAndTheTrackingArea() {
        val key = AreaKey.tower("001-01", 4660L)
        assertThat(key?.text).isEqualTo("tower:001-01:4660")
        assertThat(key?.kind).isEqualTo(AreaKey.Kind.TOWER)
    }

    @Test
    fun towerAreaKeepsTheMncDigitCount() {
        assertThat(AreaKey.tower("001-01", 7L)).isNotEqualTo(AreaKey.tower("001-001", 7L))
    }

    @Test
    fun towerAreaRejectsAnUnknownOrReservedTrackingArea() {
        assertThat(AreaKey.tower("001-01", -1L)).isNull()
        assertThat(AreaKey.tower("001-01", 0L)).isNull()
        assertThat(AreaKey.tower("001-01", 0xFFFEL)).isNull()
        assertThat(AreaKey.tower("001-01", 0xFFFFL)).isNull()
        assertThat(AreaKey.tower("001-01", 0xFFFFFFL)).isNull()
        assertThat(AreaKey.tower("001-01", Int.MAX_VALUE.toLong())).isNull()
        assertThat(AreaKey.tower("001-01", 0x1000000L)).isNull()
        assertThat(AreaKey.tower("001-01", 1L)).isNotNull()
        assertThat(AreaKey.tower("001-01", 0xFFFFFDL)).isNotNull()
    }

    @Test
    fun towerAreaRejectsABadNetwork() {
        assertThat(AreaKey.tower("", 5L)).isNull()
        assertThat(AreaKey.tower("1-1", 5L)).isNull()
        assertThat(AreaKey.tower("001-1", 5L)).isNull()
        assertThat(AreaKey.tower("001-0001", 5L)).isNull()
        assertThat(AreaKey.tower("001_01", 5L)).isNull()
        assertThat(AreaKey.tower("00a-01", 5L)).isNull()
    }

    @Test
    fun resolvePrefersGpsOverTower() {
        val key = AreaKey.resolve(42.605, -5.603, "001-01", 100L)
        assertThat(key?.kind).isEqualTo(AreaKey.Kind.GPS)
    }

    @Test
    fun resolveFallsBackToTowerWhenThereIsNoPosition() {
        assertThat(AreaKey.resolve(null, null, "001-01", 100L)?.text).isEqualTo("tower:001-01:100")
        assertThat(AreaKey.resolve(42.605, null, "001-01", 100L)?.kind).isEqualTo(AreaKey.Kind.TOWER)
        assertThat(AreaKey.resolve(null, -5.603, "001-01", 100L)?.kind).isEqualTo(AreaKey.Kind.TOWER)
    }

    @Test
    fun resolveTreatsAnInvalidPositionAsNoPosition() {
        assertThat(AreaKey.resolve(Double.NaN, 1.0, "001-01", 100L)?.kind).isEqualTo(AreaKey.Kind.TOWER)
    }

    @Test
    fun resolveGivesNullWhenNothingIsKnown() {
        assertThat(AreaKey.resolve(null, null, null, null)).isNull()
        assertThat(AreaKey.resolve(null, null, "001-01", null)).isNull()
        assertThat(AreaKey.resolve(null, null, null, 100L)).isNull()
        assertThat(AreaKey.resolve(null, null, "001-01", 0L)).isNull()
    }

    @Test
    fun parseReadsTheTextFormBack() {
        val gps = AreaKey.gps(42.605, -5.603)
        val tower = AreaKey.tower("001-001", 12L)
        assertThat(AreaKey.parse(gps!!.text)).isEqualTo(gps)
        assertThat(AreaKey.parse(tower!!.text)).isEqualTo(tower)
        assertThat(AreaKey.parse(gps.text)?.kind).isEqualTo(AreaKey.Kind.GPS)
        assertThat(AreaKey.parse(tower.text)?.kind).isEqualTo(AreaKey.Kind.TOWER)
    }

    @Test
    fun parseRejectsTextThatThisClassDoesNotWrite() {
        assertThat(AreaKey.parse("")).isNull()
        assertThat(AreaKey.parse("gps:")).isNull()
        assertThat(AreaKey.parse("gps:ezs4")).isNull()
        assertThat(AreaKey.parse("gps:ezs422")).isNull()
        // "a" is not in the geohash alphabet.
        assertThat(AreaKey.parse("gps:ezs4a")).isNull()
        assertThat(AreaKey.parse("gps:EZS42")).isNull()
        assertThat(AreaKey.parse("tower:001-01")).isNull()
        assertThat(AreaKey.parse("tower:001-01:")).isNull()
        assertThat(AreaKey.parse("tower:001-01:0")).isNull()
        assertThat(AreaKey.parse("tower:001-01:007")).isNull()
        assertThat(AreaKey.parse("tower:001-01:-5")).isNull()
        assertThat(AreaKey.parse("tower:001-01:5:6")).isNull()
        assertThat(AreaKey.parse("tower:001-01:99999999999999")).isNull()
        assertThat(AreaKey.parse("cell:001-01:5")).isNull()
        assertThat(AreaKey.parse("tower:" + "9".repeat(AreaKey.MAX_TEXT_LENGTH))).isNull()
    }

    @Test
    fun theTextFormFitsTheMaximumLength() {
        assertThat(AreaKey.tower("001-001", 0xFFFFFDL)!!.text.length).isAtMost(AreaKey.MAX_TEXT_LENGTH)
        assertThat(AreaKey.gps(1.0, 1.0)!!.text.length).isAtMost(AreaKey.MAX_TEXT_LENGTH)
    }

    @Test
    fun gpsAndTowerKeysNeverCompareEqual() {
        assertThat(AreaKey.gps(42.605, -5.603)).isNotEqualTo(AreaKey.tower("001-01", 100L))
    }
}
