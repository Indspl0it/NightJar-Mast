package dev.nightjar.mast.ui.design.test

import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import dev.nightjar.mast.core.api.read.fakes.DesignReadFakes
import dev.nightjar.mast.core.api.read.fakes.DesignSeed
import java.time.Clock
import java.time.Instant
import java.time.ZoneId

/**
 * The state for UI tests: the fixed clock, the screen size and the fake read models that
 * reproduce the content of each screen.
 *
 * The data comes from the `:core:api` design seed, so every screen shows one scenario: the attack on
 * SIM 1 at 14:02 (the new 2G tower), the paging burst on SIM 2 at 11:40, the one-minute modem
 * restart on Friday at 22:15, and 2G blocked at 14:05. The data is synthetic: the test network
 * 001-01, made-up carriers, cells and places. No value comes from a real subscriber or phone.
 */
object DesignFixtures {
    /**
     * The time every UI test runs at: Saturday 21 November 2026, 14:10, the "now" of the
     * frozen design seed ([DesignSeed.NOW_MS], 8 minutes after the attack). The design reference shows 14:09 in the
     * status bar. The fixtures use the seed's 14:10 so that every relative time ("8 min ago") agrees
     * with the seed data. Expect a one-minute difference against the design renders.
     */
    val NOW: Instant = Instant.ofEpochMilli(DesignSeed.NOW_MS)

    /** The device time zone of the design data. */
    val ZONE: ZoneId = DesignSeed.ZONE

    /** A clock that always reads [NOW] in [ZONE]. Pass it to code under test that needs the time. */
    val CLOCK: Clock = Clock.fixed(NOW, ZONE)

    /** [NOW] in epoch milliseconds. Always equal to [DesignSeed.NOW_MS]. */
    val NOW_MILLIS: Long = NOW.toEpochMilli()

    /** The design screen size: 390 x 844 dp. */
    val SCREEN: DpSize = DpSize(390.dp, 844.dp)

    /**
     * Robolectric qualifiers for UI tests: English (United Kingdom, 24-hour time and the design
     * date order), the design screen size and a fixed density. Use them in `@Config(qualifiers = ...)`.
     */
    const val QUALIFIERS: String = "en-rGB-w390dp-h844dp-xxhdpi"

    /** The small phone: 360 x 780 dp, the fold target and the size of the reference images. */
    val SMALL_PHONE: DpSize = DpSize(360.dp, 780.dp)

    /** The tablet or unfolded foldable: 840 x 1200 dp. The navigation bar becomes a rail. */
    val TABLET: DpSize = DpSize(840.dp, 1200.dp)

    /** Qualifiers for a test at [SMALL_PHONE] size. Same locale and density as [QUALIFIERS]. */
    const val SMALL_PHONE_QUALIFIERS: String = "en-rGB-w360dp-h780dp-xxhdpi"

    /** Qualifiers for a test at [TABLET] size. Same locale and density as [QUALIFIERS]. */
    const val TABLET_QUALIFIERS: String = "en-rGB-w840dp-h1200dp-xxhdpi"

    /** Android SDK level of UI tests. Use it in `@Config(sdk = [...])`. */
    const val SDK: Int = 34

    /** A new set of fakes for every read model, seeded with the design data. Tests never share them. */
    fun readFakes(): DesignReadFakes = DesignReadFakes.create()
}

/**
 * The data of the design reference screens, for gallery and screen tests that follow them. Every value is
 * synthetic: the test network `001-01` and made-up cell numbers. The carrier names are the display
 * names the reference screens show. They are not identifiers. No value comes from a real subscriber, phone or place. The read-model seed of `:core:api` carries the same scenario.
 */
object DesignData {
    /** The synthetic test network code the reference screens use for every cell. */
    const val PLMN: String = "001-01"

    /** SIM 1: the carrier name. */
    const val SIM1_CARRIER: String = "Carrier A"

    /** SIM 1: the network type, 5G standalone. */
    const val SIM1_NETWORK: String = "5G SA"

    /** SIM 1: signal strength in dBm on the clear Status screen. */
    const val SIM1_DBM: Int = -92

    /** SIM 1: the cell number on the clear Status screen. */
    const val SIM1_CELL: String = "31205"

    /** SIM 2: the carrier name. */
    const val SIM2_CARRIER: String = "Carrier B"

    /** SIM 2: the network type. */
    const val SIM2_NETWORK: String = "4G"

    /** SIM 2: signal strength in dBm. */
    const val SIM2_DBM: Int = -104

    /** SIM 2: the cell number. */
    const val SIM2_CELL: String = "50112"

    /** The new cell of the attack screens. It is on SIM 1 and not encrypted. */
    const val ATTACK_CELL: String = "50117"

    /** The Status screen shows "checked 14:02". */
    const val CHECKED_AT: String = "14:02"

    /** The fixed dBm scale of the signal bars: weakest value. */
    const val DBM_FLOOR: Int = -140

    /** The fixed dBm scale of the signal bars: strongest value. */
    const val DBM_CEILING: Int = -44
}
