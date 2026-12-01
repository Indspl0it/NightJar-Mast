package dev.nightjar.mast.context.travel

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import dev.nightjar.mast.context.gates.GateKeys
import dev.nightjar.mast.core.api.model.detection.GateId
import org.junit.Test
import java.io.File

class TravelStringsTest {
    private val strings: Map<String, String> by lazy {
        val xml = File("src/main/res/values/strings_travel.xml").readText()
        Regex("<string name=\"([a-z0-9_]+)\">(.*?)</string>").findAll(xml)
            .associate { it.groupValues[1] to it.groupValues[2] }
    }

    @Test
    fun everyTravelKeyHasAString() {
        val keys = listOf(GateId.ARRIVAL, GateId.INFLIGHT_MARITIME)
            .flatMap { listOf(GateKeys.fired(it), GateKeys.notFired(it)) } +
            listOf(
                ArrivalEntry.TITLE_KEY,
                ArrivalEntry.PLACE_FALLBACK_KEY,
                TravelStatus.STATUS_ON_BOARD_KEY,
                TravelStatus.STATUS_ON_BOARD_DETAIL_KEY,
            )
        assertThat(strings.keys).containsAtLeastElementsIn(keys)
    }

    @Test
    fun travelStringsFollowThePlainLanguageLimits() {
        for ((key, text) in strings) {
            assertWithMessage(key).that(text).doesNotContain(";")
            for (sentence in text.split(". ").map { it.trim() }.filter { it.isNotEmpty() }) {
                assertWithMessage(key).that(sentence.split(Regex("\\s+")).size).isAtMost(20)
            }
        }
    }

    @Test
    fun theArrivalTitleTakesThePlace() {
        assertThat(strings[ArrivalEntry.TITLE_KEY]).contains("%1\$s")
    }
}
