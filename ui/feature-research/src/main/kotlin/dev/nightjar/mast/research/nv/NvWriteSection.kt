package dev.nightjar.mast.research.nv

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.nightjar.mast.research.livelog.ui.ResearchTextField
import dev.nightjar.mast.research.unlock.WriteReadinessPanel
import dev.nightjar.mast.research.unlock.WriteReadinessUiState
import dev.nightjar.mast.research.unlock.WriteReadinessViewModel
import dev.nightjar.mast.research.write.ResearchWriteOutcome
import dev.nightjar.mast.research.write.ResearchWriteRequest
import dev.nightjar.mast.research.write.ResearchWriteUiState
import dev.nightjar.mast.research.write.ResearchWriteViewModel
import dev.nightjar.mast.research.write.WriteKind
import dev.nightjar.mast.ui.design.component.kit.NjButton
import dev.nightjar.mast.ui.design.component.kit.NjButtonStyle
import dev.nightjar.mast.ui.design.component.kit.NjEmptyLine
import dev.nightjar.mast.ui.design.component.kit.NjSectionLabel
import dev.nightjar.mast.ui.design.theme.NjMastTheme
import dev.nightjar.mast.ui.research.R

/** Parses the new value that the user types for an NV write. */
object NvWriteInput {
    /**
     * The bytes of [text]: hexadecimal digit pairs, with spaces allowed between them. Null for an
     * odd number of digits, a character that is not a hexadecimal digit, or more than
     * [ResearchWriteRequest.MAX_VALUE_BYTES] bytes. Empty text is an empty value.
     */
    fun parseHex(text: String): ByteArray? {
        val digits = text.filterNot { it == ' ' }
        if (digits.length % 2 != 0) return null
        if (digits.length / 2 > ResearchWriteRequest.MAX_VALUE_BYTES) return null
        val out = ByteArray(digits.length / 2)
        for (index in out.indices) {
            val high = Character.digit(digits[index * 2], HEX)
            val low = Character.digit(digits[index * 2 + 1], HEX)
            if (high < 0 || low < 0) return null
            out[index] = ((high shl 4) or low).toByte()
        }
        return out
    }

    /** [bytes] as lower-case hexadecimal pairs with a space between them. */
    fun toHex(bytes: ByteArray): String = bytes.joinToString(" ") { byte ->
        val value = byte.toInt() and 0xFF
        "${HEX_DIGITS[value ushr 4]}${HEX_DIGITS[value and 0x0F]}"
    }

    private const val HEX = 16
    private const val HEX_DIGITS = "0123456789abcdef"
}

/**
 * The write part of an open NV file: the write condition, the new value and the result. A file
 * can be written when the whole value was read. The write goes out at once when the user taps the
 * button. The bridge refuses only the IMEI item, and the refusal shows as the result line.
 *
 * @param current The value read from the modem. The journal record keeps it as the previous
 *   value. The write accepts any value that the modem holds at write time.
 */
@Composable
internal fun NvWriteSection(
    path: String,
    current: ByteArray,
    writable: Boolean,
    readiness: WriteReadinessViewModel = hiltViewModel(),
    writer: ResearchWriteViewModel = hiltViewModel(),
) {
    if (!writable) {
        NvWriteContent(
            current = current,
            readiness = WriteReadinessUiState(),
            write = ResearchWriteUiState(),
            writable = false,
            onWrite = {},
        )
        return
    }
    val readinessState by readiness.uiState.collectAsStateWithLifecycle()
    val writeState by writer.uiState.collectAsStateWithLifecycle()
    NvWriteContent(
        current = current,
        readiness = readinessState,
        write = writeState,
        writable = true,
        onWrite = { bytes -> writer.submit(ResearchWriteRequest(WriteKind.NV_ITEM, path, current, bytes)) },
        typedKey = path,
    )
}

/** The write part without view models, for screenshot tests. */
@Composable
internal fun NvWriteContent(
    current: ByteArray,
    readiness: WriteReadinessUiState,
    write: ResearchWriteUiState,
    writable: Boolean,
    onWrite: (ByteArray) -> Unit,
    typedKey: String = "",
) {
    NjSectionLabel(title = stringResource(R.string.research_nv_write_title))
    if (!writable) {
        NjEmptyLine(stringResource(R.string.research_nv_write_not_allowed), icon = "lock")
        return
    }
    var typed by rememberSaveable(typedKey) { mutableStateOf(NvWriteInput.toHex(current)) }
    val next = NvWriteInput.parseHex(typed)
    Column(verticalArrangement = Arrangement.spacedBy(NjMastTheme.spacing.s)) {
        WriteReadinessPanel(readiness)
        ResearchTextField(
            value = typed,
            onValueChange = { typed = it },
            label = stringResource(R.string.research_nv_write_value, current.size),
            mono = true,
            keyboardType = KeyboardType.Ascii,
            enabled = readiness.canWrite && !write.submitting,
            error = next == null,
            supporting = if (next == null) stringResource(R.string.research_nv_write_bad_hex) else null,
        )
        NjButton(
            text = stringResource(R.string.research_nv_write_button),
            onClick = {
                val bytes = next ?: return@NjButton
                onWrite(bytes)
            },
            enabled = write.available && readiness.canWrite && !write.submitting &&
                next != null && !next.contentEquals(current),
            style = NjButtonStyle.Tonal,
            icon = "edit",
            modifier = Modifier.fillMaxWidth(),
        )
        outcomeText(write.submitting, write.available, write.lastOutcome)?.let { NjEmptyLine(stringResource(it)) }
    }
}

/** The line under the write button. */
private fun outcomeText(submitting: Boolean, available: Boolean, outcome: ResearchWriteOutcome?): Int? = when {
    !available -> R.string.research_nv_write_not_available
    submitting -> R.string.research_nv_write_running
    else -> when (outcome) {
        null -> null
        ResearchWriteOutcome.NotAvailable -> R.string.research_nv_write_not_available
        is ResearchWriteOutcome.Applied ->
            if (outcome.oldValueNotSaved) R.string.research_nv_write_applied_old_value_not_saved else R.string.research_nv_write_applied
        is ResearchWriteOutcome.Refused -> R.string.research_nv_write_refused
        is ResearchWriteOutcome.Failed -> R.string.research_nv_write_failed
        is ResearchWriteOutcome.Pending -> R.string.research_nv_write_pending
    }
}
