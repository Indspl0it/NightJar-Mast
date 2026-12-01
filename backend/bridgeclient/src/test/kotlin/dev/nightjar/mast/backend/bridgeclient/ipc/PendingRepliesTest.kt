package dev.nightjar.mast.backend.bridgeclient.ipc

import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.test.runTest
import org.junit.Test

class PendingRepliesTest {

    @Test
    fun completeAnswersTheWaitingRequest() = runTest {
        val pending = PendingReplies<String>(limit = 2)
        val deferred = pending.register(1L, "dup").deferred
        assertThat(deferred).isNotNull()
        assertThat(pending.complete(1L, "answer")).isTrue()
        assertThat(deferred?.await()).isEqualTo("answer")
        assertThat(pending.complete(1L, "again")).isFalse()
    }

    @Test
    fun limitAndDuplicateKeysAreRefused() {
        val pending = PendingReplies<String>(limit = 2)
        assertThat(pending.register(1L, "dup").refusal).isNull()
        assertThat(pending.register(1L, "dup").refusal).isEqualTo("dup")
        assertThat(pending.register(2L, "dup").refusal).isNull()
        assertThat(pending.register(3L, "dup").refusal).isEqualTo(BridgeReplyReasons.TOO_MANY_PENDING)
        assertThat(pending.size()).isEqualTo(2)
    }

    @Test
    fun removeOnlyRemovesTheSameDeferred() {
        val pending = PendingReplies<String>(limit = 2)
        val first = pending.register(1L, "dup").deferred
        assertThat(first).isNotNull()
        pending.complete(1L, "done")
        val second = pending.register(1L, "dup").deferred
        assertThat(second).isNotNull()
        assertThat(first?.let { pending.remove(1L, it) }).isFalse()
        assertThat(second?.let { pending.remove(1L, it) }).isTrue()
        assertThat(pending.size()).isEqualTo(0)
    }

    @Test
    fun closeAllAnswersEveryRequestAndRefusesNewOnes() = runTest {
        val pending = PendingReplies<String>(limit = 4)
        val a = pending.register(1L, "dup").deferred
        val b = pending.register(2L, "dup").deferred
        pending.closeAll("lost")
        assertThat(a?.await()).isEqualTo("lost")
        assertThat(b?.await()).isEqualTo("lost")
        assertThat(pending.register(3L, "dup").refusal).isEqualTo(BridgeReplyReasons.NOT_CONNECTED)
    }
}
