package dev.nightjar.mast.ui.map.location

import android.Manifest
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertNull

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class LocationSourcePermissionTest {

    private fun deniedSource(): AndroidLocationSource {
        val app = RuntimeEnvironment.getApplication()
        shadowOf(app).denyPermissions(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
        return AndroidLocationSource(app)
    }

    @Test
    fun withoutLocationPermissionThereIsNoLastFix() {
        assertNull(deniedSource().lastFix())
    }

    @Test
    fun withoutLocationPermissionNoFixesAndNoSatelliteStatusComeAndTheFlowsEnd() = runTest {
        val source = deniedSource()

        assertEquals(emptyList(), source.fixes().toList())
        assertEquals(emptyList(), source.searching().toList())
    }
}
