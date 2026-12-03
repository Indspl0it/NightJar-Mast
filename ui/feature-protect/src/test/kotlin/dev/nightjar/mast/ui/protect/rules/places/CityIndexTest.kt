package dev.nightjar.mast.ui.protect.rules.places

import com.google.common.truth.Truth.assertThat
import org.junit.Test

class CityIndexTest {
    private val text = listOf(
        "# comment line",
        "Hyderabad\t\t\tTelangana\tIndia\t17.384\t78.456\t6993262",
        "Hyderabad\t\t\tSindh\tPakistan\t25.397\t68.377\t1921275",
        "Pune\t\tPoona\tMaharashtra\tIndia\t18.520\t73.855\t3124458",
        "Bengaluru\t\tBangalore\tKarnataka\tIndia\t12.972\t77.594\t8495492",
        "Zürich\tZurich\t\tZurich\tSwitzerland\t47.376\t8.548\t341730",
        "New Delhi\t\t\tDelhi\tIndia\t28.601\t77.20\t249998",
        "Delhi\t\tNew Delhi\tDelhi\tIndia\t28.652\t77.231\t11034555",
        "Broken line without columns",
        "Nowhere\t\t\tX\tY\tnot-a-number\t1.0\t5",
        "Offmap\t\t\tX\tY\t95.0\t1.0\t5",
        "\t\t\tX\tY\t1.0\t1.0\t5",
    ).joinToString("\n")

    private val index = CityIndex.parse(text)

    @Test
    fun skipsCommentsAndBrokenLines() {
        assertThat(index.size).isEqualTo(7)
    }

    @Test
    fun prefixSearchRanksByPopulation() {
        val hits = index.search("Hyd")
        assertThat(hits.map { it.country }).containsExactly("India", "Pakistan").inOrder()
        assertThat(hits.first().region).isEqualTo("Telangana")
        assertThat(hits.first().population).isEqualTo(6_993_262L)
    }

    @Test
    fun searchByOtherNameAndAccents() {
        assertThat(index.search("bangalore").map { it.name }).containsExactly("Bengaluru")
        assertThat(index.search("poona").map { it.name }).containsExactly("Pune")
        assertThat(index.search("zur").map { it.name }).containsExactly("Zürich")
        assertThat(index.search("ZÜRICH").map { it.name }).containsExactly("Zürich")
    }

    @Test
    fun exactNameComesBeforePrefix() {
        // "delhi" is the exact name of Delhi and the second word of "New Delhi".
        assertThat(index.search("delhi").map { it.name }).containsExactly("Delhi", "New Delhi").inOrder()
    }

    @Test
    fun shortOrEmptyQueryGivesNothing() {
        assertThat(index.search("")).isEmpty()
        assertThat(index.search("h")).isEmpty()
        assertThat(index.search("  ")).isEmpty()
        assertThat(index.search("Hyd", limit = 0)).isEmpty()
    }

    @Test
    fun limitIsKept() {
        assertThat(index.search("hy", limit = 1)).hasSize(1)
    }

    @Test
    fun noMatchGivesNothing() {
        assertThat(index.search("Atlantis")).isEmpty()
    }

    @Test
    fun defaultRadiusFollowsPopulation() {
        assertThat(CityAreas.defaultRadiusM(3_124_458L)).isEqualTo(15_000)
        assertThat(CityAreas.defaultRadiusM(3_000_000L)).isEqualTo(15_000)
        assertThat(CityAreas.defaultRadiusM(2_999_999L)).isEqualTo(10_000)
        assertThat(CityAreas.defaultRadiusM(1_000_000L)).isEqualTo(10_000)
        assertThat(CityAreas.defaultRadiusM(999_999L)).isEqualTo(5_000)
        assertThat(CityAreas.defaultRadiusM(0L)).isEqualTo(5_000)
    }

    @Test
    fun choicesStartAtTheDefaultAndGrow() {
        assertThat(CityAreas.choicesM(6_993_262L)).containsExactly(15_000, 25_000, 50_000).inOrder()
        assertThat(CityAreas.choicesM(1_500_000L)).containsExactly(10_000, 15_000, 25_000).inOrder()
        assertThat(CityAreas.choicesM(20_000L)).containsExactly(5_000, 10_000, 15_000).inOrder()
    }
}
