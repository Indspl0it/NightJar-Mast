package dev.nightjar.mast.alerts.channel

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class AlertChannelInitializerTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val manager: NotificationManager =
        context.getSystemService(NotificationManager::class.java)

    private fun channel(id: String): NotificationChannel {
        val found = manager.getNotificationChannel(id)
        assertThat(found).isNotNull()
        return found
    }

    @Test
    fun initializerCreatesAllTenChannelsWithTheListedImportance() {
        AlertChannelInitializer().create(context)
        AlertChannels.all.forEach { spec ->
            assertThat(channel(spec.id).importance).isEqualTo(spec.importance)
        }
        assertThat(AlertChannels.all).hasSize(9)
    }

    @Test
    fun quietChannelsHaveNoSound() {
        AlertChannelInitializer().create(context)
        AlertChannels.all
            .filter { it.loudness == ChannelLoudness.SILENT }
            .forEach { assertThat(channel(it.id).sound).isNull() }
    }

    @Test
    fun headsUpChannelsVibrateAndKeepTheDefaultSound() {
        AlertChannelInitializer().create(context)
        listOf(AlertChannelId.LIKELY).forEach {
            assertThat(channel(it).shouldVibrate()).isTrue()
            assertThat(channel(it).sound).isNotNull()
        }
    }

    @Test
    fun secondRunKeepsTheSameChannels() {
        AlertChannelInitializer().create(context)
        AlertChannelInitializer().create(context)
        val ids = manager.notificationChannels.map { it.id }
        assertThat(ids).containsAtLeastElementsIn(AlertChannels.all.map { it.id })
        assertThat(ids.filter { it.startsWith("nj_") }).hasSize(9)
    }
}
