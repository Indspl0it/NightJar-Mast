package dev.nightjar.mast.ui.design.theme

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.nightjar.mast.ui.design.budget.pixel.assertSeverityPixels
import dev.nightjar.mast.ui.design.test.DesignFixtures
import dev.nightjar.mast.ui.design.test.MockupData
import dev.nightjar.mast.ui.design.test.NjScreenshotRule
import dev.nightjar.mast.ui.design.test.ScreenshotVariant
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * The token gallery: one tall screen that uses every token of the design language the way the kit
 * mockups do. It holds the header card with its one severity badge, a grouped list of SIM rows with
 * their 60-minute bars, the checks grid, the connected button group, buttons, chips, tags, a field,
 * a code box and a sheet. It is test content built from tokens only, so it also proves that the
 * tokens alone are enough to draw the kit.
 *
 * The phone-size tests also run the severity pixel check: the gallery holds exactly one severity mark.
 * The small phone and tablet tests record the same gallery at those sizes, dark and light.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [DesignFixtures.SDK], qualifiers = DesignFixtures.QUALIFIERS)
class TokenGalleryScreenshotTest {

    @get:Rule
    val screenshots = NjScreenshotRule()

    private val composeRule get() = screenshots.compose

    @Test
    fun galleryDarkHoldsOneSeverityMark() {
        screenshots.njScreenshot("token_gallery_dark", variants = listOf(ScreenshotVariant.DEFAULT), tall = true) {
            TokenGallery()
        }
        composeRule.assertSeverityPixels(dark = true, maxMarks = ONE_MARK)
    }

    @Test
    fun galleryLightHoldsOneSeverityMark() {
        val light = ScreenshotVariant(dark = false, fontScale = 1f, rtl = false)
        screenshots.njScreenshot("token_gallery_light", variants = listOf(light), tall = true) { TokenGallery() }
        composeRule.assertSeverityPixels(dark = false, maxMarks = ONE_MARK)
    }

    @Test
    @Config(sdk = [DesignFixtures.SDK], qualifiers = DesignFixtures.SMALL_PHONE_QUALIFIERS)
    fun gallerySmallPhone() {
        screenshots.njScreenshot("token_gallery_small", width = DesignFixtures.SMALL_PHONE.width, tall = true) {
            TokenGallery()
        }
    }

    @Test
    @Config(sdk = [DesignFixtures.SDK], qualifiers = DesignFixtures.TABLET_QUALIFIERS)
    fun galleryTablet() {
        screenshots.njScreenshot("token_gallery_tablet", width = DesignFixtures.TABLET.width, tall = true) {
            TokenGallery()
        }
    }

    private companion object {
        const val ONE_MARK = 1
    }
}

private val SAMPLE_BARS: List<Float> = List(60) { i -> ((i * 37) % 29 + 8) / 40f }

@Composable
private fun TokenGallery() {
    val c = NjMastTheme.colors
    val sp = NjMastTheme.spacing
    val s = NjMastTheme.shapes
    Column(
        modifier = Modifier.fillMaxWidth().padding(sp.screenSide),
        verticalArrangement = Arrangement.spacedBy(sp.screenGap),
    ) {
        HeaderCard()
        SectionLabel("SIMs", "2 SIMs")
        Column(verticalArrangement = Arrangement.spacedBy(sp.groupedListGap)) {
            SimRow(
                shape = s.groupedFirst,
                name = "SIM 1 · ${MockupData.SIM1_CARRIER}",
                net = "5G",
                netColor = c.net5G,
                value = "${MockupData.SIM1_DBM}",
                quality = "Good",
            )
            SimRow(
                shape = s.groupedLast,
                name = "SIM 2 · ${MockupData.SIM2_CARRIER}",
                net = "4G",
                netColor = c.net4G,
                value = "${MockupData.SIM2_DBM}",
                quality = "Fair",
            )
        }
        SectionLabel("Checks", "8 of 9 live")
        ChecksGrid()
        SectionLabel("Last 7 days", "Timeline")
        SegmentedSample()
        ButtonsSample()
        ChipsSample()
        FieldAndCodeSample()
        SheetSample()
    }
}

@Composable
private fun HeaderCard() {
    val c = NjMastTheme.colors
    val t = NjMastTheme.type
    val s = NjMastTheme.shapes
    val z = NjMastTheme.sizes
    Row(
        modifier = Modifier.fillMaxWidth().background(c.surface1, s.card).padding(horizontal = 18.dp, vertical = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        // The one severity mark of the screen: the header badge, the verdict hue at 16% with a filled glyph.
        Box(
            modifier = Modifier
                .size(z.heroBadge)
                .background(c.verdictBad.copy(alpha = BADGE_TINT_ALPHA), CircleShape)
                .semantics {
                    role = Role.Image
                    contentDescription = "Threat mark"
                },
            contentAlignment = Alignment.Center,
        ) {
            Box(Modifier.size(z.heroBadgeIcon / 2).background(c.verdictBad, CircleShape))
        }
        Column(Modifier.weight(1f)) {
            Text("Threat", style = t.heroTitle, color = c.text1)
            Text("SIM 1 · encryption off ${MockupData.CHECKED_AT}", style = t.rowSub, color = c.text2)
        }
        Box(
            modifier = Modifier
                .heightIn(min = 40.dp)
                .background(c.primaryContainer, s.pill)
                .clickable(role = Role.Button) {}
                .padding(horizontal = 18.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text("Open", style = t.button, color = c.primary)
        }
    }
}

@Composable
private fun SectionLabel(title: String, aside: String) {
    val c = NjMastTheme.colors
    val t = NjMastTheme.type
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text(title, style = t.section, color = c.text1)
        Text(aside, style = t.sectionAside, color = c.text3)
    }
}

@Composable
private fun NetChip(label: String, color: Color) {
    val t = NjMastTheme.type
    val s = NjMastTheme.shapes
    Text(
        text = label,
        style = t.netType,
        color = color,
        modifier = Modifier
            .background(color.copy(alpha = NET_CHIP_ALPHA), s.netTypeChip)
            .padding(horizontal = 10.dp, vertical = 3.dp),
    )
}

@Composable
private fun SimRow(shape: Shape, name: String, net: String, netColor: Color, value: String, quality: String) {
    val c = NjMastTheme.colors
    val t = NjMastTheme.type
    val z = NjMastTheme.sizes
    Column(Modifier.fillMaxWidth().background(c.surface1, shape).padding(horizontal = 16.dp, vertical = 14.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(name, style = t.cardTitle, color = c.text1)
            NetChip(net, netColor)
        }
        Row(
            modifier = Modifier.fillMaxWidth().padding(top = 14.dp),
            verticalAlignment = Alignment.Bottom,
            horizontalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Column(Modifier.width(z.simValueColumn)) {
                Text(value, style = t.simValue, color = c.text1)
                Text("dBm · $quality", style = t.rowSub, color = c.text3)
            }
            Column(Modifier.weight(1f)) {
                Canvas(Modifier.fillMaxWidth().height(40.dp)) {
                    val gap = 2.dp.toPx()
                    val barWidth = (size.width - gap * (SAMPLE_BARS.size - 1)) / SAMPLE_BARS.size
                    SAMPLE_BARS.forEachIndexed { i, v ->
                        val h = size.height * v
                        drawRoundRect(
                            color = netColor,
                            topLeft = Offset(i * (barWidth + gap), size.height - h),
                            size = Size(barWidth, h),
                            cornerRadius = CornerRadius(1.5.dp.toPx()),
                        )
                    }
                }
                Row(Modifier.fillMaxWidth().padding(top = 4.dp), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text("60 min", style = t.chartAxis, color = c.text4)
                    Text("now", style = t.chartAxis, color = c.text4)
                }
            }
        }
    }
}

@Composable
private fun ChecksGrid() {
    val sp = NjMastTheme.spacing
    Column(verticalArrangement = Arrangement.spacedBy(sp.checkGap)) {
        Row(horizontalArrangement = Arrangement.spacedBy(sp.checkGap)) {
            CheckTile("Encryption", Modifier.weight(1f), flagged = true)
            CheckTile("Network type", Modifier.weight(1f))
        }
        Row(horizontalArrangement = Arrangement.spacedBy(sp.checkGap)) {
            CheckTile("Identity requests", Modifier.weight(1f))
            CheckTile("Modem", Modifier.weight(1f), dimmed = true)
        }
    }
}

@Composable
private fun CheckTile(name: String, modifier: Modifier, flagged: Boolean = false, dimmed: Boolean = false) {
    val c = NjMastTheme.colors
    val t = NjMastTheme.type
    val s = NjMastTheme.shapes
    val z = NjMastTheme.sizes
    Row(
        modifier = modifier
            .heightIn(min = z.checkTileMin)
            .alpha(if (dimmed) DIMMED_ALPHA else 1f)
            .background(if (flagged) c.surface3 else c.surface1, s.listTile)
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(9.dp),
    ) {
        Box(Modifier.size(14.dp).background(if (flagged) c.text1 else c.text3, CircleShape))
        Text(name, style = if (flagged) t.rowTitle else t.sub, color = c.text1)
    }
}

@Composable
private fun SegmentedSample() {
    val c = NjMastTheme.colors
    val t = NjMastTheme.type
    val s = NjMastTheme.shapes
    val z = NjMastTheme.sizes
    val sp = NjMastTheme.spacing
    val labels = listOf("Day", "7 days", "30 days")
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(sp.segmentGap)) {
        labels.forEachIndexed { i, label ->
            val on = i == 1
            val shape = when {
                on -> s.segmentSingle
                i == 0 -> s.segmentFirst
                i == labels.lastIndex -> s.segmentLast
                else -> s.segmentMiddle
            }
            Box(
                modifier = Modifier
                    .weight(1f)
                    .height(z.segmented)
                    .background(if (on) c.primaryContainer else c.surface2, shape),
                contentAlignment = Alignment.Center,
            ) {
                Text(label, style = t.chip, color = if (on) c.primary else c.text2)
            }
        }
    }
}

@Composable
private fun ButtonsSample() {
    val c = NjMastTheme.colors
    val t = NjMastTheme.type
    val s = NjMastTheme.shapes
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        PillButton("Block 2G", c.primary, c.onPrimary, s.pill)
        PillButton("Restore", c.surface3, c.text1, s.pill)
        Text(
            text = "Details",
            style = t.button,
            color = c.primary,
            modifier = Modifier.clickable(role = Role.Button) {}.padding(horizontal = 10.dp, vertical = 10.dp),
        )
    }
}

@Composable
private fun PillButton(label: String, fill: Color, ink: Color, shape: Shape) {
    val t = NjMastTheme.type
    Box(
        modifier = Modifier
            .heightIn(min = 40.dp)
            .background(fill, shape)
            .clickable(role = Role.Button) {}
            .padding(horizontal = 18.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(label, style = t.button, color = ink)
    }
}

@Composable
private fun ChipsSample() {
    val c = NjMastTheme.colors
    val t = NjMastTheme.type
    val s = NjMastTheme.shapes
    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(
            text = "All",
            style = t.chip,
            color = c.primary,
            modifier = Modifier.background(c.primaryContainer, s.chip).padding(horizontal = 14.dp, vertical = 6.dp),
        )
        Text(
            text = "Incidents",
            style = t.chip,
            color = c.text2,
            modifier = Modifier.background(c.surface2, s.chip).padding(horizontal = 14.dp, vertical = 6.dp),
        )
        Text(
            text = "Changes",
            style = t.chip,
            color = c.text2,
            modifier = Modifier.background(c.surface2, s.chip).padding(horizontal = 14.dp, vertical = 6.dp),
        )
        Text(
            text = "Known",
            style = t.tag,
            color = c.text2,
            modifier = Modifier.background(c.surface3, s.tag).padding(horizontal = 10.dp, vertical = 3.dp),
        )
    }
}

@Composable
private fun FieldAndCodeSample() {
    val c = NjMastTheme.colors
    val t = NjMastTheme.type
    val s = NjMastTheme.shapes
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Box(Modifier.fillMaxWidth().background(c.surface2, s.field).padding(horizontal = 16.dp, vertical = 14.dp)) {
            Text("Cell number", style = t.body, color = c.text3)
        }
        Column(Modifier.fillMaxWidth().background(c.surface2, s.codeBox).padding(14.dp)) {
            Text("14:02:11  cell ${MockupData.SIM1_CELL}  plmn ${MockupData.PLMN}", style = t.mono, color = c.text2)
            Text("14:02:12  cell ${MockupData.ATTACK_CELL}  cipher off", style = t.mono, color = c.text2)
        }
    }
}

@Composable
private fun SheetSample() {
    val c = NjMastTheme.colors
    val t = NjMastTheme.type
    val s = NjMastTheme.shapes
    val z = NjMastTheme.sizes
    Column(
        modifier = Modifier.fillMaxWidth().background(c.surface1, s.sheet).padding(16.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(Modifier.size(z.sheetHandle).background(c.text4, RoundedCornerShape(2.dp)))
        Spacer(Modifier.height(12.dp))
        Text("Lockdown", style = t.heroTitle, color = c.text1)
        Spacer(Modifier.height(8.dp))
        Box(Modifier.fillMaxWidth().background(c.surface2, s.card).padding(16.dp)) {
            Text("Blocks 2G and null encryption on both SIMs.", style = t.sub, color = c.text2)
        }
    }
}

private const val DIMMED_ALPHA = 0.7f
