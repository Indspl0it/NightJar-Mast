package dev.nightjar.mast.enforcement.mechanisms.rootbinder

import com.google.common.truth.Truth.assertThat
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException

class RootBinderWireTest {
    private val requests = listOf(
        RootBinderRequest.GetAllowedNetworkTypes(0, NetworkTypeReason.USER),
        RootBinderRequest.GetAllowedNetworkTypes(1, NetworkTypeReason.ENABLE_2G),
        RootBinderRequest.SetAllowedNetworkTypes(1, NetworkTypeReason.USER, 0b11011111101111111111L),
        RootBinderRequest.GetToggle(RootToggle.NULL_CIPHER_AND_INTEGRITY),
        RootBinderRequest.SetToggle(RootToggle.NULL_CIPHER_AND_INTEGRITY, enabled = false),
        RootBinderRequest.GetToggle(RootToggle.N1_MODE, slot = 0),
        RootBinderRequest.SetToggle(RootToggle.IMS_WIFI_CALLING, enabled = true, slot = 1),
    )

    @Test
    fun `every fixed request survives the wire unchanged`() {
        for ((index, request) in requests.withIndex()) {
            val id = index + 1L
            val bytes = RootBinderWire.encodeRequest(RootBinderCodec.wireOf(id, request))
            val wire = RootBinderWire.decodeRequest(bytes)

            assertThat(wire?.id).isEqualTo(id)
            assertThat(wire?.let(RootBinderCodec::requestOf)).isEqualTo(request)
        }
    }

    @Test
    fun `a response survives the wire unchanged`() {
        val responses = listOf(
            WireResponse(7L, RootBinderWire.STATUS_OK, longValue = 0b11011111101111111111L),
            WireResponse(8L, RootBinderWire.STATUS_OK, boolValue = false),
            WireResponse(9L, RootBinderWire.STATUS_API_THROWS, detail = "java.lang.SecurityException"),
            WireResponse(Long.MAX_VALUE, RootBinderWire.STATUS_NOT_ROOT),
        )
        for (response in responses) {
            assertThat(RootBinderWire.decodeResponse(RootBinderWire.encodeResponse(response))).isEqualTo(response)
        }
    }

    @Test
    fun `the request bytes are standard protobuf`() {
        val bytes = RootBinderWire.encodeRequest(WireRequest(1L, RootBinderWire.OP_GET_ALLOWED, slot = 1, reason = 0))

        // id=1, op=1, slot=1, reason=0: tags 0x08, 0x10, 0x18, 0x20.
        assertThat(bytes.map { it.toInt() }).containsExactly(0x08, 0x01, 0x10, 0x01, 0x18, 0x01, 0x20, 0x00)
            .inOrder()
    }

    @Test
    fun `broken messages are refused`() {
        val bad = listOf(
            byteArrayOf(),
            // No id.
            byteArrayOf(0x10, 0x01),
            // id 0.
            byteArrayOf(0x08, 0x00, 0x10, 0x01),
            // Field 9 (package name) as a varint.
            byteArrayOf(0x08, 0x01, 0x10, 0x01, 0x48, 0x01),
            // Unknown field 10.
            byteArrayOf(0x08, 0x01, 0x10, 0x01, 0x50, 0x01),
            // A package name that is not valid ("a b").
            byteArrayOf(0x08, 0x01, 0x10, 0x09, 0x18, 0x00, 0x4A, 0x03, 0x61, 0x20, 0x62),
            // Field 2 twice.
            byteArrayOf(0x08, 0x01, 0x10, 0x01, 0x10, 0x02),
            // Field 2 as length-delimited.
            byteArrayOf(0x08, 0x01, 0x12, 0x01, 0x01),
            // A varint that never ends.
            byteArrayOf(0x08, 0x81.toByte(), 0x81.toByte()),
            // A negative number (10-byte varint with the top bit).
            byteArrayOf(0x08) + ByteArray(9) { 0xFF.toByte() } + byteArrayOf(0x01),
            // enabled = 2.
            byteArrayOf(0x08, 0x01, 0x10, 0x04, 0x30, 0x01, 0x38, 0x02),
        )
        for (bytes in bad) {
            assertThat(RootBinderWire.decodeRequest(bytes)).isNull()
        }
        assertThat(RootBinderWire.decodeResponse(byteArrayOf(0x08, 0x01, 0x10, 0x01, 0x2A, 0x02, 0x3B, 0x3B)))
            .isNull()
    }

    @Test
    fun `requests that are not one of the fixed calls are refused`() {
        val bad = listOf(
            WireRequest(1L, 99),
            // Carrier reason.
            WireRequest(1L, RootBinderWire.OP_GET_ALLOWED, slot = 0, reason = 2),
            WireRequest(1L, RootBinderWire.OP_GET_ALLOWED, slot = 4, reason = 0),
            WireRequest(1L, RootBinderWire.OP_GET_ALLOWED, slot = 0, reason = 0, mask = 1L),
            WireRequest(1L, RootBinderWire.OP_SET_ALLOWED, slot = 0, reason = 0, mask = 0L),
            WireRequest(1L, RootBinderWire.OP_SET_ALLOWED, slot = 0, reason = 0, mask = 1L shl 40),
            WireRequest(1L, RootBinderWire.OP_SET_ALLOWED, slot = 0, reason = 0),
            WireRequest(1L, RootBinderWire.OP_GET_TOGGLE, toggle = 77),
            WireRequest(1L, RootBinderWire.OP_GET_TOGGLE, toggle = RootToggle.N1_MODE.code),
            WireRequest(1L, RootBinderWire.OP_GET_TOGGLE, slot = 0, toggle = RootToggle.NULL_CIPHER_AND_INTEGRITY.code),
            WireRequest(1L, RootBinderWire.OP_SET_TOGGLE, toggle = RootToggle.NULL_CIPHER_AND_INTEGRITY.code),
        )
        for (wire in bad) {
            assertThat(RootBinderCodec.requestOf(wire)).isNull()
        }
    }

    @Test
    fun `frames read back, a clean end is null and a broken frame throws`() {
        val out = ByteArrayOutputStream()
        RootBinderWire.writeFrame(out, byteArrayOf(1, 2, 3))
        RootBinderWire.writeFrame(out, ByteArray(200) { 7 })
        val input = ByteArrayInputStream(out.toByteArray())

        assertThat(RootBinderWire.readFrame(input)?.toList()).containsExactly(1.toByte(), 2.toByte(), 3.toByte())
        assertThat(RootBinderWire.readFrame(input)?.size).isEqualTo(200)
        assertThat(RootBinderWire.readFrame(input)).isNull()

        assertThrows(EOFException::class.java) { RootBinderWire.readFrame(ByteArrayInputStream(byteArrayOf(3, 1))) }
        assertThrows(IOException::class.java) { RootBinderWire.readFrame(ByteArrayInputStream(byteArrayOf(0))) }
        // 257 bytes: longer than the limit.
        val long = byteArrayOf(0x81.toByte(), 0x02) + ByteArray(257)
        assertThrows(IOException::class.java) { RootBinderWire.readFrame(ByteArrayInputStream(long)) }
        assertThrows(IllegalArgumentException::class.java) { RootBinderWire.writeFrame(out, ByteArray(257)) }
    }

    @Test
    fun `a detail keeps only class name characters`() {
        assertThat(RootBinderWire.detailOf("java.lang.SecurityException")).isEqualTo("java.lang.SecurityException")
        assertThat(RootBinderWire.detailOf("a b;c\nd")).isEqualTo("abcd")
        assertThat(RootBinderWire.detailOf("x".repeat(100))?.length).isEqualTo(64)
        assertThat(RootBinderWire.detailOf(" ;")).isNull()
        assertThat(RootBinderWire.detailOf(null)).isNull()
    }

    @Test
    fun `invalid requests cannot be made`() {
        assertThrows(IllegalArgumentException::class.java) {
            RootBinderRequest.GetAllowedNetworkTypes(4, NetworkTypeReason.USER)
        }
        assertThrows(IllegalArgumentException::class.java) {
            RootBinderRequest.SetAllowedNetworkTypes(0, NetworkTypeReason.USER, 0L)
        }
        assertThrows(IllegalArgumentException::class.java) {
            RootBinderRequest.SetAllowedNetworkTypes(0, NetworkTypeReason.USER, 1L shl 20)
        }
        assertThrows(IllegalArgumentException::class.java) { RootBinderRequest.GetToggle(RootToggle.N1_MODE) }
        assertThrows(IllegalArgumentException::class.java) {
            RootBinderRequest.SetToggle(RootToggle.NULL_CIPHER_AND_INTEGRITY, enabled = true, slot = 0)
        }
    }

    @Test
    fun `the helper command holds only the APK path, app_process and the main class`() {
        val path = "/data/app/~~abc123==/dev.nightjar.mast-XyZ_9==/base.apk"

        assertThat(RootHelperCommand.build(path))
            .isEqualTo("CLASSPATH=$path app_process / ${RootBinderMain::class.java.name}")
        for (bad in listOf(
            "/data/app/x/base.apk; reboot",
            "/data/app/x y/base.apk",
            "/data/app/../x/base.apk",
            "/sdcard/base.apk",
            "/data/app/a/b/c/base.apk",
            "/data/app/x/base.apk\nid",
            "/data/app/\$(id)/base.apk",
        )) {
            assertThrows(IllegalArgumentException::class.java) { RootHelperCommand.build(bad) }
        }
    }
}
