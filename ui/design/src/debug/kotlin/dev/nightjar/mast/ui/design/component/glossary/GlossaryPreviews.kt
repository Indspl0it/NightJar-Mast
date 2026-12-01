package dev.nightjar.mast.ui.design.component.glossary

import android.content.res.Configuration
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Row
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.tooling.preview.Preview
import dev.nightjar.mast.ui.design.theme.NjMastTheme

/* Previews of inline glossary terms, dark and light, at the 390 dp design width. */

private const val PREVIEW_WIDTH = 390

@Composable
private fun GlossaryPreviewHost(dark: Boolean) {
    NjMastTheme(dark = dark) {
        Row(modifier = Modifier.background(NjMastTheme.colors.bg)) {
            GlossaryTerm(GlossaryEntry.MCC)
            GlossaryTerm(GlossaryEntry.ARFCN)
            GlossaryTerm(GlossaryEntry.SC0)
            GlossaryTerm(GlossaryEntry.A5, text = "A5/1")
        }
    }
}

@Preview(name = "Glossary terms, dark", widthDp = PREVIEW_WIDTH, uiMode = Configuration.UI_MODE_NIGHT_YES)
@Composable
private fun GlossaryTermsDarkPreview() = GlossaryPreviewHost(dark = true)

@Preview(name = "Glossary terms, light", widthDp = PREVIEW_WIDTH)
@Composable
private fun GlossaryTermsLightPreview() = GlossaryPreviewHost(dark = false)

@Preview(name = "Glossary terms, 200 % font", widthDp = PREVIEW_WIDTH, fontScale = 2f)
@Composable
private fun GlossaryTermsLargeFontPreview() = GlossaryPreviewHost(dark = true)
