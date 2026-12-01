package dev.nightjar.mast.research.qmi

import app.cash.turbine.test
import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.research.home.ResearchModeStore
import dev.nightjar.mast.research.nv.ResearchAuditLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.Optional

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class QmiConsoleTest {
    private class Client(private val answer: ByteArray = byteArrayOf(0x02, 4, 0, 0, 0, 0, 0)) : QmiClient {
        val sent = mutableListOf<Pair<Int, Int>>()
        var hang = false
        override suspend fun request(service: Int, messageId: Int, tlvs: List<Tlv>): ByteArray {
            sent += service to messageId
            if (hang) awaitCancellation()
            return answer
        }
    }

    private class Writer(var result: QmiWriteResult = QmiWriteResult.Answered(byteArrayOf(0x02, 4, 0, 0, 0, 0, 0))) : QmiWriteClient {
        val sent = mutableListOf<Triple<Int, Int, List<Byte>>>()
        var hang = false
        override suspend fun write(service: Int, messageId: Int, tlvs: ByteArray): QmiWriteResult {
            sent += Triple(service, messageId, tlvs.toList())
            if (hang) awaitCancellation()
            return result
        }
    }

    private class Mode(on: Boolean) : ResearchModeStore {
        val state = MutableStateFlow(on)
        override val enabled: Flow<Boolean> = state
        override suspend fun setEnabled(on: Boolean) {
            state.value = on
        }
    }

    private fun console(
        client: QmiClient? = Client(),
        writer: QmiWriteClient? = Writer(),
        mode: Mode = Mode(on = true),
        audit: ResearchAuditLog? = null,
    ) = QmiConsoleViewModel(
        catalogue,
        Optional.ofNullable(client),
        Optional.ofNullable(writer),
        mode,
        Optional.ofNullable(audit),
    )

    private class Audit : ResearchAuditLog {
        val rows = mutableListOf<Triple<String, String, Boolean>>()
        override suspend fun record(tool: String, target: String, isWrite: Boolean) {
            rows += Triple(tool, target, isWrite)
        }
    }

    private val catalogue = QmiCatalogue(RuntimeEnvironment.getApplication())

    @Before
    fun main() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @After
    fun reset() = Dispatchers.resetMain()

    @Test
    fun theBundledCatalogueHasTheFiveServicesAndNoWriteIsReadOnly() {
        assertThat(catalogue.services.map { it.name }).containsExactly("DMS", "NAS", "UIM", "PDC", "VOICE").inOrder()
        val readOnly = catalogue.services.flatMap { s -> s.messages.filter { it.readOnly }.map { it.name } }
        assertThat(readOnly.none { it.startsWith("Set") || it.startsWith("Write") || it.contains("Dial") || it.contains("Delete") }).isTrue()
        assertThat(readOnly.all { it.startsWith("Get") || it.startsWith("Read") || it.startsWith("List") }).isTrue()
    }

    @Test
    fun aReadOnlyMessageIsSentAndAuditedAsARead() = runTest {
        val client = Client()
        val audit = Audit()
        val vm = console(client = client, audit = audit)
        vm.uiState.test {
            vm.selectService(2)
            vm.selectMessage(0x25)
            vm.send()
            val state = expectMostRecentItem()
            assertThat(state.exchange).isInstanceOf(QmiExchange.Answered::class.java)
        }
        assertThat(client.sent).containsExactly(2 to 0x25)
        assertThat(audit.rows).containsExactly(Triple("qmi_console", "DMS/0x0025", false))
    }

    @Test
    fun aWriteMessageGoesToTheWriteClientAndIsAuditedAsAWrite() = runTest {
        val client = Client()
        val writer = Writer()
        val audit = Audit()
        val vm = console(client = client, writer = writer, audit = audit)
        vm.uiState.test {
            vm.selectService(2)
            vm.selectMessage(0x2E)
            vm.editTlv(0, TlvDraft("0x01", "01"))
            assertThat(expectMostRecentItem().canSend).isTrue()
            vm.send()
            assertThat(expectMostRecentItem().exchange).isInstanceOf(QmiExchange.Answered::class.java)
        }
        assertThat(client.sent).isEmpty()
        assertThat(writer.sent).containsExactly(Triple(2, 0x2E, listOf<Byte>(0x01, 1, 0, 0x01)))
        assertThat(audit.rows).containsExactly(Triple("qmi_console", "DMS/0x002E", true))
    }

    @Test
    fun aWriteMessageCannotBeSentWhileResearchModeIsOff() = runTest {
        val writer = Writer()
        val mode = Mode(on = false)
        val vm = console(writer = writer, mode = mode)
        vm.uiState.test {
            vm.selectService(2)
            vm.selectMessage(0x2E)
            vm.editTlv(0, TlvDraft("0x01", "01"))
            val off = expectMostRecentItem()
            assertThat(off.canSend).isFalse()
            assertThat(off.locked).isTrue()
            vm.send()
            assertThat(expectMostRecentItem().exchange).isEqualTo(QmiExchange.Refused(QmiRefusal.LOCKED))
            // A read message stays available.
            vm.selectMessage(0x25)
            assertThat(expectMostRecentItem().canSend).isTrue()
            // Turning research mode on opens the write message at once.
            mode.state.value = true
            vm.selectMessage(0x2E)
            vm.editTlv(0, TlvDraft("0x01", "01"))
            assertThat(expectMostRecentItem().canSend).isTrue()
        }
        assertThat(writer.sent).isEmpty()
    }

    @Test
    fun theWriteResultsShowAndOnlyAnAnsweredOrUnknownSendIsAudited() = runTest {
        val cases = listOf(
            QmiWriteResult.Refused(QmiRefusal.HARD_BAN) to false,
            QmiWriteResult.Refused(QmiRefusal.NOT_ALLOWED) to false,
            QmiWriteResult.NotSent("not_sent") to false,
            QmiWriteResult.ModemError(byteArrayOf(0x02, 4, 0, 1, 0, 0x1A, 0)) to true,
            QmiWriteResult.OutcomeUnknown to true,
        )
        cases.forEach { (result, audited) ->
            val audit = Audit()
            val vm = console(writer = Writer(result), audit = audit)
            vm.uiState.test {
                vm.selectService(2)
                vm.selectMessage(0x2E)
                vm.editTlv(0, TlvDraft("0x01", "01"))
                vm.send()
                val exchange = expectMostRecentItem().exchange
                when (result) {
                    is QmiWriteResult.Refused -> assertThat(exchange).isEqualTo(QmiExchange.Refused(result.reason))
                    is QmiWriteResult.NotSent -> assertThat(exchange).isEqualTo(QmiExchange.Failed)
                    is QmiWriteResult.ModemError -> assertThat(exchange).isInstanceOf(QmiExchange.ModemError::class.java)
                    QmiWriteResult.OutcomeUnknown -> assertThat(exchange).isEqualTo(QmiExchange.OutcomeUnknown)
                    is QmiWriteResult.Answered -> error("not in this list")
                }
            }
            assertThat(audit.rows.size).isEqualTo(if (audited) 1 else 0)
        }
    }

    @Test
    fun aWriteWithNoAnswerInTimeShowsAnUnknownOutcome() = runTest {
        val writer = Writer().apply { hang = true }
        val audit = Audit()
        val vm = console(writer = writer, audit = audit)
        vm.uiState.test {
            vm.selectService(2)
            vm.selectMessage(0x2E)
            vm.editTlv(0, TlvDraft("0x01", "01"))
            vm.send()
            advanceTimeBy(QmiConsoleViewModel.WRITE_TIMEOUT_MS + 1)
            assertThat(expectMostRecentItem().exchange).isEqualTo(QmiExchange.OutcomeUnknown)
        }
        assertThat(audit.rows).containsExactly(Triple("qmi_console", "DMS/0x002E", true))
    }

    @Test
    fun aWriteMessageNeedsTheWriteClient() = runTest {
        val vm = console(writer = null)
        vm.uiState.test {
            vm.selectService(2)
            vm.selectMessage(0x2E)
            vm.editTlv(0, TlvDraft("0x01", "01"))
            assertThat(expectMostRecentItem().canSend).isFalse()
            vm.send()
            assertThat(expectMostRecentItem().problem).isEqualTo(SendProblem.NO_MESSAGE)
        }
    }

    @Test
    fun aRequestOverTheByteLimitIsRefusedBeforeItIsSent() = runTest {
        val writer = Writer()
        val vm = console(writer = writer)
        vm.uiState.test {
            vm.selectService(2)
            vm.selectMessage(0x2E)
            vm.editTlv(0, TlvDraft("0x01", "01"))
            vm.addTlv()
            vm.editTlv(1, TlvDraft("2", "00".repeat(QmiConsoleViewModel.MAX_REQUEST_BYTES)))
            vm.send()
            assertThat(expectMostRecentItem().problem).isEqualTo(SendProblem.TOO_LARGE)
            // The mandatory TLV takes 4 bytes and this header 3.
            vm.editTlv(1, TlvDraft("2", "00".repeat(QmiConsoleViewModel.MAX_REQUEST_BYTES - 7)))
            vm.send()
            assertThat(expectMostRecentItem().exchange).isInstanceOf(QmiExchange.Answered::class.java)
        }
        assertThat(writer.sent).hasSize(1)
    }

    @Test
    fun aRequestTimesOut() = runTest {
        val client = Client().apply { hang = true }
        val vm = console(client = client)
        vm.uiState.test {
            vm.send()
            advanceTimeBy(QmiConsoleViewModel.TIMEOUT_MS + 1)
            assertThat(expectMostRecentItem().exchange).isEqualTo(QmiExchange.TimedOut)
        }
    }

    @Test
    fun aBadTlvIsRefused() = runTest {
        val client = Client()
        val vm = console(client = client)
        vm.uiState.test {
            vm.addTlv()
            vm.editTlv(0, TlvDraft("0x1FF", "00"))
            vm.send()
            assertThat(expectMostRecentItem().problem).isEqualTo(SendProblem.BAD_TLV)
        }
        assertThat(client.sent).isEmpty()
    }

    @Test
    fun responsesDecodeAndIdentifiersAreMaskedUnlessRevealed() {
        val imei = "490154203237518".toByteArray()
        val bytes = QmiTlvCodec.encode(listOf(Tlv(0x02, byteArrayOf(0, 0, 0, 0)), Tlv(0x11, imei)))

        val masked = QmiTlvCodec.decode(bytes, reveal = false)
        assertThat(masked.problem).isFalse()
        assertThat(masked.tlvs[0].note).isEqualTo("success")
        assertThat(masked.tlvs[1].text).isEqualTo("49015•••••37518")
        assertThat(masked.tlvs[1].hex).contains("••")
        assertThat(masked.rawHex).doesNotContain("34 32 30 33 32")

        val shown = QmiTlvCodec.decode(bytes, reveal = true)
        assertThat(shown.tlvs[1].text).isEqualTo("490154203237518")
    }

    @Test
    fun theSerialNumbersOfGetIdsAreHiddenWholeUnlessRevealed() {
        // ESN is 8 hex characters and MEID has letters: no digit run of 10 hides them, so the TLV types hide them.
        val esn = "80ABCDEF".toByteArray()
        val imei = "490154203237518".toByteArray()
        val meid = "A0000012ABCDEF".toByteArray()
        val bytes = QmiTlvCodec.encode(
            listOf(Tlv(0x02, byteArrayOf(0, 0, 0, 0)), Tlv(0x10, esn), Tlv(0x11, imei), Tlv(0x12, meid)),
        )
        val types = QmiIdentifierTlvs.of(service = 2, messageId = 0x25)
        assertThat(types).containsExactly(0x10, 0x11, 0x12)

        val masked = QmiTlvCodec.decode(bytes, reveal = false, identifierTlvs = types)
        assertThat(masked.tlvs[0].note).isEqualTo("success")
        for (tlv in masked.tlvs.drop(1)) {
            assertThat(tlv.text).doesNotContainMatch("[0-9A-F]")
            assertThat(tlv.hex.split(" ").all { it == "••" }).isTrue()
        }
        // The raw hex hides every byte of the three values and keeps the headers and the result TLV.
        assertThat(masked.rawHex).doesNotContain("38 30 41 42")
        assertThat(masked.rawHex).doesNotContain("41 30 30 30")
        assertThat(masked.rawHex.startsWith("02 04 00 00 00 00 00 10 08 00 ••")).isTrue()

        val shown = QmiTlvCodec.decode(bytes, reveal = true, identifierTlvs = types)
        assertThat(shown.tlvs[1].text).isEqualTo("80ABCDEF")
        assertThat(shown.tlvs[3].text).isEqualTo("A0000012ABCDEF")
    }

    @Test
    fun thePhoneNumberAndImsiOfGetMsisdnAreHiddenWholeAndOtherMessagesKeepTheDigitMask() {
        assertThat(QmiIdentifierTlvs.of(service = 2, messageId = 0x24)).containsExactly(0x01, 0x10)
        assertThat(QmiIdentifierTlvs.of(service = 2, messageId = 0x23)).isEmpty()
        val bytes = QmiTlvCodec.encode(listOf(Tlv(0x01, "12345".toByteArray())))
        val masked = QmiTlvCodec.decode(bytes, reveal = false, identifierTlvs = QmiIdentifierTlvs.of(2, 0x24))
        assertThat(masked.tlvs.single().text).isEqualTo("•••••")
        val plain = QmiTlvCodec.decode(bytes, reveal = false)
        assertThat(plain.tlvs.single().text).isEqualTo("12345")
    }

    @Test
    fun aReadThatTheBridgeRefusesShowsItsReasonNotTheGenericFailure() = runTest {
        val vm = console(
            client = object : QmiClient {
                override suspend fun request(service: Int, messageId: Int, tlvs: List<Tlv>): ByteArray =
                    throw QmiRefusedException(QmiRefusal.NOT_ALLOWED, "message_not_allowed")
            },
        )
        vm.uiState.test {
            vm.selectService(2)
            vm.selectMessage(0x25)
            vm.send()
            assertThat(expectMostRecentItem().exchange).isEqualTo(QmiExchange.Refused(QmiRefusal.NOT_ALLOWED))
        }
    }

    @Test
    fun aTruncatedResponseShowsOnlyRawBytes() {
        val decoded = QmiTlvCodec.decode(byteArrayOf(0x02, 10, 0, 1), reveal = true)
        assertThat(decoded.problem).isTrue()
        assertThat(decoded.tlvs).isEmpty()
        assertThat(decoded.rawHex).isEqualTo("02 0A 00 01")
        assertThat(QmiCatalogue.parse("{bad")).isEmpty()
        assertThat(QmiTlvCodec.parseHex("0a 0B")).isEqualTo(byteArrayOf(0x0A, 0x0B))
        assertThat(QmiTlvCodec.parseHex("abc")).isNull()
    }

    @Test
    fun aMessageWithARequiredTlvStartsWithItAndCannotBeSentUntilItIsSet() = runTest {
        val writer = Writer()
        val vm = console(writer = writer)
        vm.uiState.test {
            vm.selectService(2)
            vm.selectMessage(0x2E)
            val empty = expectMostRecentItem()
            assertThat(empty.tlvs).containsExactly(TlvDraft("0x01", ""))
            assertThat(empty.mandatorySet).isFalse()
            assertThat(empty.canSend).isFalse()
            vm.send()
            assertThat(expectMostRecentItem().problem).isEqualTo(SendProblem.MISSING_TLV)
            val mode = empty.message!!.mandatory.single()
            vm.editTlv(0, TlvDraft("0x01", mode.hexOf(mode.options.first { it.label == "Low power" })))
            assertThat(expectMostRecentItem().canSend).isTrue()
            vm.send()
            assertThat(expectMostRecentItem().exchange).isInstanceOf(QmiExchange.Answered::class.java)
        }
        assertThat(writer.sent).containsExactly(Triple(2, 0x2E, listOf<Byte>(0x01, 1, 0, 0x01)))
    }

    @Test
    fun theOperatingModeListHasTheLibqmiValues() {
        val mode = catalogue.message(2, 0x2E)!!.mandatory.single()
        assertThat(mode.type).isEqualTo(1)
        assertThat(mode.size).isEqualTo(1)
        assertThat(mode.options.map { it.value to it.label }).containsExactly(
            0 to "Online", 1 to "Low power", 2 to "Factory test", 3 to "Offline", 4 to "Reset",
            5 to "Shutting down", 6 to "Persistent low power", 7 to "Mode-only low power",
        ).inOrder()
    }

    @Test
    fun aMessageWithNoRequiredTlvStartsWithNone() = runTest {
        val vm = console(client = Client())
        vm.uiState.test {
            vm.selectService(2)
            vm.selectMessage(0x24)
            assertThat(expectMostRecentItem().tlvs).isEmpty()
        }
    }

    @Test
    fun theMsisdnMessageHasTheNotProvisionedHint() {
        assertThat(catalogue.message(2, 0x24)!!.errorHints[0x10]).isEqualTo("No MSISDN stored on the SIM.")
    }

    @Test
    fun theErrorTableNamesTheCodesOfLibqmi() {
        assertThat(QmiErrors.label(0x10)).isEqualTo("QMI_ERR_NOT_PROVISIONED (0x10)")
        assertThat(QmiErrors.label(0x11)).isEqualTo("QMI_ERR_MISSING_ARG (0x11)")
        assertThat(QmiErrors.label(0x1A)).isEqualTo("QMI_ERR_NO_EFFECT (0x1A)")
        assertThat(QmiErrors.label(0x30)).isEqualTo("QMI_ERR_INVALID_ARG (0x30)")
        assertThat(QmiErrors.label(0x1234)).isEqualTo("Unknown (0x1234)")
        assertThat(QmiErrors.codes).contains(0x0001)
    }
}
