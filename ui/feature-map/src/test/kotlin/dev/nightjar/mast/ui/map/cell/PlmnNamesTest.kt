package dev.nightjar.mast.ui.map.cell

import com.google.common.truth.Truth.assertThat
import org.junit.Test

class PlmnNamesTest {
    private val names = PlmnNames.parse(
        """
        # comment
        404-90,Airtel
        405-840, Jio
        broken line
        ,NoKey
        40-1,Bad
        310-260,T-Mobile
        """.trimIndent(),
    )

    @Test
    fun findsNamesAndTrimsThem() {
        assertThat(names.nameOf("404-90")).isEqualTo("Airtel")
        assertThat(names.nameOf("405-840")).isEqualTo("Jio")
    }

    @Test
    fun unknownOrMissingPlmnHasNoName() {
        assertThat(names.nameOf("999-99")).isNull()
        assertThat(names.nameOf(null)).isNull()
        assertThat(names.nameOf("40-1")).isNull()
    }

    @Test
    fun oneDigitMncMatchesTwoDigitEntry() {
        assertThat(PlmnNames.parse("404-02,Airtel").nameOf("404-2")).isEqualTo("Airtel")
    }

    @Test
    fun firstEntryWinsOnDuplicate() {
        assertThat(PlmnNames.parse("404-02,A\n404-02,B").nameOf("404-02")).isEqualTo("A")
    }
}
