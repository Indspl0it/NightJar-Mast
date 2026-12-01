package dev.nightjar.mast.research.qmi

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.nightjar.mast.core.api.security.NjLog
import dev.nightjar.mast.research.home.ResearchModeStore
import dev.nightjar.mast.research.nv.ResearchAuditLog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import java.util.Locale
import java.util.Optional
import javax.inject.Inject

/** A TLV row of the builder, as the user typed it. */
data class TlvDraft(val type: String = "", val value: String = "")

/** Why the builder refuses to send. */
enum class SendProblem { NO_MESSAGE, BAD_TLV, TOO_MANY_TLVS, TOO_LARGE, MISSING_TLV }

/** One request and its answer. */
sealed interface QmiExchange {
    data object Sending : QmiExchange

    /** [bytes] is the raw response, kept so that "Show identifiers" can show it again. */
    class Answered(
        val title: String,
        val bytes: ByteArray,
        val identifierTlvs: Set<Int> = emptySet(),
        val errorHints: Map<Int, String> = emptyMap(),
    ) : QmiExchange

    /** A write: the modem answered with an error. [bytes] are the response TLVs. */
    class ModemError(val title: String, val bytes: ByteArray, val errorHints: Map<Int, String> = emptyMap()) : QmiExchange

    /** A write that the bridge refused. Nothing changed. */
    data class Refused(val reason: QmiRefusal) : QmiExchange

    /** A write with no answer. The modem may have applied it. */
    data object OutcomeUnknown : QmiExchange

    data object TimedOut : QmiExchange

    data object Failed : QmiExchange
}

/**
 * The state of the QMI console.
 *
 * @property available A read message can be sent.
 * @property writeAvailable A message that changes the modem can be sent.
 * @property researchOn Research mode is on. A message that changes the modem needs it.
 * @property reveal Identifiers in responses show in full. For this visit only.
 */
data class QmiConsoleUiState(
    val available: Boolean = false,
    val writeAvailable: Boolean = false,
    val researchOn: Boolean = false,
    val services: List<QmiService> = emptyList(),
    val serviceId: Int? = null,
    val messageId: Int? = null,
    val tlvs: List<TlvDraft> = emptyList(),
    val problem: SendProblem? = null,
    val exchange: QmiExchange? = null,
    val reveal: Boolean = false,
) {
    val service: QmiService? get() = services.firstOrNull { it.id == serviceId }
    val message: QmiMessage? get() = service?.messages?.firstOrNull { it.id == messageId }

    /** True when the selected message needs Research mode and it is off. */
    /** The TLVs the selected message needs, each with its draft, or null for a draft that is not set. */
    val mandatoryDrafts: List<Pair<MandatoryTlv, Int?>>
        get() = message?.mandatory.orEmpty().map { need ->
            need to tlvs.indexOfFirst { QmiConsoleViewModel.parseDraft(it)?.let { t -> t.type == need.type && t.value.size == need.size } == true }
                .takeIf { it >= 0 }
        }

    /** True when every TLV that the message needs has a value of the right size. */
    val mandatorySet: Boolean get() = mandatoryDrafts.all { it.second != null }

    val locked: Boolean get() = message?.let { !it.readOnly && !researchOn } == true

    /** True when a message is selected, nothing is in flight and the message can leave the app. */
    val canSend: Boolean
        get() {
            val selected = message ?: return false
            if (exchange == QmiExchange.Sending) return false
            if (!mandatorySet) return false
            return if (selected.readOnly) available else writeAvailable && researchOn
        }
}

/**
 * The QMI console. It sends any message of the bundled catalogue. A message that changes the modem
 * goes out as a research write and needs Research mode; the bridge refuses the IMEI write.
 */
@HiltViewModel
class QmiConsoleViewModel @Inject constructor(
    private val catalogue: QmiCatalogue,
    private val client: Optional<QmiClient>,
    private val writeClient: Optional<QmiWriteClient>,
    private val researchMode: ResearchModeStore,
    private val audit: Optional<ResearchAuditLog>,
) : ViewModel() {
    private val state = MutableStateFlow(
        QmiConsoleUiState(available = client.isPresent, writeAvailable = writeClient.isPresent, services = catalogue.services).let { s ->
            val id = s.services.firstOrNull()?.let { firstMessageId(it) }
            s.copy(
                serviceId = s.services.firstOrNull()?.id,
                messageId = id,
                tlvs = prefill(s.services.firstOrNull()?.messages?.firstOrNull { it.id == id }),
            )
        },
    )

    init {
        viewModelScope.launch {
            researchMode.enabled
                .catch { emit(false) }
                .collect { on -> state.update { it.copy(researchOn = on) } }
        }
    }

    val uiState: StateFlow<QmiConsoleUiState> = state.asStateFlow()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), state.value)

    fun selectService(id: Int) {
        val service = state.value.services.firstOrNull { it.id == id } ?: return
        state.update {
            val first = firstMessageId(service)
            it.copy(
                serviceId = id,
                messageId = first,
                tlvs = prefill(service.messages.firstOrNull { m -> m.id == first }),
                problem = null,
            )
        }
    }

    fun selectMessage(id: Int) {
        val picked = state.value.service?.messages?.firstOrNull { it.id == id } ?: return
        state.update { it.copy(messageId = id, tlvs = prefill(picked), problem = null) }
    }

    fun addTlv() {
        if (state.value.tlvs.size >= MAX_TLVS) {
            state.update { it.copy(problem = SendProblem.TOO_MANY_TLVS) }
            return
        }
        state.update { it.copy(tlvs = it.tlvs + TlvDraft()) }
    }

    fun editTlv(index: Int, draft: TlvDraft) {
        if (index !in state.value.tlvs.indices) return
        state.update { s -> s.copy(tlvs = s.tlvs.toMutableList().also { it[index] = draft.copy(type = draft.type.take(MAX_TYPE_INPUT), value = draft.value.take(MAX_HEX_INPUT)) }, problem = null) }
    }

    fun removeTlv(index: Int) {
        if (index !in state.value.tlvs.indices) return
        state.update { s -> s.copy(tlvs = s.tlvs.toMutableList().also { it.removeAt(index) }) }
    }

    fun setReveal(value: Boolean) = state.update { it.copy(reveal = value) }

    /**
     * Sends the selected message. A message that changes the modem needs Research mode and goes
     * through the write client. A refusal by the bridge (for example the IMEI) shows as refused.
     */
    fun send() {
        val s = state.value
        val service = s.service
        val message = s.message
        val readOnly = message?.readOnly != false
        if (service == null || message == null || (readOnly && !client.isPresent) || (!readOnly && !writeClient.isPresent)) {
            state.update { it.copy(problem = SendProblem.NO_MESSAGE) }
            return
        }
        if (!s.mandatorySet) {
            state.update { it.copy(problem = SendProblem.MISSING_TLV) }
            return
        }
        val tlvs = s.tlvs.map { parseDraft(it) ?: run { state.update { st -> st.copy(problem = SendProblem.BAD_TLV) }; return } }
        val encoded = QmiTlvCodec.encode(tlvs)
        if (encoded.size > MAX_REQUEST_BYTES) {
            state.update { it.copy(problem = SendProblem.TOO_LARGE) }
            return
        }
        if (s.exchange == QmiExchange.Sending) return
        if (!readOnly && !s.researchOn) {
            state.update { it.copy(exchange = QmiExchange.Refused(QmiRefusal.LOCKED), problem = null) }
            return
        }
        state.update { it.copy(exchange = QmiExchange.Sending, problem = null) }
        val title = "${service.name} ${message.name}"
        val target = String.format(Locale.ROOT, "%s/0x%04X", service.name, message.id)
        viewModelScope.launch {
            if (readOnly) {
                val result = try {
                    val bytes = withTimeout(TIMEOUT_MS) { client.get().request(service.id, message.id, tlvs) }
                    QmiExchange.Answered(title, bytes, QmiIdentifierTlvs.of(service.id, message.id), message.errorHints)
                } catch (_: TimeoutCancellationException) {
                    NjLog.w(TAG, "QMI read $target timed out after $TIMEOUT_MS ms.")
                    QmiExchange.TimedOut
                } catch (error: CancellationException) {
                    throw error
                } catch (refused: QmiRefusedException) {
                    // The bridge sent nothing. Its reason shows, not the generic failure.
                    NjLog.w(TAG, "QMI read $target was refused: ${refused.reason}.")
                    QmiExchange.Refused(refused.reason)
                } catch (error: Exception) {
                    NjLog.w(TAG, "QMI read $target failed: ${error::class.java.simpleName}.", error)
                    QmiExchange.Failed
                }
                record(target, isWrite = false)
                state.update { it.copy(exchange = result) }
            } else {
                val result = write(title, service.id, message.id, encoded, message.errorHints)
                // A message that did not leave the app, or that the bridge refused, changed nothing.
                if (result.reachedTheModem()) record(target, isWrite = true)
                state.update { it.copy(exchange = result) }
            }
        }
    }

    private suspend fun write(
        title: String,
        service: Int,
        messageId: Int,
        bytes: ByteArray,
        hints: Map<Int, String>,
    ): QmiExchange = try {
        when (val result = withTimeout(WRITE_TIMEOUT_MS) { writeClient.get().write(service, messageId, bytes) }) {
            is QmiWriteResult.Answered -> QmiExchange.Answered(title, result.bytes, errorHints = hints)
            is QmiWriteResult.ModemError -> {
                NjLog.w(TAG, "QMI write $title: the modem answered with an error.")
                QmiExchange.ModemError(title, result.bytes, hints)
            }
            is QmiWriteResult.Refused -> {
                NjLog.w(TAG, "QMI write $title was refused: ${result.reason}.")
                QmiExchange.Refused(result.reason)
            }
            is QmiWriteResult.NotSent -> {
                NjLog.w(TAG, "QMI write $title was not sent: ${result.detail}.")
                QmiExchange.Failed
            }
            QmiWriteResult.OutcomeUnknown -> {
                NjLog.w(TAG, "QMI write $title: the outcome is not known.")
                QmiExchange.OutcomeUnknown
            }
        }
    } catch (_: TimeoutCancellationException) {
        NjLog.w(TAG, "QMI write $title: no answer in $WRITE_TIMEOUT_MS ms.")
        QmiExchange.OutcomeUnknown
    } catch (error: CancellationException) {
        throw error
    } catch (error: Exception) {
        NjLog.w(TAG, "QMI write $title failed: ${error::class.java.simpleName}.", error)
        QmiExchange.Failed
    }

    private fun QmiExchange.reachedTheModem(): Boolean =
        this is QmiExchange.Answered || this is QmiExchange.ModemError || this === QmiExchange.OutcomeUnknown

    private suspend fun record(target: String, isWrite: Boolean) {
        if (!audit.isPresent) return
        try {
            audit.get().record(TOOL, target, isWrite = isWrite)
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            // The audit store failed. The exchange already happened; the console still shows it.
        }
    }

    internal companion object {
        /** The first message of [service]: a read message when there is one, else the first. */
        /** One empty draft for each TLV that [message] needs. The value stays empty until the user sets it. */
        fun prefill(message: QmiMessage?): List<TlvDraft> =
            message?.mandatory.orEmpty().map { TlvDraft(type = "0x%02X".format(Locale.ROOT, it.type)) }

        fun firstMessageId(service: QmiService): Int? =
            (service.messages.firstOrNull { it.readOnly } ?: service.messages.firstOrNull())?.id

        const val STOP_TIMEOUT_MS: Long = 5_000
        private const val TAG = "NightJarResearch"
        const val TIMEOUT_MS: Long = 5_000

        /** More than the 30 s limit of one research write, so the write path answers first. */
        const val WRITE_TIMEOUT_MS: Long = 35_000

        /** The most bytes of the request TLVs. */
        const val MAX_REQUEST_BYTES: Int = 4_096
        const val MAX_TLVS: Int = 16
        const val MAX_HEX_INPUT: Int = 8_192

        /** Long enough that a too-large type stays visible and is refused, not cut to a valid one. */
        const val MAX_TYPE_INPUT: Int = 8
        const val TOOL: String = "qmi_console"

        /** The TLV type from text: `0x10` or `16`. Null for bad text or a number over one byte. */
        fun parseType(text: String): Int? {
            val typeText = text.trim()
            val type = if (typeText.startsWith("0x", ignoreCase = true)) typeText.drop(2).toIntOrNull(16) else typeText.toIntOrNull()
            return type?.takeIf { it in 0..Tlv.MAX_TYPE }
        }

        /** A TLV from text: type `0x10` or `16`, value in hex. Null for bad text. */
        fun parseDraft(draft: TlvDraft): Tlv? {
            val type = parseType(draft.type) ?: return null
            val value = QmiTlvCodec.parseHex(draft.value) ?: return null
            return Tlv(type, value)
        }
    }
}
