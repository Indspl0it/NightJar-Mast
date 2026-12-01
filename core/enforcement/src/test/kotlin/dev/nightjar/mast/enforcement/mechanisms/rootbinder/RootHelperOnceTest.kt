package dev.nightjar.mast.enforcement.mechanisms.rootbinder

import com.google.common.truth.Truth.assertThat
import org.junit.Assert.assertThrows
import org.junit.Test

class RootHelperOnceTest {
    private val apk = "/data/app/~~abc==/dev.nightjar.mast-xyz==/base.apk"
    private val calls = FakeTelephonyCalls()
    private val server = RootBinderServer(calls, isRoot = { true })

    private fun requestBytes(request: RootBinderRequest, id: Long = 1L): ByteArray =
        RootBinderWire.encodeRequest(RootBinderCodec.wireOf(id, request))

    @Test
    fun `the one-shot script is the helper command, the flag and the request as hex`() {
        val message = byteArrayOf(0x08, 0x01, 0x10, 0x03, 0x30, 0x01)

        assertThat(RootHelperCommand.onceScript(apk, message))
            .isEqualTo(RootHelperCommand.build(apk) + " --once 080110033001\n")
        assertThrows(IllegalArgumentException::class.java) { RootHelperCommand.onceScript(apk, byteArrayOf()) }
        assertThrows(IllegalArgumentException::class.java) { RootHelperCommand.onceScript(apk, ByteArray(257)) }
        assertThrows(IllegalArgumentException::class.java) { RootHelperCommand.onceScript("/sdcard/a.apk", message) }
    }

    @Test
    fun `the server answers a one-shot request and the answer line reads back`() {
        calls.masks[11 to NetworkTypeReason.USER] = 0b111L
        val request = RootBinderRequest.GetAllowedNetworkTypes(0, NetworkTypeReason.USER)
        val hex = RootHelperCommand.hexOf(requestBytes(request))

        val answer = checkNotNull(server.answerOnce(hex))
        val output = "WARNING: linker: unused DT entry\n" + RootHelperCommand.onceLine(answer) + "\n"

        val read = checkNotNull(RootHelperCommand.onceAnswerOf(output))
        assertThat(RootBinderWire.decodeResponse(read))
            .isEqualTo(WireResponse(1L, RootBinderWire.STATUS_OK, longValue = 0b111L))
    }

    @Test
    fun `bad one-shot input runs nothing`() {
        assertThat(server.answerOnce("")).isNull()
        assertThat(server.answerOnce("0801Z0")).isNull()
        assertThat(server.answerOnce("081")).isNull()
        assertThat(server.answerOnce("0801100301")).isNull()
        assertThat(server.answerOnce("4801")).isNull()
        assertThat(calls.calls).isEmpty()
    }

    @Test
    fun `output without a valid answer line gives no answer`() {
        assertThat(RootHelperCommand.onceAnswerOf("")).isNull()
        assertThat(RootHelperCommand.onceAnswerOf("Permission denied\n")).isNull()
        assertThat(RootHelperCommand.onceAnswerOf("NJRB1 \n")).isNull()
        assertThat(RootHelperCommand.onceAnswerOf("NJRB1 0g\n")).isNull()
        assertThat(RootHelperCommand.onceAnswerOf("NJRB1 0801\nNJRB1 0802\n")?.toList())
            .containsExactly(0x08.toByte(), 0x02.toByte())
            .inOrder()
    }

    @Test
    fun `the public frame helper round trips a message`() {
        val out = java.io.ByteArrayOutputStream()
        RootBinderFrames.write(out, byteArrayOf(1, 2))

        val read = RootBinderFrames.read(java.io.ByteArrayInputStream(out.toByteArray()))

        assertThat(read?.toList()).containsExactly(1.toByte(), 2.toByte()).inOrder()
    }
}
