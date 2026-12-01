package dev.nightjar.mast.app.wiring.monitoring

import android.app.Application
import android.app.Service
import android.content.Intent
import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.alerts.channel.AlertChannelId
import dev.nightjar.mast.alerts.system.NoticeIds
import dev.nightjar.mast.alerts.system.NoticeKey
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File

/**
 * The service on Robolectric. The test application is not the Hilt application, so the service
 * cannot read its dependencies. It must still enter the foreground, with the monitoring notice ID
 * and a notice on the monitoring channel, or Android would end the app.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class MonitoringServiceTest {

    @Test
    fun `the service enters the foreground when it is created`() {
        val controller = Robolectric.buildService(MonitoringService::class.java).create()
        val shadow = shadowOf(controller.get())
        assertThat(shadow.lastForegroundNotificationId).isEqualTo(NoticeIds.notificationId(NoticeKey.Monitoring))
        assertThat(shadow.lastForegroundNotification.channelId).isEqualTo(AlertChannelId.MONITORING)
        assertThat(shadow.isLastForegroundNotificationAttached).isTrue()
    }

    @Test
    fun `a start command enters the foreground again and is sticky`() {
        val controller = Robolectric.buildService(MonitoringService::class.java).create()
        val result = controller.get().onStartCommand(Intent(), 0, 1)
        assertThat(result).isEqualTo(Service.START_STICKY)
        assertThat(shadowOf(controller.get()).lastForegroundNotificationId)
            .isEqualTo(NoticeIds.notificationId(NoticeKey.Monitoring))
    }

    @Test
    fun `the end of the service without its dependencies does not crash`() {
        // Without the Hilt graph the stop report is skipped; with it the controller hears the end.
        val controller = Robolectric.buildService(MonitoringService::class.java).create()
        controller.destroy()
        assertThat(shadowOf(controller.get()).isStoppedBySelf).isFalse()
    }

    @Test
    fun `the service cannot be bound`() {
        val controller = Robolectric.buildService(MonitoringService::class.java).create()
        assertThat(controller.get().onBind(Intent())).isNull()
    }

    @Test
    fun `the manifest declares the service not exported with the special use type`() {
        val manifest = listOf("src/main/AndroidManifest.xml", "app/src/main/AndroidManifest.xml")
            .map { File(it) }
            .first { it.isFile }
            .readText()
        val at = manifest.indexOf("MonitoringService")
        assertThat(at).isGreaterThan(0)
        val tag = manifest.substring(at, manifest.indexOf("</service>", at))
        assertThat(tag).contains("android:exported=\"false\"")
        assertThat(tag).contains("android:foregroundServiceType=\"specialUse\"")
        assertThat(tag).contains("android.app.PROPERTY_SPECIAL_USE_FGS_SUBTYPE")
        assertThat(manifest).contains("android.permission.FOREGROUND_SERVICE_SPECIAL_USE")
    }
}
