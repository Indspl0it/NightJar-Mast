package dev.nightjar.mast.enforcement.mechanisms.selection

/**
 * The band of a channel number, from the 3GPP channel raster. The tables are standard data, the
 * same on every phone and chipset.
 *
 * - LTE: each band has its own EARFCN range (TS 36.101 table 5.7.3-1, downlink), so a channel
 *   belongs to one band.
 * - NR: the NR-ARFCN gives a frequency by the global raster (TS 38.104 table 5.4.2.1-1), and the
 *   bands that hold the frequency are the bands of the channel. Some NR bands overlap (n77 holds
 *   n78, n1 holds n65 and n66 in part), so a channel can have more than one band.
 */
object ChannelBands {
    /** The LTE bands: band number, first and last downlink EARFCN. */
    private val LTE: List<Triple<Int, Int, Int>> = listOf(
        Triple(1, 0, 599), Triple(2, 600, 1199), Triple(3, 1200, 1949), Triple(4, 1950, 2399),
        Triple(5, 2400, 2649), Triple(6, 2650, 2749), Triple(7, 2750, 3449), Triple(8, 3450, 3799),
        Triple(9, 3800, 4149), Triple(10, 4150, 4749), Triple(11, 4750, 4949), Triple(12, 5010, 5179),
        Triple(13, 5180, 5279), Triple(14, 5280, 5379), Triple(17, 5730, 5849), Triple(18, 5850, 5999),
        Triple(19, 6000, 6149), Triple(20, 6150, 6449), Triple(21, 6450, 6599), Triple(22, 6600, 7399),
        Triple(23, 7500, 7699), Triple(24, 7700, 8039), Triple(25, 8040, 8689), Triple(26, 8690, 9039),
        Triple(27, 9040, 9209), Triple(28, 9210, 9659), Triple(29, 9660, 9769), Triple(30, 9770, 9869),
        Triple(31, 9870, 9919), Triple(32, 9920, 10359), Triple(33, 36000, 36199), Triple(34, 36200, 36349),
        Triple(35, 36350, 36949), Triple(36, 36950, 37549), Triple(37, 37550, 37749), Triple(38, 37750, 38249),
        Triple(39, 38250, 38649), Triple(40, 38650, 39649), Triple(41, 39650, 41589), Triple(42, 41590, 43589),
        Triple(43, 43590, 45589), Triple(44, 45590, 46589), Triple(45, 46590, 46789), Triple(46, 46790, 54539),
        Triple(47, 54540, 55239), Triple(48, 55240, 56739), Triple(49, 56740, 58239), Triple(50, 58240, 59089),
        Triple(51, 59090, 59139), Triple(52, 59140, 60139), Triple(53, 60140, 60254), Triple(65, 65536, 66435),
        Triple(66, 66436, 67335), Triple(67, 67336, 67535), Triple(68, 67536, 67835), Triple(69, 67836, 68335),
        Triple(70, 68336, 68585), Triple(71, 68586, 68935), Triple(72, 68936, 68985), Triple(73, 68986, 69035),
        Triple(74, 69036, 69465), Triple(75, 69466, 70315), Triple(76, 70316, 70365), Triple(85, 70366, 70545),
        Triple(87, 70546, 70595), Triple(88, 70596, 70645),
    )

    /** The NR bands: band number, first and last downlink frequency in kHz. */
    private val NR: List<Triple<Int, Long, Long>> = listOf(
        Triple(1, 2_110_000L, 2_170_000L), Triple(2, 1_930_000L, 1_990_000L), Triple(3, 1_805_000L, 1_880_000L),
        Triple(5, 869_000L, 894_000L), Triple(7, 2_620_000L, 2_690_000L), Triple(8, 925_000L, 960_000L),
        Triple(12, 729_000L, 746_000L), Triple(13, 746_000L, 756_000L), Triple(14, 758_000L, 768_000L),
        Triple(18, 860_000L, 875_000L), Triple(20, 791_000L, 821_000L), Triple(25, 1_930_000L, 1_995_000L),
        Triple(26, 859_000L, 894_000L), Triple(28, 758_000L, 803_000L), Triple(29, 717_000L, 728_000L),
        Triple(30, 2_350_000L, 2_360_000L), Triple(34, 2_010_000L, 2_025_000L), Triple(38, 2_570_000L, 2_620_000L),
        Triple(39, 1_880_000L, 1_920_000L), Triple(40, 2_300_000L, 2_400_000L), Triple(41, 2_496_000L, 2_690_000L),
        Triple(46, 5_150_000L, 5_925_000L), Triple(48, 3_550_000L, 3_700_000L), Triple(50, 1_432_000L, 1_517_000L),
        Triple(51, 1_427_000L, 1_432_000L), Triple(53, 2_483_500L, 2_495_000L), Triple(65, 2_110_000L, 2_200_000L),
        Triple(66, 2_110_000L, 2_200_000L), Triple(70, 1_995_000L, 2_020_000L), Triple(71, 617_000L, 652_000L),
        Triple(74, 1_475_000L, 1_518_000L), Triple(75, 1_432_000L, 1_517_000L), Triple(76, 1_427_000L, 1_432_000L),
        Triple(77, 3_300_000L, 4_200_000L), Triple(78, 3_300_000L, 3_800_000L), Triple(79, 4_400_000L, 5_000_000L),
        Triple(96, 5_925_000L, 7_125_000L), Triple(102, 5_925_000L, 6_425_000L), Triple(257, 26_500_000L, 29_500_000L),
        Triple(258, 24_250_000L, 27_500_000L), Triple(259, 39_500_000L, 43_500_000L),
        Triple(260, 37_000_000L, 40_000_000L), Triple(261, 27_500_000L, 28_350_000L),
    )

    /** Every LTE band number that the table holds. */
    val LTE_BANDS: Set<Int> = LTE.mapTo(LinkedHashSet()) { it.first }

    /** Every NR band number that the table holds. */
    val NR_BANDS: Set<Int> = NR.mapTo(LinkedHashSet()) { it.first }

    private const val NR_RASTER_1_END: Long = 599_999L
    private const val NR_RASTER_2_START: Long = 600_000L
    private const val NR_RASTER_2_END: Long = 2_016_666L
    private const val NR_RASTER_3_START: Long = 2_016_667L
    private const val NR_RASTER_3_END: Long = 3_279_165L

    /** Kilohertz per step and the offset of the three NR rasters. */
    private const val STEP_1_KHZ: Long = 5L
    private const val STEP_2_KHZ: Long = 15L
    private const val OFFSET_2_KHZ: Long = 3_000_000L
    private const val STEP_3_KHZ: Long = 60L
    private const val OFFSET_3_KHZ: Long = 24_250_080L

    /** The LTE band of the downlink [earfcn], or null when no band holds it. */
    fun lteBandOf(earfcn: Int): Int? = LTE.firstOrNull { earfcn in it.second..it.third }?.first

    /** The downlink frequency of the NR-ARFCN [arfcn] in kHz, or null when it is outside the raster. */
    fun nrFrequencyKhz(arfcn: Int): Long? {
        val n = arfcn.toLong()
        return when (n) {
            in 0L..NR_RASTER_1_END -> n * STEP_1_KHZ
            in NR_RASTER_2_START..NR_RASTER_2_END -> OFFSET_2_KHZ + (n - NR_RASTER_2_START) * STEP_2_KHZ
            in NR_RASTER_3_START..NR_RASTER_3_END -> OFFSET_3_KHZ + (n - NR_RASTER_3_START) * STEP_3_KHZ
            else -> null
        }
    }

    /** The NR bands that hold the NR-ARFCN [arfcn]. Empty when none does. */
    fun nrBandsOf(arfcn: Int): Set<Int> {
        val khz = nrFrequencyKhz(arfcn) ?: return emptySet()
        return NR.filter { khz >= it.second && khz <= it.third }.mapTo(LinkedHashSet()) { it.first }
    }

    /**
     * The bands of the channel [arfcn] of the network type [netType] (`lte` or `nr`). Empty when the
     * channel is in no known band or the network type has no band table.
     */
    fun bandsOf(netType: String, arfcn: Int): Set<Int> = when (netType) {
        "lte" -> lteBandOf(arfcn)?.let { setOf(it) }.orEmpty()
        "nr" -> nrBandsOf(arfcn)
        else -> emptySet()
    }

    /** Every band of the network type [netType], or an empty set when it has no table. */
    fun allBands(netType: String): Set<Int> = when (netType) {
        "lte" -> LTE_BANDS
        "nr" -> NR_BANDS
        else -> emptySet()
    }
}
