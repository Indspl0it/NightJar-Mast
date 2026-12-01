package dev.nightjar.mast.ui.map.ui

import androidx.compose.runtime.saveable.SaverScope
import androidx.compose.runtime.snapshots.Snapshot
import com.google.common.truth.Truth.assertThat
import org.junit.Test

class MapCameraStateTest {
    private val saverScope = SaverScope { true }

    @Test
    fun theCameraIsUnsetUntilTheFirstFit() {
        assertThat(MapCameraState().camera).isNull()
    }

    @Test
    fun setMovesTheCamera() {
        val state = MapCameraState()
        state.set(ViewCamera(10.0, 70.0, 15))
        assertThat(state.camera).isEqualTo(ViewCamera(10.0, 70.0, 15))
    }

    @Test
    fun aZoomStepKeepsThePosition() {
        val state = MapCameraState(10.0, 70.0, 14)
        val now = checkNotNull(state.camera)
        state.set(now.copy(zoom = MapZoom.clamp(now.zoom + 1)))
        assertThat(state.camera).isEqualTo(ViewCamera(10.0, 70.0, 15))
    }

    @Test
    fun theZoomButtonsStopAtTheEndsOfTheRange() {
        assertThat(MapZoom.clamp(MapZoom.MAX + 1)).isEqualTo(MapZoom.MAX)
        assertThat(MapZoom.clamp(MapZoom.MIN - 1)).isEqualTo(MapZoom.MIN)
    }

    @Test
    fun anEqualCameraWritesNoStateValue() {
        val state = MapCameraState(10.0, 70.0, 14)
        var applied = false
        val handle = Snapshot.registerApplyObserver { _, _ -> applied = true }
        try {
            Snapshot.withMutableSnapshot { state.set(ViewCamera(10.0, 70.0, 14)) }
        } finally {
            handle.dispose()
        }
        assertThat(applied).isFalse()
    }

    @Test
    fun theSaverKeepsTheCameraAndTheUnsetState() {
        with(MapCameraState.Saver) {
            val set = restore(saverScope.save(MapCameraState(10.0, 70.0, 16))!!)
            assertThat(set?.camera).isEqualTo(ViewCamera(10.0, 70.0, 16))
            val unset = restore(saverScope.save(MapCameraState())!!)
            assertThat(unset?.camera).isNull()
        }
    }
}
