package dev.nightjar.mast.ui.map.basemap

import android.Manifest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class NetworkStatusPermissionTest {

    @Test
    fun withoutTheNetworkStatePermissionTheScreenDoesNotClaimNoConnection() = runTest {
        val app = RuntimeEnvironment.getApplication()
        shadowOf(app).denyPermissions(Manifest.permission.ACCESS_NETWORK_STATE)

        // The state is unknown, so the first value is "online": the screen must not say "no connection".
        assertTrue(AndroidNetworkStatus(app).online.first())
    }
}
