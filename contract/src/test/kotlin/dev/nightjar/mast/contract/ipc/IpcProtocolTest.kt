package dev.nightjar.mast.contract.ipc

import com.google.common.truth.Truth.assertThat
import org.junit.Test

class IpcProtocolTest {

    @Test
    fun apiLevelInsideRangeIsAccepted() {
        assertThat(IpcProtocol.acceptsApiLevel(1, minApi = 1, maxApi = 1)).isTrue()
        assertThat(IpcProtocol.acceptsApiLevel(2, minApi = 1, maxApi = 3)).isTrue()
        assertThat(IpcProtocol.acceptsApiLevel(3, minApi = 1, maxApi = 3)).isTrue()
    }

    @Test
    fun apiLevelOutsideRangeIsRejected() {
        assertThat(IpcProtocol.acceptsApiLevel(0, minApi = 1, maxApi = 3)).isFalse()
        assertThat(IpcProtocol.acceptsApiLevel(4, minApi = 1, maxApi = 3)).isFalse()
    }

    @Test
    fun apiLevelIsComparedAsUnsigned() {
        // A uint32 value above Int.MAX_VALUE arrives as a negative Int. It is a very high level.
        assertThat(IpcProtocol.acceptsApiLevel(-1, minApi = 1, maxApi = 3)).isFalse()
    }
}
