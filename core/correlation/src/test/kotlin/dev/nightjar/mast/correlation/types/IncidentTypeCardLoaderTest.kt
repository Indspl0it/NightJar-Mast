package dev.nightjar.mast.correlation.types

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.SignalClass
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Test

/** The shipped cards, their strings and the loader checks. */
class IncidentTypeCardLoaderTest {

    private val strings: Map<String, String> by lazy {
        val document = DocumentBuilderFactory.newInstance().newDocumentBuilder()
            .parse(File("src/main/res/values/strings_incident_types.xml"))
        val nodes = document.getElementsByTagName("string")
        (0 until nodes.length).associate { index ->
            val node = nodes.item(index)
            node.attributes.getNamedItem("name").nodeValue to node.textContent
        }
    }

    @Test
    fun all12CardsLoadInTableOrder() {
        assertThat(SHIPPED.errors).isEmpty()
        assertThat(SHIPPED.cards.map { it.id }).containsExactlyElementsIn(IncidentTypeCardLoader.TABLE_ORDER).inOrder()
        assertThat(SHIPPED.cards.last().id).isEqualTo("device-integrity")
    }

    @Test
    fun eachCardHasItsOwnIncidentType() {
        val types = SHIPPED.cards.map { it.incidentType }
        assertThat(types).containsNoDuplicates()
        assertThat(types).doesNotContain(IncidentType.INFO_ONLY)
        assertThat(types).hasSize(11)
    }

    @Test
    fun eachCardFeedsItsOwnTypeAndHasStringsAndAnAction() {
        for (card in SHIPPED.cards) {
            assertThat(card.feeds.map { it.term }).contains(card.incidentType.key)
            assertThat(strings.keys).containsAtLeast(card.titleKey, card.harmlessKey, card.actionKey)
            assertThat(IncidentTypeCardLoader.ACTIONS).contains(card.defaultAction)
        }
    }

    @Test
    fun titlesAreVerbatimAndWithinTheBudget() {
        val expected = mapOf(
            "forced-onto-2g" to "Forced onto 2G",
            "encryption-switched-off" to "Encryption was off",
            "asked-for-sim-id" to "Asked for your SIM ID",
            "untrusted-tower" to "Untrusted cell",
            "locked-out" to "Locked out by the network",
            "network-asked-location" to "Network asked your location",
            "sim-command-alert" to "SIM command alert",
            "call-forwarding-changed" to "Call forwarding changed",
            "modem-crashed" to "Modem crashed",
            "service-dropped" to "Service dropped",
            "device-integrity" to "Device integrity",
        )
        for (card in SHIPPED.cards) {
            val title = strings.getValue(card.titleKey)
            assertThat(title).isEqualTo(expected.getValue(card.id))
            assertThat(title.length).isAtMost(TITLE_BUDGET)
        }
    }

    @Test
    fun theTitleForIncidentsWithoutACardExistsAndFitsTheBudget() {
        val title = strings.getValue("incident_type_other_title")
        assertThat(title.length).isAtMost(TITLE_BUDGET)
    }

    @Test
    fun harmlessTextsAreVerbatim() {
        val expected = mapOf(
            "forced-onto-2g" to "Networks sometimes move phones to 2G for calls in weak coverage.",
            "encryption-switched-off" to "Only emergency calls may run without encryption.",
            "asked-for-sim-id" to "Networks ask for it after a long time offline.",
            "untrusted-tower" to "New cells appear when networks expand.",
            "locked-out" to "A billing or SIM problem can also cause this.",
            "network-asked-location" to "Your carrier may locate you for emergency services.",
            "sim-command-alert" to "Carriers update SIMs over the air occasionally.",
            "call-forwarding-changed" to "Did you change forwarding recently?",
            "modem-crashed" to "Software bugs also crash the modem.",
            "service-dropped" to "Network outages look like this.",
            "device-integrity" to "Updates and some apps change these settings.",
        )
        for (card in SHIPPED.cards) assertThat(strings.getValue(card.harmlessKey)).isEqualTo(expected.getValue(card.id))
    }

    @Test
    fun specialConditionsAreOnTheRightCards() {
        val byId = SHIPPED.cards.associateBy { it.id }
        assertThat(byId.getValue("service-dropped").requires).isEqualTo(CardCondition.DOWNGRADE_STRONG)
        assertThat(byId.getValue("modem-crashed").requires).isEqualTo(CardCondition.REPEAT_SAME_CLUSTER)
        assertThat(SHIPPED.cards.count { it.requires != null }).isEqualTo(2)
        assertThat(byId.getValue("forced-onto-2g").defaultAction).isEqualTo("block_2g")
        assertThat(byId.getValue("service-dropped").hasAction).isFalse()
    }

    @Test
    fun brokenFilesGiveAnErrorAndNoCard() {
        val good = validCard()
        val cases = mapOf(
            "unknown key" to good + "colour: red\n",
            "unknown class" to good.replace("forced_2g: medium", "forced_2g: huge"),
            "corroboration class" to good.replace("forced_2g: medium", "forced_2g: corroboration"),
            "unknown action" to good.replace("default_action: block_2g", "default_action: format_modem"),
            "unknown type" to good.replace("type: forced_2g", "type: forced_3g"),
            "info type" to good.replace("type: forced_2g", "type: info"),
            "unknown condition" to good + "requires: moon_phase\n",
            "missing title" to good.replace("title: incident_type_forced_onto_2g_title\n", ""),
            "tab" to good.replace("  - forced_2g: medium", "\t- forced_2g: medium"),
            "no feeds" to good.substringBefore("feeds:") + "feeds:\n",
            "duplicate feed" to good + "  - forced_2g: medium\n",
            "list under a scalar" to good.replace("block_2g\n", "block_2g\n  - x: strong\n"),
            "bad string key" to good.replace("title: incident_type_forced_onto_2g_title", "title: Forced onto 2G"),
            "too long" to good + "#" + "x".repeat(IncidentTypeCardLoader.MAX_CHARS),
        )
        for ((name, text) in cases) {
            val result = IncidentTypeCardLoader.load(listOf(CardFile("forced-onto-2g.yaml", text)))
            assertWithMessage(name).that(result.cards).isEmpty()
            assertWithMessage(name).that(result.errors).hasSize(1)
        }
    }

    @Test
    fun wrongFileNameOrUnknownIdIsRefused() {
        val wrongName = IncidentTypeCardLoader.load(listOf(CardFile("other.yaml", validCard())))
        assertThat(wrongName.cards).isEmpty()
        val unknownId = IncidentTypeCardLoader.load(
            listOf(CardFile("made-up.yaml", validCard().replace("id: forced-onto-2g", "id: made-up"))),
        )
        assertThat(unknownId.cards).isEmpty()
    }

    @Test
    fun aValidCardParsesWithCommentsAndOneBrokenFileDoesNotStopTheOthers() {
        val result = IncidentTypeCardLoader.load(
            listOf(
                CardFile("forced-onto-2g.yaml", "# heading\n" + validCard() + "  - downgrade: strong # a comment\n"),
                CardFile("modem-crashed.yaml", "id: modem-crashed\n"),
            ),
        )
        val card = result.cards.single()
        assertThat(card.feeds).containsExactly(
            CardFeed("forced_2g", SignalClass.MEDIUM),
            CardFeed("downgrade", SignalClass.STRONG),
        ).inOrder()
        assertThat(result.errors.single().file).isEqualTo("modem-crashed.yaml")
    }

    private fun validCard(): String = """
        id: forced-onto-2g
        type: forced_2g
        title: incident_type_forced_onto_2g_title
        harmless: incident_type_forced_onto_2g_harmless
        action: incident_type_forced_onto_2g_action
        default_action: block_2g
        feeds:
          - forced_2g: medium
    """.trimIndent() + "\n"

    private companion object {
        /** The longest title in the product table has 27 characters. */
        const val TITLE_BUDGET = 28
    }
}
