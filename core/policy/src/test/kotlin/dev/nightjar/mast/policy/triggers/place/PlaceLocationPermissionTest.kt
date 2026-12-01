package dev.nightjar.mast.policy.triggers.place

import android.Manifest
import android.location.LocationManager
import kotlinx.coroutines.test.runTest
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import kotlin.test.assertFailsWith

@RunWith(RobolectricTestRunner::class)
class PlaceLocationPermissionTest {

    @Test
    fun noLocationPermissionMeansNoFixAndASecurityException() = runTest {
        val app = RuntimeEnvironment.getApplication()
        shadowOf(app).denyPermissions(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
        shadowOf(app.getSystemService(LocationManager::class.java)).setProviderEnabled(LocationManager.GPS_PROVIDER, true)
        val source = AndroidPlaceLocationSource(app)

        assertFailsWith<SecurityException> { source.currentFix(timeoutMs = 100L) }
    }

    @Test
    fun noLocationPermissionMeansNoProximityAlert() = runTest {
        val app = RuntimeEnvironment.getApplication()
        shadowOf(app).denyPermissions(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
        val source = AndroidPlaceProximitySource(app)

        assertFailsWith<SecurityException> { source.transitions(listOf(place())).collect { } }
    }
}
