package dev.nightjar.mast.ui.design.component.protect

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

/*
 * Sample content of the protect components for the TalkBack tests, taken from the design Protect and Map screens.
 * Labels the components own come from strings_protect_components.xml.
 */

@Composable
internal fun SampleLevels(level: ProtectLevel? = ProtectLevel.Guard) {
    LevelSegment(level = level, onSelect = {})
}

@Composable
internal fun SampleTowerPins() {
    Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(24.dp)) {
            TowerPin(kind = TowerPinKind.Known, label = "Home cell")
            TowerPin(kind = TowerPinKind.New, label = "Market Street")
            TowerPin(kind = TowerPinKind.Alert)
        }
    }
}
