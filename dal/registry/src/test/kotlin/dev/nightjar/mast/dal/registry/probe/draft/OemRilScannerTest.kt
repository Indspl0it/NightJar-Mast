package dev.nightjar.mast.dal.registry.probe.draft

import com.google.common.truth.Truth.assertThat
import org.junit.Test

class OemRilScannerTest {

    @Test
    fun `vendor radio services and OEM hook interfaces are found in the service list and VINTF`() {
        val surface = OemRilScanner.scan(DraftFixtures.SERVICE_LINES, DraftFixtures.VINTF)

        assertThat(surface.rilServices).containsExactly(
            "vendor.qti.hardware.radio.ims",
            "vendor.qti.hardware.radio.qcrilhook.IQtiOemHook/oemhook0",
            "vendor.testmaker.hardware.radio.IRadioExt/slot1",
        ).inOrder()
        assertThat(surface.oemHookInterfaces).containsExactly(
            "extphone",
            "org.codeaurora.internal.IExtTelephony",
            "vendor.qti.hardware.radio.qcrilhook.IQtiOemHook",
            "vendor.qti.hardware.radio.qcrilhook.IQtiOemHook/oemhook0",
        ).inOrder()
        assertThat(surface.serviceListRead).isTrue()
        assertThat(surface.vintfRead).isTrue()
        assertThat(surface.dropped).isEqualTo(0)
    }

    @Test
    fun `the standard radio HAL and plain framework services are not OEM surface`() {
        val surface = OemRilScanner.scan(
            listOf("1\tphone: [com.android.internal.telephony.ITelephony]"),
            listOf(VintfHal("android.hardware.radio", listOf("IRadio/slot1"))),
        )

        assertThat(surface.rilServices).isEmpty()
        assertThat(surface.oemHookInterfaces).isEmpty()
    }

    @Test
    fun `a VINTF hook HAL lists each interface with its package`() {
        val surface = OemRilScanner.scan(
            null,
            listOf(
                VintfHal("vendor.qti.hardware.radio.qcrilhook", listOf("IQtiOemHook/oemhook0", "IQtiOemHook/oemhook1")),
            ),
        )

        assertThat(surface.oemHookInterfaces).containsExactly(
            "vendor.qti.hardware.radio.qcrilhook::IQtiOemHook/oemhook0",
            "vendor.qti.hardware.radio.qcrilhook::IQtiOemHook/oemhook1",
        )
        assertThat(surface.serviceListRead).isFalse()
    }

    @Test
    fun `no answer from either source is recorded as unread`() {
        val surface = OemRilScanner.scan(null, null)

        assertThat(surface.serviceListRead).isFalse()
        assertThat(surface.vintfRead).isFalse()
        assertThat(surface.rilServices).isEmpty()
    }

    @Test
    fun `names with a long digit run or odd characters are dropped and counted`() {
        val surface = OemRilScanner.scan(
            listOf(
                "0\tvendor.radio.slot0123456789012: [vendor.radio.IRadio]",
                "1\tvendor.ril.x\u0001: [vendor.ril.IRil]",
            ),
            null,
        )

        assertThat(surface.dropped).isEqualTo(2)
        assertThat(surface.rilServices).isEmpty()
    }

    @Test
    fun `the name lists are bounded`() {
        val lines = (0 until OemRilScanner.MAX_NAMES + 5).map { "$it\tvendor.radio.svc_$it: []" }

        val surface = OemRilScanner.scan(lines, null)

        assertThat(surface.rilServices).hasSize(OemRilScanner.MAX_NAMES)
        assertThat(surface.dropped).isEqualTo(5)
    }

    @Test
    fun `service lines parse with or without an interface`() {
        assertThat(OemRilScanner.parseServiceLine("3\textphone: [org.codeaurora.internal.IExtTelephony]"))
            .isEqualTo("extphone" to "org.codeaurora.internal.IExtTelephony")
        assertThat(OemRilScanner.parseServiceLine("4\tvendor.radio.x: []")).isEqualTo("vendor.radio.x" to null)
        assertThat(OemRilScanner.parseServiceLine("Found 12 services:")).isNull()
        assertThat(OemRilScanner.parseServiceLine("no colon here")).isNull()
        assertThat(OemRilScanner.parseServiceLine("")).isNull()
    }
}
