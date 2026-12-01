package dev.nightjar.mast.app.wiring.radioactions

import com.google.common.truth.Truth.assertThat
import org.junit.Test
import java.io.File

class ModemRestartWakeReceiverTest {

    @Test
    fun `root, the system and the app itself may send the wake`() {
        val own = 10_234
        assertThat(ModemRestartWakeReceiver.isTrustedSender(0, own)).isTrue()
        assertThat(ModemRestartWakeReceiver.isTrustedSender(1000, own)).isTrue()
        assertThat(ModemRestartWakeReceiver.isTrustedSender(own, own)).isTrue()
    }

    @Test
    fun `another app may not send the wake`() {
        assertThat(ModemRestartWakeReceiver.isTrustedSender(10_999, 10_234)).isFalse()
        // The shell user is not the root bridge.
        assertThat(ModemRestartWakeReceiver.isTrustedSender(2000, 10_234)).isFalse()
    }

    @Test
    fun `a sender that Android does not name is left to the export flag`() {
        assertThat(ModemRestartWakeReceiver.isTrustedSender(-1, 10_234)).isTrue()
    }

    @Test
    fun `the action is the one that the bridge broadcasts`() {
        // The bridge has the same text in its fixed wake command (`MAST_WAKE_ACTION`).
        assertThat(ModemRestartWakeReceiver.ACTION_MODEM_RESTARTED)
            .isEqualTo("dev.nightjar.mast.action.MODEM_RESTARTED")
    }

    @Test
    fun `the manifest declares the receiver not exported`() {
        val manifest = listOf("src/main/AndroidManifest.xml", "app/src/main/AndroidManifest.xml")
            .map { File(it) }
            .first { it.isFile }
            .readText()
        val at = manifest.indexOf("ModemRestartWakeReceiver")
        assertThat(at).isGreaterThan(0)
        val tag = manifest.substring(at, manifest.indexOf("/>", at))
        assertThat(tag).contains("android:exported=\"false\"")
        assertThat(tag).doesNotContain("intent-filter")
    }
}
