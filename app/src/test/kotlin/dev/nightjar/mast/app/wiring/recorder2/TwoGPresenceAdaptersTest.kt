package dev.nightjar.mast.app.wiring.recorder2

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.context.twog.OwnFix
import dev.nightjar.mast.core.api.model.entity.TwoGPresenceRecord
import dev.nightjar.mast.store.api.LocationFixRow
import dev.nightjar.mast.store.api.TwoGPresenceRow
import org.junit.Test

class TwoGPresenceAdaptersTest {

    @Test
    fun presenceRowsAndRecordsMapBothWays() {
        val record = TwoGPresenceRecord(
            plmn = "001-01",
            placeKey = "tdr1y0q",
            daysSeen = 3,
            firstDay = 20_000,
            lastDay = 20_004,
            sibGeranSeen = true,
            lastIncidentMs = 1_700_000_000_000,
        )

        val row = StoreTwoGPresenceRecords.toRow(record)

        assertThat(row).isEqualTo(
            TwoGPresenceRow(
                plmn = "001-01",
                placeKey = "tdr1y0q",
                daysSeen = 3,
                firstDay = 20_000,
                lastDay = 20_004,
                sibGeranSeen = true,
                lastIncidentMs = 1_700_000_000_000,
            ),
        )
        assertThat(StoreTwoGPresenceRecords.toRecord(row)).isEqualTo(record)
    }

    @Test
    fun aNegativeDayCountReadsAsNoDays() {
        val row = TwoGPresenceRow(plmn = "001-01", placeKey = "tdr1y0q", daysSeen = -2)

        assertThat(StoreTwoGPresenceRecords.toRecord(row).daysSeen).isEqualTo(0)
    }

    @Test
    fun aValidFixIsThePosition() {
        val row = LocationFixRow(tsMs = 1_000, lat = 12.5, lon = 77.25, provider = "gps", moving = false)

        assertThat(StoreOwnPositionSource.toFix(row)).isEqualTo(OwnFix(tsMs = 1_000, lat = 12.5, lon = 77.25))
    }

    @Test
    fun aFixOutOfRangeOrNotANumberIsNoPosition() {
        val bad = listOf(
            LocationFixRow(tsMs = 1_000, lat = 91.0, lon = 0.0, provider = "gps", moving = false),
            LocationFixRow(tsMs = 1_000, lat = 0.0, lon = -180.5, provider = "gps", moving = false),
            LocationFixRow(tsMs = 1_000, lat = Double.NaN, lon = 0.0, provider = "gps", moving = false),
            LocationFixRow(tsMs = 1_000, lat = 0.0, lon = Double.POSITIVE_INFINITY, provider = "gps", moving = false),
            LocationFixRow(tsMs = -1, lat = 0.0, lon = 0.0, provider = "gps", moving = false),
        )

        bad.forEach { assertThat(StoreOwnPositionSource.toFix(it)).isNull() }
    }
}
