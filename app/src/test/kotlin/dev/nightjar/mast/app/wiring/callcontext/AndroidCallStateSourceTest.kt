package dev.nightjar.mast.app.wiring.callcontext

import android.Manifest
import android.app.Application
import android.telephony.SubscriptionManager
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSubscriptionManager.SubscriptionInfoBuilder

/**
 * The SIM list needs the phone state permission. Without it, or when the framework refuses the read,
 * the call state of each SIM is unknown: the source gives no reading for it. It never crashes.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AndroidCallStateSourceTest {
    private val app: Application = ApplicationProvider.getApplicationContext()

    @Test
    fun `a registration without the phone state permission throws a security exception`() {
        shadowOf(app).denyPermissions(Manifest.permission.READ_PHONE_STATE)

        val thrown = runCatching { AndroidCallStateSource(app).register { _, _ -> } }.exceptionOrNull()

        assertThat(thrown).isInstanceOf(SecurityException::class.java)
    }

    @Test
    fun `a SIM whose list can no longer be read gets no reading and nothing crashes`() {
        shadowOf(app).grantPermissions(Manifest.permission.READ_PHONE_STATE)
        val subscriptions = shadowOf(app.getSystemService(SubscriptionManager::class.java))
        subscriptions.setActiveSubscriptionInfos(SubscriptionInfoBuilder.newBuilder().setId(SUB_ID).buildSubscriptionInfo())
        val readings = CopyOnWriteArrayList<Pair<Int, CallState?>>()
        val unknown = CountDownLatch(1)
        val registration = AndroidCallStateSource(app).register { key, state ->
            readings += key to state
            if (key == SUB_ID && state == null) unknown.countDown()
        }
        try {
            // The permission goes away. The next change of the SIMs cannot read the list.
            shadowOf(app).denyPermissions(Manifest.permission.READ_PHONE_STATE)
            subscriptions.setActiveSubscriptionInfos()

            assertThat(unknown.await(WAIT_SECONDS, TimeUnit.SECONDS)).isTrue()
            assertThat(readings).contains(SUB_ID to null)
        } finally {
            registration.close()
        }
    }

    private companion object {
        const val SUB_ID: Int = 5
        const val WAIT_SECONDS: Long = 5L
    }
}
