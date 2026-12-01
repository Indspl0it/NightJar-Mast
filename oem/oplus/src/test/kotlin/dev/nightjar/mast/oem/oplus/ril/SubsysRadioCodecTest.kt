package dev.nightjar.mast.oem.oplus.ril

import com.google.common.truth.Truth.assertThat
import org.junit.Test
import java.nio.ByteBuffer

class SubsysRadioCodecTest {
    @Test
    fun `each request maps to the argument order of its service method`() {
        val lock = SubsysRadioArgs.LockCell(2, arfcn = 627_264, pci = 1007, scs = 1, band = 78, enableGsm1900 = 0, lockMode = 3, enforce = true)
        val bar = SubsysRadioArgs.BarCell(netCode = 1, pci = 300, arfcn = 1850)

        assertThat(SubsysRadioCodec.argumentsOf(bar))
            .containsExactly(1L, 300L, 1850L, SubsysRadioCodec.PROXY_BAR_TIME_SLOT_MS).inOrder()
        assertThat(SubsysRadioCodec.argumentsOf(SubsysRadioArgs.ResetBarCell(1, arfcn = 1850, pci = 300)))
            .containsExactly(1L, 1850L, 300L).inOrder()
        assertThat(SubsysRadioCodec.argumentsOf(lock)).containsExactly(2L, 627_264L, 1007L, 1L, 78L, 0L, 3L, 1L).inOrder()
        assertThat(SubsysRadioCodec.argumentsOf(lock.copy(enforce = false))).containsExactly(2L, 627_264L, 1007L, 1L, 78L, 0L, 3L, 0L).inOrder()
        assertThat(SubsysRadioCodec.argumentsOf(SubsysRadioArgs.UnlockCell(2))).containsExactly(2L)
        assertThat(SubsysRadioCodec.argumentsOf(SubsysRadioArgs.SceneMode(102, 1))).containsExactly(102L, 1L).inOrder()
        assertThat(SubsysRadioCodec.argumentsOf(SubsysRadioArgs.SceneState(102))).containsExactly(102L)
    }

    @Test
    fun `a result code and a read value come back as the answer`() {
        val code = ByteBuffer.allocate(4).putInt(-7).array()
        val read = ByteBuffer.allocate(8).putInt(0).putInt(1).array()

        assertThat(SubsysRadioCodec.replyOf(HookAnswerStatus.OK, code)).isEqualTo(SubsysRadioReply.Answered(-7))
        assertThat(SubsysRadioCodec.replyOf(HookAnswerStatus.OK, read)).isEqualTo(SubsysRadioReply.Answered(0, 1))
    }

    @Test
    fun `answers where nothing ran are not sent and keep only a fixed word as the reason`() {
        val notSent = listOf(
            Triple(HookAnswerStatus.UNSUPPORTED, "no_radio".toByteArray(), "no_radio"),
            Triple(HookAnswerStatus.UNSUPPORTED, ByteArray(0), "unsupported"),
            Triple(HookAnswerStatus.INVALID, "not_allowed".toByteArray(), "not_allowed"),
            Triple(HookAnswerStatus.INVALID, "Free text: 0010100001".toByteArray(), "invalid"),
            Triple(HookAnswerStatus.BUSY, ByteArray(0), "busy"),
            Triple(HookAnswerStatus.NOT_REGISTERED, ByteArray(0), "not_registered"),
            Triple(HookAnswerStatus.NOT_SENT, ByteArray(0), "not_sent"),
            Triple(HookAnswerStatus.TOO_MANY_PENDING, ByteArray(0), "too_many_pending"),
        )
        for ((status, bytes, reason) in notSent) {
            assertThat(SubsysRadioCodec.replyOf(status, bytes)).isEqualTo(SubsysRadioReply.NotSent(reason))
        }
    }

    @Test
    fun `answers where the call may have run are failed`() {
        assertThat(SubsysRadioCodec.replyOf(HookAnswerStatus.FAILED, "timeout".toByteArray())).isEqualTo(SubsysRadioReply.Failed("timeout"))
        assertThat(SubsysRadioCodec.replyOf(HookAnswerStatus.FAILED, ByteArray(0))).isEqualTo(SubsysRadioReply.Failed("failed"))
        assertThat(SubsysRadioCodec.replyOf(HookAnswerStatus.TIMEOUT, ByteArray(0))).isEqualTo(SubsysRadioReply.Failed("timeout"))
        assertThat(SubsysRadioCodec.replyOf(HookAnswerStatus.CONNECTION_LOST, ByteArray(0))).isEqualTo(SubsysRadioReply.Failed("connection_lost"))
        assertThat(SubsysRadioCodec.replyOf(HookAnswerStatus.UNKNOWN, ByteArray(0))).isEqualTo(SubsysRadioReply.Failed("unknown_status"))
        assertThat(SubsysRadioCodec.replyOf(HookAnswerStatus.OK, ByteArray(0))).isEqualTo(SubsysRadioReply.Failed("bad_result"))
        assertThat(SubsysRadioCodec.replyOf(HookAnswerStatus.OK, ByteArray(5))).isEqualTo(SubsysRadioReply.Failed("bad_result"))
    }
}
