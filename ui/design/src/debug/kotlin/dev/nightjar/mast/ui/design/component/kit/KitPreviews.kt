package dev.nightjar.mast.ui.design.component.kit

import android.content.res.Configuration
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.tooling.preview.Preview
import dev.nightjar.mast.ui.design.theme.NjMastTheme

/* Previews of every kit primitive, dark and light, at the 390 dp design width. */

private const val PREVIEW_WIDTH = 390

@Composable
private fun KitPreviewHost(dark: Boolean, content: @Composable () -> Unit) {
    NjMastTheme(dark = dark) {
        Box(
            modifier = Modifier
                .background(NjMastTheme.colors.bg)
                .padding(NjMastTheme.spacing.screenSide),
        ) { content() }
    }
}

@Preview(name = "Top bar dark", widthDp = PREVIEW_WIDTH, uiMode = Configuration.UI_MODE_NIGHT_YES)
@Composable
private fun TopBarDarkPreview() = KitPreviewHost(dark = true) { SampleTopBars() }

@Preview(name = "Top bar light", widthDp = PREVIEW_WIDTH)
@Composable
private fun TopBarLightPreview() = KitPreviewHost(dark = false) { SampleTopBars() }

@Preview(name = "Nav bar dark", widthDp = PREVIEW_WIDTH, uiMode = Configuration.UI_MODE_NIGHT_YES)
@Composable
private fun NavBarDarkPreview() = KitPreviewHost(dark = true) { SampleNavBar() }

@Preview(name = "Nav bar light", widthDp = PREVIEW_WIDTH)
@Composable
private fun NavBarLightPreview() = KitPreviewHost(dark = false) { SampleNavBar() }

@Preview(name = "Rows dark", widthDp = PREVIEW_WIDTH, uiMode = Configuration.UI_MODE_NIGHT_YES)
@Composable
private fun RowsDarkPreview() = KitPreviewHost(dark = true) { SampleRows() }

@Preview(name = "Rows light", widthDp = PREVIEW_WIDTH)
@Composable
private fun RowsLightPreview() = KitPreviewHost(dark = false) { SampleRows() }

@Preview(name = "Section and card dark", widthDp = PREVIEW_WIDTH, uiMode = Configuration.UI_MODE_NIGHT_YES)
@Composable
private fun SectionCardDarkPreview() = KitPreviewHost(dark = true) { SampleSectionAndCard() }

@Preview(name = "Section and card light", widthDp = PREVIEW_WIDTH)
@Composable
private fun SectionCardLightPreview() = KitPreviewHost(dark = false) { SampleSectionAndCard() }

@Preview(name = "Segmented and chips dark", widthDp = PREVIEW_WIDTH, uiMode = Configuration.UI_MODE_NIGHT_YES)
@Composable
private fun SegmentedChipsDarkPreview() = KitPreviewHost(dark = true) { SampleSegmentedAndChips() }

@Preview(name = "Segmented and chips light", widthDp = PREVIEW_WIDTH)
@Composable
private fun SegmentedChipsLightPreview() = KitPreviewHost(dark = false) { SampleSegmentedAndChips() }

@Preview(name = "Tags dark", widthDp = PREVIEW_WIDTH, uiMode = Configuration.UI_MODE_NIGHT_YES)
@Composable
private fun TagsDarkPreview() = KitPreviewHost(dark = true) { SampleTags() }

@Preview(name = "Tags light", widthDp = PREVIEW_WIDTH)
@Composable
private fun TagsLightPreview() = KitPreviewHost(dark = false) { SampleTags() }

@Preview(name = "Buttons and switches dark", widthDp = PREVIEW_WIDTH, uiMode = Configuration.UI_MODE_NIGHT_YES)
@Composable
private fun ButtonsSwitchesDarkPreview() = KitPreviewHost(dark = true) { SampleButtonsAndSwitches() }

@Preview(name = "Buttons and switches light", widthDp = PREVIEW_WIDTH)
@Composable
private fun ButtonsSwitchesLightPreview() = KitPreviewHost(dark = false) { SampleButtonsAndSwitches() }

@Preview(name = "Disclosure dark", widthDp = PREVIEW_WIDTH, uiMode = Configuration.UI_MODE_NIGHT_YES)
@Composable
private fun DisclosureDarkPreview() = KitPreviewHost(dark = true) { SampleDisclosure(expanded = true) }

@Preview(name = "Disclosure light", widthDp = PREVIEW_WIDTH)
@Composable
private fun DisclosureLightPreview() = KitPreviewHost(dark = false) { SampleDisclosure(expanded = false) }

@Preview(name = "Sheet dark", widthDp = PREVIEW_WIDTH, uiMode = Configuration.UI_MODE_NIGHT_YES)
@Composable
private fun SheetDarkPreview() = KitPreviewHost(dark = true) { SampleSheet() }

@Preview(name = "Sheet light", widthDp = PREVIEW_WIDTH)
@Composable
private fun SheetLightPreview() = KitPreviewHost(dark = false) { SampleSheet() }

@Preview(name = "Data dark", widthDp = PREVIEW_WIDTH, uiMode = Configuration.UI_MODE_NIGHT_YES)
@Composable
private fun DataDarkPreview() = KitPreviewHost(dark = true) { SampleData() }

@Preview(name = "Data light", widthDp = PREVIEW_WIDTH)
@Composable
private fun DataLightPreview() = KitPreviewHost(dark = false) { SampleData() }

@Preview(name = "Snackbar dark", widthDp = PREVIEW_WIDTH, uiMode = Configuration.UI_MODE_NIGHT_YES)
@Composable
private fun SnackbarDarkPreview() = KitPreviewHost(dark = true) { SampleSnackbar() }

@Preview(name = "Snackbar light", widthDp = PREVIEW_WIDTH)
@Composable
private fun SnackbarLightPreview() = KitPreviewHost(dark = false) { SampleSnackbar() }
