package dev.nightjar.mast.backend.aosp.inputs

import dev.nightjar.mast.backend.aosp.nfw.EventStamper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeoutOrNull
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.Source
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import kotlin.test.assertEquals
import kotlin.test.assertNull

@RunWith(RobolectricTestRunner::class)
class ImsRegistrationPermissionTest {

    private var seq = 0L
    private val stamper = EventStamper(Source.SOURCE_FW, { ++seq }, { 5_000_000_000L }, { 1_000L })

    @Test
    fun withoutThePreciseStatePermissionTheRegistrationGivesNoEventAndStaysOpen() = runTest {
        val app = RuntimeEnvironment.getApplication()
        shadowOf(app).denyPermissions(PRECISE_PHONE_STATE)
        val inputs = AndroidFrameworkInputs(app, stamper, Dispatchers.Unconfined)

        val events = mutableListOf<NormalizedEvent>()
        // The stream waits for the next start. If it ended, the collection would return a list.
        val ended = withTimeoutOrNull(WAIT_MS) { inputs.imsOf(subId = 1, slot = 0).toList(events) }

        assertNull(ended, "The stream must not end: the provider would restart it.")
        assertEquals(0, events.size)
    }

    private companion object {
        const val WAIT_MS = 200L
        const val PRECISE_PHONE_STATE = "android.permission.READ_PRECISE_PHONE_STATE"
    }
}
