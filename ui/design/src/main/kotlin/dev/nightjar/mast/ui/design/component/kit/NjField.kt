package dev.nightjar.mast.ui.design.component.kit

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.nightjar.mast.ui.design.icon.NjSymbol
import dev.nightjar.mast.ui.design.icon.NjSymbolStyle
import dev.nightjar.mast.ui.design.theme.NjMastTheme

private const val FIELD_DISABLED_ALPHA = 0.38f

/**
 * Filled text field (Places name, NV write, QMI TLV, Live log filter): 14 dp corners, `surface2`
 * fill, no outline. A [label] sits above in the section-aside style. [placeholder] shows in `text3`
 * while empty. [mono] switches the text to Roboto Mono, for hex and raw values. [supporting] is one line
 * below. When [error] is true, the supporting line gets a filled icon and heavier text, never red:
 * the frozen language has no severity colour on text.
 */
@Composable
fun NjField(
    value: String,
    onValueChange: (String) -> Unit,
    modifier: Modifier = Modifier,
    label: String? = null,
    placeholder: String? = null,
    supporting: String? = null,
    error: Boolean = false,
    mono: Boolean = false,
    enabled: Boolean = true,
    singleLine: Boolean = true,
    keyboardOptions: KeyboardOptions = KeyboardOptions.Default,
    keyboardActions: KeyboardActions = KeyboardActions.Default,
    trailing: (@Composable () -> Unit)? = null,
) {
    val colors = NjMastTheme.colors
    val type = NjMastTheme.type
    val textStyle = (if (mono) type.mono else type.body).copy(color = colors.text1)
    Column(
        modifier = modifier.fillMaxWidth().alpha(if (enabled) 1f else FIELD_DISABLED_ALPHA),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        if (!label.isNullOrBlank()) {
            Text(text = label, style = type.sectionAside, color = colors.text2, modifier = Modifier.padding(horizontal = 4.dp))
        }
        // The value and callback form keeps one source of truth in the caller's state. The state
        // form needs a new parameter list on every caller.
        @Suppress("DEPRECATION")
        BasicTextField(
            value = value,
            onValueChange = onValueChange,
            enabled = enabled,
            singleLine = singleLine,
            textStyle = textStyle,
            cursorBrush = SolidColor(colors.primary),
            keyboardOptions = keyboardOptions,
            keyboardActions = keyboardActions,
            modifier = Modifier.fillMaxWidth().then(
                if (label.isNullOrBlank()) Modifier else Modifier.semantics { contentDescription = label },
            ),
            decorationBox = { inner ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(NjMastTheme.shapes.field)
                        .background(colors.surface2)
                        .heightIn(min = 56.dp)
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Box(modifier = Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                        if (value.isEmpty() && !placeholder.isNullOrBlank()) {
                            Text(text = placeholder, style = textStyle, color = colors.text3)
                        }
                        inner()
                    }
                    trailing?.invoke()
                }
            },
        )
        if (!supporting.isNullOrBlank()) {
            Row(
                modifier = Modifier.padding(horizontal = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                if (error) {
                    NjSymbol(
                        name = "error",
                        contentDescription = null,
                        color = colors.text1,
                        size = 16.dp,
                        style = NjSymbolStyle.Active,
                    )
                }
                Text(
                    text = supporting,
                    style = if (error) type.tag else type.sub,
                    color = if (error) colors.text1 else colors.text3,
                )
            }
        }
    }
}
