package dev.nightjar.mast.contract.ipc

import com.google.common.truth.Truth.assertThat
import org.junit.Test

class IpcConstantsTest {

    @Test
    fun apiLevelIsOne() {
        assertThat(IpcConstants.IPC_API_LEVEL).isEqualTo(1)
    }

    @Test
    fun frameLimitIsOneMebibyteWithFourBytePrefix() {
        assertThat(IpcConstants.MAX_FRAME_BYTES).isEqualTo(1024 * 1024)
        assertThat(IpcConstants.FRAME_LENGTH_PREFIX_BYTES).isEqualTo(4)
    }

    @Test
    fun batchIsSentEveryFiftyMillisecondsOrEveryTwoHundredFiftySixEvents() {
        assertThat(IpcConstants.BATCH_MAX_INTERVAL_MS).isEqualTo(50L)
        assertThat(IpcConstants.BATCH_MAX_EVENTS).isEqualTo(256)
    }

    @Test
    fun identifierSaltIsThirtyTwoBytes() {
        assertThat(IpcConstants.IDENTIFIER_SALT_BYTES).isEqualTo(32)
    }
}
