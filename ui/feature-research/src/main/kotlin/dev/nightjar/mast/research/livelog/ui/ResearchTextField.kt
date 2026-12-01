package dev.nightjar.mast.research.livelog.ui

import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import dev.nightjar.mast.ui.design.component.kit.NjField

/**
 * A text input of the research tools, on the kit field. [label] shows above the field and is its
 * spoken name. [mono] uses the monospace type, for codes, paths and hex. The value has no line
 * breaks, but a long value wraps onto more lines, so all of it stays visible at a large font size.
 * [supporting] is a short line under the field, and [error] marks the field as refused.
 */
@Composable
fun ResearchTextField(
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
    modifier: Modifier = Modifier,
    placeholder: String? = null,
    mono: Boolean = false,
    keyboardType: KeyboardType = KeyboardType.Text,
    enabled: Boolean = true,
    supporting: String? = null,
    error: Boolean = false,
) {
    NjField(
        value = value,
        onValueChange = { onValueChange(it.replace(LINE_BREAKS, "")) },
        modifier = modifier,
        label = label,
        placeholder = placeholder,
        supporting = supporting,
        error = error,
        mono = mono,
        enabled = enabled,
        singleLine = false,
        keyboardOptions = KeyboardOptions(keyboardType = keyboardType, autoCorrectEnabled = false),
    )
}

private val LINE_BREAKS = Regex("[\r\n]")
