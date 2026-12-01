package dev.nightjar.mast.research.qmi

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import dev.nightjar.mast.core.api.nav.ResearchRoute
import dev.nightjar.mast.core.api.ui.FeatureNavigator
import dev.nightjar.mast.research.livelog.ui.ResearchTextField
import dev.nightjar.mast.research.nav.ResearchTool
import dev.nightjar.mast.research.nav.ResearchToolGroup
import dev.nightjar.mast.research.ui.ResearchScaffold
import dev.nightjar.mast.research.ui.ResearchSwitchRow
import dev.nightjar.mast.research.ui.ResearchTile
import dev.nightjar.mast.ui.design.component.kit.NjButton
import dev.nightjar.mast.ui.design.component.kit.NjButtonStyle
import dev.nightjar.mast.ui.design.component.kit.NjChip
import dev.nightjar.mast.ui.design.component.kit.NjEmptyLine
import dev.nightjar.mast.ui.design.component.kit.NjGroupedList
import dev.nightjar.mast.ui.design.component.kit.NjRow
import dev.nightjar.mast.ui.design.component.kit.NjRowLead
import dev.nightjar.mast.ui.design.component.kit.NjSectionLabel
import dev.nightjar.mast.ui.design.theme.NjMastTheme
import dev.nightjar.mast.ui.research.R
import java.util.Locale
import javax.inject.Inject

/** The QMI console with its view model. */
@Composable
fun QmiConsoleRoute(onBack: () -> Unit, viewModel: QmiConsoleViewModel = hiltViewModel()) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    QmiConsoleScreen(
        state = state,
        onBack = onBack,
        actions = QmiActions(
            onService = viewModel::selectService,
            onMessage = viewModel::selectMessage,
            onAddTlv = viewModel::addTlv,
            onEditTlv = viewModel::editTlv,
            onRemoveTlv = viewModel::removeTlv,
            onReveal = viewModel::setReveal,
            onSend = viewModel::send,
        ),
    )
}

/** What the console controls do. */
data class QmiActions(
    val onService: (Int) -> Unit,
    val onMessage: (Int) -> Unit,
    val onAddTlv: () -> Unit,
    val onEditTlv: (Int, TlvDraft) -> Unit,
    val onRemoveTlv: (Int) -> Unit,
    val onReveal: (Boolean) -> Unit,
    val onSend: () -> Unit,
)

/** The QMI console without a view model, for previews and tests. */
@Composable
fun QmiConsoleScreen(state: QmiConsoleUiState, onBack: () -> Unit, actions: QmiActions) {
    ResearchScaffold(
        title = stringResource(R.string.research_qmi_title),
        subtitle = stringResource(R.string.research_qmi_subtitle),
        onBack = onBack,
    ) {
        if (!state.available && !state.writeAvailable) {
            NjEmptyLine(stringResource(R.string.research_qmi_not_available))
        }
        Picker(state, actions)
        Builder(state, actions)
        SendControls(state, actions)
        Response(state, actions)
    }
}

@Composable
private fun Picker(state: QmiConsoleUiState, actions: QmiActions) {
    if (state.services.isEmpty()) {
        NjEmptyLine(stringResource(R.string.research_qmi_no_catalogue))
        return
    }
    Row(
        modifier = Modifier.horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(NjMastTheme.spacing.s),
    ) {
        state.services.forEach { service ->
            NjChip(label = service.name, selected = service.id == state.serviceId, onClick = { actions.onService(service.id) })
        }
    }
    val service = state.service ?: return
    val position = service.messages.indexOfFirst { it.id == state.messageId } + 1
    NjSectionLabel(
        title = stringResource(R.string.research_qmi_message),
        aside = stringResource(R.string.research_qmi_position, position, service.messages.size),
    )
    NjGroupedList(items = service.messages) { message ->
        val selected = message.id == state.messageId
        NjRow(
            title = message.name,
            sub = if (message.readOnly) {
                stringResource(R.string.research_qmi_read_only, message.id)
            } else {
                stringResource(R.string.research_qmi_writes, message.id)
            },
            lead = { NjRowLead(icon = if (selected) "radio_button_checked" else "radio_button_unchecked") },
            onClick = { actions.onMessage(message.id) },
        )
    }
}

/** From this font scale the fields of a TLV stack. */
private const val STACK_FONT_SCALE = 1.3f

@Composable
private fun Builder(state: QmiConsoleUiState, actions: QmiActions) {
    NjSectionLabel(title = stringResource(R.string.research_qmi_tlvs))
    if (state.tlvs.isEmpty()) {
        NjEmptyLine(stringResource(R.string.research_qmi_tlvs_none))
    }
    // At a large font size the fields are too narrow side by side: the label "Type" would break
    // inside the word. Each field then takes the full width, one under the other.
    val stacked = LocalDensity.current.fontScale >= STACK_FONT_SCALE
    state.tlvs.forEachIndexed { index, draft ->
        // A TLV that the message needs, with a list of values in the catalogue, shows as a pick.
        val need = state.message?.mandatory?.firstOrNull { it.type == QmiConsoleViewModel.parseType(draft.type) }
        if (need != null && need.options.isNotEmpty()) {
            MandatoryPick(need, draft, onPick = { actions.onEditTlv(index, TlvDraft(draft.type, need.hexOf(it))) })
            return@forEachIndexed
        }
        val typeField: @Composable (Modifier) -> Unit = { modifier ->
            ResearchTextField(
                value = draft.type,
                onValueChange = { actions.onEditTlv(index, draft.copy(type = it)) },
                label = stringResource(R.string.research_qmi_tlv_type),
                placeholder = "0x01",
                mono = true,
                modifier = modifier,
            )
        }
        val valueField: @Composable (Modifier) -> Unit = { modifier ->
            ResearchTextField(
                value = draft.value,
                onValueChange = { actions.onEditTlv(index, draft.copy(value = it)) },
                label = stringResource(R.string.research_qmi_tlv_value),
                placeholder = "01 00",
                mono = true,
                modifier = modifier,
            )
        }
        val remove: @Composable (Modifier) -> Unit = { modifier ->
            NjButton(
                text = stringResource(R.string.research_qmi_remove),
                onClick = { actions.onRemoveTlv(index) },
                style = NjButtonStyle.Tonal,
                icon = "close",
                modifier = modifier,
            )
        }
        if (stacked) {
            Column(verticalArrangement = Arrangement.spacedBy(NjMastTheme.spacing.s)) {
                typeField(Modifier.fillMaxWidth())
                valueField(Modifier.fillMaxWidth())
                remove(Modifier.fillMaxWidth())
            }
        } else {
            Row(
                horizontalArrangement = Arrangement.spacedBy(NjMastTheme.spacing.s),
                verticalAlignment = Alignment.Bottom,
            ) {
                typeField(Modifier.weight(TYPE_WEIGHT))
                valueField(Modifier.weight(1f))
                remove(Modifier)
            }
        }
    }
    NjButton(
        text = stringResource(R.string.research_qmi_add_tlv),
        onClick = actions.onAddTlv,
        style = NjButtonStyle.Tonal,
        icon = "add",
        modifier = Modifier.fillMaxWidth(),
    )
}

/** The pick of a TLV with a fixed list of values: one chip for each value. The pick writes the TLV value. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun MandatoryPick(need: MandatoryTlv, draft: TlvDraft, onPick: (TlvOption) -> Unit) {
    val current = QmiTlvCodec.parseHex(draft.value)
    NjSectionLabel(
        title = need.name,
        aside = stringResource(R.string.research_qmi_tlv_required, String.format(Locale.ROOT, "0x%02X", need.type)),
    )
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(NjMastTheme.spacing.s),
        verticalArrangement = Arrangement.spacedBy(NjMastTheme.spacing.xs),
    ) {
        need.options.forEach { option ->
            NjChip(
                label = stringResource(R.string.research_qmi_option, String.format(Locale.ROOT, "0x%02X", option.value), option.label),
                selected = current != null && current.size == need.size &&
                    current.indices.fold(0) { acc, i -> acc or ((current[i].toInt() and 0xFF) shl (8 * i)) } == option.value,
                onClick = { onPick(option) },
            )
        }
    }
}

@Composable
private fun SendControls(state: QmiConsoleUiState, actions: QmiActions) {
    state.problem?.let { problem ->
        NjEmptyLine(
            stringResource(
                when (problem) {
                    SendProblem.NO_MESSAGE -> R.string.research_qmi_problem_message
                    SendProblem.BAD_TLV -> R.string.research_qmi_problem_tlv
                    SendProblem.TOO_MANY_TLVS -> R.string.research_qmi_problem_count
                    SendProblem.TOO_LARGE -> R.string.research_qmi_problem_large
                    SendProblem.MISSING_TLV -> R.string.research_qmi_problem_missing
                },
            ),
        )
    }
    if (state.locked) {
        NjEmptyLine(stringResource(R.string.research_qmi_locked))
    } else if (state.message?.readOnly == false) {
        NjEmptyLine(stringResource(R.string.research_qmi_write_note))
    }
    NjButton(
        text = stringResource(if (state.exchange == QmiExchange.Sending) R.string.research_qmi_sending else R.string.research_qmi_send),
        onClick = actions.onSend,
        enabled = state.canSend,
        icon = "send",
        modifier = Modifier.fillMaxWidth(),
    )
}

@Composable
private fun Response(state: QmiConsoleUiState, actions: QmiActions) {
    when (val exchange = state.exchange) {
        null, QmiExchange.Sending -> Unit
        QmiExchange.TimedOut -> NjEmptyLine(stringResource(R.string.research_qmi_timeout))
        QmiExchange.Failed -> NjEmptyLine(stringResource(R.string.research_qmi_failed))
        QmiExchange.OutcomeUnknown -> NjEmptyLine(stringResource(R.string.research_qmi_outcome_unknown))
        is QmiExchange.Refused -> NjEmptyLine(
            stringResource(
                when (exchange.reason) {
                    QmiRefusal.HARD_BAN -> R.string.research_qmi_refused_ban
                    QmiRefusal.LOCKED -> R.string.research_qmi_refused_locked
                    QmiRefusal.NOT_ALLOWED -> R.string.research_qmi_refused_not_allowed
                    QmiRefusal.BUSY -> R.string.research_qmi_refused_busy
                },
            ),
        )
        is QmiExchange.Answered -> Answer(
            stringResource(R.string.research_qmi_response, exchange.title),
            exchange.bytes,
            state,
            actions,
            exchange.identifierTlvs,
            exchange.errorHints,
        )
        is QmiExchange.ModemError -> Answer(
            stringResource(R.string.research_qmi_response_error, exchange.title),
            exchange.bytes,
            state,
            actions,
            errorHints = exchange.errorHints,
        )
    }
}

@Composable
private fun Answer(
    heading: String,
    bytes: ByteArray,
    state: QmiConsoleUiState,
    actions: QmiActions,
    identifierTlvs: Set<Int> = emptySet(),
    errorHints: Map<Int, String> = emptyMap(),
) {
    val colors = NjMastTheme.colors
    val type = NjMastTheme.type
    val decoded = remember(bytes, state.reveal) { QmiTlvCodec.decode(bytes, state.reveal, identifierTlvs) }
    NjSectionLabel(title = heading)
    if (decoded.problem) {
        NjEmptyLine(stringResource(R.string.research_qmi_bad_response))
    }
    decoded.tlvs.forEach { tlv ->
        ResearchTile(title = stringResource(R.string.research_qmi_tlv_header, String.format(Locale.ROOT, "0x%02X", tlv.type), tlv.length)) {
            tlv.note?.let { Text(resultText(it), style = type.rowTitle, color = colors.text1) }
            tlv.note?.takeIf { it != "success" }?.substringAfter(':')?.toIntOrNull()?.let { errorHints[it] }?.let {
                Text(it, style = type.rowSub, color = colors.text2)
            }
            tlv.text?.let { Text("\"$it\"", style = type.mono, color = colors.text2) }
            Text(tlv.hex.ifEmpty { "-" }, style = type.mono, color = colors.text2)
        }
    }
    ResearchTile(title = stringResource(R.string.research_qmi_raw)) {
        Text(decoded.rawHex.ifEmpty { "-" }, style = type.mono, color = colors.text2)
    }
    ResearchSwitchRow(
        title = stringResource(R.string.research_qmi_reveal),
        sub = stringResource(R.string.research_qmi_reveal_sub),
        checked = state.reveal,
        onChange = actions.onReveal,
    )
}

@Composable
private fun resultText(note: String): String =
    if (note == "success") {
        stringResource(R.string.research_qmi_result_ok)
    } else {
        stringResource(R.string.research_qmi_result_error, QmiErrors.label(note.substringAfter(':').toIntOrNull() ?: -1))
    }

private const val TYPE_WEIGHT = 0.4f

/** The QMI console in the Research tools. */
internal class QmiConsoleTool @Inject constructor() : ResearchTool {
    override val id: String = "qmi-console"
    override val titleRes: Int = R.string.research_qmi_title
    override val summaryRes: Int = R.string.research_qmi_summary
    override val icon: String = "lan"
    override val order: Int = 20
    override val group: ResearchToolGroup = ResearchToolGroup.MODEM
    override val route: ResearchRoute = ResearchRoute.QmiConsole

    @Composable
    override fun Content(route: ResearchRoute, navigator: FeatureNavigator) {
        QmiConsoleRoute(onBack = navigator::back)
    }
}

@Module
@InstallIn(SingletonComponent::class)
internal abstract class QmiConsoleToolModule {
    @Binds
    @IntoSet
    abstract fun tool(tool: QmiConsoleTool): ResearchTool
}
