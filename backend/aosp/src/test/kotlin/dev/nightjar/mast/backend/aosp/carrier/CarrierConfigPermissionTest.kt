package dev.nightjar.mast.backend.aosp.carrier

import android.Manifest
import dev.nightjar.mast.backend.aosp.nfw.HookFreeAccess
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import kotlin.test.assertEquals

@RunWith(RobolectricTestRunner::class)
class CarrierConfigPermissionTest {

    @Test
    fun withoutThePhoneStatePermissionTheConfigIsNotExposedAndGivesNoUpdate() = runTest {
        val app = RuntimeEnvironment.getApplication()
        shadowOf(app).denyPermissions(Manifest.permission.READ_PHONE_STATE)
        val source = AndroidCarrierConfigSource(app)

        assertEquals(HookFreeAccess.NOT_EXPOSED, source.probe())
        assertEquals(emptyList(), source.updates().toList())
    }
}
