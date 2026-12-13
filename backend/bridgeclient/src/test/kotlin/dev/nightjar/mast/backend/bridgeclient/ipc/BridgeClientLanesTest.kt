package dev.nightjar.mast.backend.bridgeclient.ipc

import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout
import nightjar.contract.v1.Command
import nightjar.contract.v1.CommandResult
import nightjar.contract.v1.ExtStatus
import nightjar.contract.v1.Frame
import nightjar.contract.v1.Health
import nightjar.contract.v1.PayloadChunk
import nightjar.contract.v1.RawFrameRead
import nightjar.contract.v1.RawFrameReadResult
import nightjar.contract.v1.RestoreReport
import nightjar.contract.v1.WriteRequest
import nightjar.contract.v1.WriteResult
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.junit.Test
import kotlin.concurrent.thread

/** Reply lane, raw read rounds, chunked payloads and unsolicited restore reports. */
class BridgeClientLanesTest {

    // ---- reply lane -------------------------------------------------------------------------

    @Test
    fun aStalledEventCollectorDoesNotDelayAWriteResult() = runBridgeTest {
        val bridge = FakeBridge()
        val client = newClient(bridge)
        client.start()
        try {
            client.awaitUp()
            // No one collects client.events. 40 batches are more than the old queue of 8.
            bridge.addEvents(bridge.batchSize * 40)
            eventually { client.stats.value.batchesReceived >= 40 }
            val reply = client.sendWrite(WriteRequest(txn_id = 5L), 2_000L)
            assertThat(reply).isInstanceOf(BridgeReply.Answered::class.java)
            val result = (reply as BridgeReply.Answered<WriteResult>).value
            assertThat(result.txn_id).isEqualTo(5L)
        } finally {
            client.stop()
        }
    }

    @Test
    fun aStalledEventCollectorNeverStopsTheReaderAndTheOldestBatchesAreCounted() = runBridgeTest {
        val bridge = FakeBridge()
        val client = newClient(bridge)
        client.start()
        try {
            client.awaitUp()
            val batches = BridgeClient.EVENT_QUEUE_BATCHES * 3
            // No one collects client.events. The old reader waited at a full queue, so the bridge
            // could not send and the write result below never came.
            val sender = thread(isDaemon = true) { bridge.addEvents(bridge.batchSize * batches) }
            eventually(10_000L) { client.stats.value.batchesReceived >= batches }
            val reply = client.sendWrite(WriteRequest(txn_id = 6L), 2_000L)
            assertThat(reply).isInstanceOf(BridgeReply.Answered::class.java)
            assertThat((reply as BridgeReply.Answered<WriteResult>).value.txn_id).isEqualTo(6L)
            sender.join(5_000L)

            val stats = client.stats.value
            val queued = bridge.batchSize.toLong() * BridgeClient.EVENT_QUEUE_BATCHES
            assertThat(stats.droppedByClient).isEqualTo(stats.eventsDelivered - queued)
            assertThat(stats.droppedByClient).isGreaterThan(0L)

            // The collector that starts late gets the newest batches, in order.
            val (job, events) = collectEvents(client)
            eventually { events.size.toLong() >= queued }
            val seqs = events.ringSeqs()
            assertThat(seqs).isInOrder()
            // The queue kept the newest batches: one unbroken run of the last events.
            assertThat(seqs).hasSize(queued.toInt())
            assertThat(seqs.last() - seqs.first()).isEqualTo(queued - 1L)
            job.cancel()
        } finally {
            client.stop()
        }
    }

    // ---- raw frame read rounds --------------------------------------------------------------

    private fun item(ref: Long) = RawFrameReadResult.Item(
        raw_ref = ref,
        status = ExtStatus.EXT_STATUS_OK,
        data_ = byteArrayOf(ref.toByte()).toByteString(),
    )

    private fun answer(request: RawFrameRead, items: List<RawFrameReadResult.Item>) = Frame(
        raw_frame_read_result = RawFrameReadResult(
            request_id = request.request_id,
            status = ExtStatus.EXT_STATUS_OK,
            items = items,
        ),
    )

    @Test
    fun aRawReadAsksAgainForTheReferencesWithoutAnItem() = runBridgeTest {
        val bridge = FakeBridge()
        val client = newClient(bridge)
        client.start()
        try {
            client.awaitUp()
            val reply = async {
                client.sendRawFrameRead(RawFrameRead(version = 1, boot_id = "b", raw_refs = listOf(1L, 2L, 3L)), 5_000L)
            }
            eventually { bridge.receivedOf { it.raw_frame_read }.size >= 1 }
            val first = bridge.receivedOf { it.raw_frame_read }[0]
            assertThat(first.raw_refs).containsExactly(1L, 2L, 3L).inOrder()
            bridge.send(answer(first, listOf(item(1L), item(2L))))
            eventually { bridge.receivedOf { it.raw_frame_read }.size >= 2 }
            val second = bridge.receivedOf { it.raw_frame_read }[1]
            assertThat(second.raw_refs).containsExactly(3L)
            assertThat(second.request_id).isNotEqualTo(first.request_id)
            bridge.send(answer(second, listOf(item(3L))))
            val result = (reply.await() as BridgeReply.Answered<RawFrameReadResult>).value
            assertThat(result.items.map { it.raw_ref }).containsExactly(1L, 2L, 3L).inOrder()
            assertThat(result.items.all { it.status == ExtStatus.EXT_STATUS_OK }).isTrue()
            assertThat(bridge.receivedOf { it.raw_frame_read }).hasSize(2)
        } finally {
            client.stop()
        }
    }

    @Test
    fun aRawReadStopsAtAReplyWithoutItemsAndMarksTheRestNotFound() = runBridgeTest {
        val bridge = FakeBridge()
        val client = newClient(bridge)
        client.start()
        try {
            client.awaitUp()
            val reply = async {
                client.sendRawFrameRead(RawFrameRead(version = 1, boot_id = "b", raw_refs = listOf(1L, 2L)), 5_000L)
            }
            eventually { bridge.receivedOf { it.raw_frame_read }.size >= 1 }
            bridge.send(answer(bridge.receivedOf { it.raw_frame_read }[0], listOf(item(1L))))
            eventually { bridge.receivedOf { it.raw_frame_read }.size >= 2 }
            bridge.send(answer(bridge.receivedOf { it.raw_frame_read }[1], emptyList()))
            val result = (reply.await() as BridgeReply.Answered<RawFrameReadResult>).value
            assertThat(result.items.map { it.raw_ref }).containsExactly(1L, 2L).inOrder()
            assertThat(result.items[0].status).isEqualTo(ExtStatus.EXT_STATUS_OK)
            assertThat(result.items[1].status).isEqualTo(ExtStatus.EXT_STATUS_NOT_FOUND)
            // No third request: the loop ended at the reply without items.
            assertThat(bridge.receivedOf { it.raw_frame_read }).hasSize(2)
        } finally {
            client.stop()
        }
    }

    @Test
    fun aRawReadIgnoresItemsOfReferencesThatWereNotAsked() = runBridgeTest {
        val bridge = FakeBridge()
        val client = newClient(bridge)
        client.start()
        try {
            client.awaitUp()
            val reply = async {
                client.sendRawFrameRead(RawFrameRead(version = 1, boot_id = "b", raw_refs = listOf(1L)), 5_000L)
            }
            eventually { bridge.receivedOf { it.raw_frame_read }.size >= 1 }
            bridge.send(answer(bridge.receivedOf { it.raw_frame_read }[0], listOf(item(9L))))
            val result = (reply.await() as BridgeReply.Answered<RawFrameReadResult>).value
            assertThat(result.items.map { it.raw_ref }).containsExactly(1L)
            assertThat(result.items.single().status).isEqualTo(ExtStatus.EXT_STATUS_NOT_FOUND)
        } finally {
            client.stop()
        }
    }

    // ---- chunked answers --------------------------------------------------------------------

    private fun part(id: Long, index: Int, data: ByteArray, last: ByteArray? = null, sha: ByteString? = null, total: Long = 0L) =
        Frame(
            command_result = CommandResult(
                id = id,
                status = CommandResult.Status.STATUS_OK,
                payload = data.toByteString(),
                chunk = PayloadChunk(
                    index = index,
                    last = last != null || sha != null,
                    total_bytes = total,
                    sha256 = sha ?: ByteString.EMPTY,
                ),
            ),
        )

    /** Sends a command that gets no whole answer, and returns the reply and its id. */
    private suspend fun kotlinx.coroutines.CoroutineScope.askAndWait(
        bridge: FakeBridge,
        client: BridgeClient,
        timeoutMs: Long = 5_000L,
    ): Pair<kotlinx.coroutines.Deferred<BridgeReply<CommandResult>>, Long> {
        val reply = async { client.sendCommand(Command.Kind.KIND_EFS_READ, ByteString.EMPTY, timeoutMs, readOnly = true) }
        eventually { bridge.receivedOf { it.command }.isNotEmpty() }
        return reply to bridge.receivedOf { it.command }.single().id
    }

    private fun ok(id: Long) = Frame(command_result = CommandResult(id = id, status = CommandResult.Status.STATUS_OK))

    @Test
    fun modemReadsGoOutOneAtATimeBecauseTheBridgeRefusesAReadWhileAnotherRuns() = runBridgeTest {
        val bridge = FakeBridge().apply { commandAnswer = { null } }
        val client = newClient(bridge)
        client.start()
        try {
            client.awaitUp()
            val first = async { client.sendCommand(Command.Kind.KIND_EFS_READ, ByteString.EMPTY, 5_000L, readOnly = true) }
            val second = async { client.sendCommand(Command.Kind.KIND_EFS_READ, ByteString.EMPTY, 5_000L, readOnly = true) }
            eventually { bridge.receivedOf { it.command }.isNotEmpty() }
            // The second read must still wait while the first one has no answer.
            kotlinx.coroutines.delay(300)
            assertThat(bridge.receivedOf { it.command }).hasSize(1)

            // Which caller gets the lane first is not fixed, so the test answers in the order of arrival.
            bridge.send(ok(bridge.receivedOf { it.command }.single().id))
            eventually { bridge.receivedOf { it.command }.size == 2 }
            bridge.send(ok(bridge.receivedOf { it.command }[1].id))
            assertThat(first.await()).isInstanceOf(BridgeReply.Answered::class.java)
            assertThat(second.await()).isInstanceOf(BridgeReply.Answered::class.java)
        } finally {
            client.stop()
        }
    }

    private fun assertChunkInvalid(reply: BridgeReply<CommandResult>) {
        assertThat(reply).isInstanceOf(BridgeReply.Answered::class.java)
        val result = (reply as BridgeReply.Answered<CommandResult>).value
        assertThat(result.status).isEqualTo(CommandResult.Status.STATUS_ERROR)
        assertThat(result.error_code).isEqualTo("chunk_invalid")
    }

    @Test
    fun chunkedAnswerPartsAreJoinedInIndexOrder() = runBridgeTest {
        val bridge = FakeBridge().apply { commandAnswer = { null } }
        val client = newClient(bridge)
        client.start()
        try {
            client.awaitUp()
            val (reply, id) = askAndWait(bridge, client)
            val joined = byteArrayOf(1, 2, 3, 4, 5, 6)
            bridge.send(part(id, 0, byteArrayOf(1, 2, 3, 4)))
            bridge.send(part(id, 1, byteArrayOf(5, 6), last = joined, sha = joined.toByteString().sha256(), total = 6L))
            val result = (reply.await() as BridgeReply.Answered<CommandResult>).value
            assertThat(result.status).isEqualTo(CommandResult.Status.STATUS_OK)
            assertThat(result.payload).isEqualTo(joined.toByteString())
            assertThat(result.chunk).isNull()
        } finally {
            client.stop()
        }
    }

    @Test
    fun aMissingPartGivesChunkInvalid() = runBridgeTest {
        val bridge = FakeBridge().apply { commandAnswer = { null } }
        val client = newClient(bridge)
        client.start()
        try {
            client.awaitUp()
            val (reply, id) = askAndWait(bridge, client)
            bridge.send(part(id, 0, byteArrayOf(1)))
            bridge.send(part(id, 2, byteArrayOf(2)))
            assertChunkInvalid(reply.await())
        } finally {
            client.stop()
        }
    }

    @Test
    fun aRepeatedPartGivesChunkInvalid() = runBridgeTest {
        val bridge = FakeBridge().apply { commandAnswer = { null } }
        val client = newClient(bridge)
        client.start()
        try {
            client.awaitUp()
            val (reply, id) = askAndWait(bridge, client)
            bridge.send(part(id, 0, byteArrayOf(1)))
            bridge.send(part(id, 0, byteArrayOf(1)))
            assertChunkInvalid(reply.await())
        } finally {
            client.stop()
        }
    }

    @Test
    fun anOutOfOrderPartGivesChunkInvalid() = runBridgeTest {
        val bridge = FakeBridge().apply { commandAnswer = { null } }
        val client = newClient(bridge)
        client.start()
        try {
            client.awaitUp()
            val (reply, id) = askAndWait(bridge, client)
            bridge.send(part(id, 1, byteArrayOf(1)))
            assertChunkInvalid(reply.await())
        } finally {
            client.stop()
        }
    }

    @Test
    fun aWrongHashGivesChunkInvalid() = runBridgeTest {
        val bridge = FakeBridge().apply { commandAnswer = { null } }
        val client = newClient(bridge)
        client.start()
        try {
            client.awaitUp()
            val (reply, id) = askAndWait(bridge, client)
            val wrong = byteArrayOf(9).toByteString().sha256()
            bridge.send(part(id, 0, byteArrayOf(1, 2), last = byteArrayOf(), sha = wrong, total = 2L))
            assertChunkInvalid(reply.await())
        } finally {
            client.stop()
        }
    }

    @Test
    fun aWrongTotalGivesChunkInvalid() = runBridgeTest {
        val bridge = FakeBridge().apply { commandAnswer = { null } }
        val client = newClient(bridge)
        client.start()
        try {
            client.awaitUp()
            val (reply, id) = askAndWait(bridge, client)
            val data = byteArrayOf(1, 2)
            bridge.send(part(id, 0, data, last = data, sha = data.toByteString().sha256(), total = 3L))
            assertChunkInvalid(reply.await())
        } finally {
            client.stop()
        }
    }

    @Test
    fun partsThatJoinToMoreThan16MibGiveChunkInvalid() = runBridgeTest {
        val bridge = FakeBridge().apply { commandAnswer = { null } }
        val client = newClient(bridge)
        client.start()
        try {
            client.awaitUp()
            val (reply, id) = askAndWait(bridge, client, timeoutMs = 20_000L)
            val data = ByteArray(BridgeClient.CHUNK_PART_BYTES)
            // 33 parts of 512 KiB are 16.5 MiB: the 33rd part passes the limit.
            repeat(33) { bridge.send(part(id, it, data)) }
            assertChunkInvalid(reply.await())
        } finally {
            client.stop()
        }
    }

    @Test
    fun partsWithoutALastPartAreDroppedWhenTheCommandTimesOut() = runBridgeTest {
        val bridge = FakeBridge().apply { commandAnswer = { null } }
        val client = newClient(bridge)
        client.start()
        try {
            client.awaitUp()
            val (reply, id) = askAndWait(bridge, client, timeoutMs = 100L)
            bridge.send(part(id, 0, byteArrayOf(1)))
            assertThat(reply.await()).isEqualTo(BridgeReply.Unknown(BridgeReplyReasons.TIMEOUT))
            val before = client.stats.value.lateReplies
            val rest = byteArrayOf(2)
            bridge.send(part(id, 1, rest, last = rest, sha = rest.toByteString().sha256(), total = 1L))
            // No command waits any more, so the late part is counted and nothing else happens.
            eventually { client.stats.value.lateReplies > before }
            assertThat(client.health.value.state).isEqualTo(BridgeState.UP)
        } finally {
            client.stop()
        }
    }

    // ---- chunked commands -------------------------------------------------------------------

    @Test
    fun aLargePayloadGoesOutInOrderedPartsWithSizeAndHashOnTheLastPart() = runBridgeTest {
        val bridge = FakeBridge().apply {
            commandAnswer = { if (it.chunk == null || it.chunk!!.last) CommandResult(id = it.id, status = CommandResult.Status.STATUS_OK) else null }
        }
        val client = newClient(bridge)
        client.start()
        try {
            client.awaitUp()
            val payload = ByteArray(1_300_000) { (it % 251).toByte() }.toByteString()
            val reply = client.sendCommand(Command.Kind.KIND_EFS_READ, payload, 5_000L, readOnly = false)
            assertThat(reply).isInstanceOf(BridgeReply.Answered::class.java)
            val parts = bridge.receivedOf { it.command }
            assertThat(parts.map { it.chunk!!.index }).containsExactly(0, 1, 2).inOrder()
            assertThat(parts.map { it.chunk!!.last }).containsExactly(false, false, true).inOrder()
            assertThat(parts.map { it.id }.distinct()).hasSize(1)
            assertThat(parts.map { it.payload.size }).containsExactly(524_288, 524_288, 251_424).inOrder()
            val last = parts.last().chunk!!
            assertThat(last.total_bytes).isEqualTo(1_300_000L)
            assertThat(last.sha256).isEqualTo(payload.sha256())
            val joined = okio.Buffer().apply { parts.forEach { write(it.payload) } }.readByteString()
            assertThat(joined).isEqualTo(payload)
        } finally {
            client.stop()
        }
    }

    @Test
    fun aPayloadAtTheThresholdGoesOutWhole() = runBridgeTest {
        val bridge = FakeBridge()
        val client = newClient(bridge)
        client.start()
        try {
            client.awaitUp()
            val payload = ByteArray(BridgeClient.CHUNK_THRESHOLD_BYTES).toByteString()
            client.sendCommand(Command.Kind.KIND_EFS_READ, payload, 5_000L, readOnly = false)
            val sent = bridge.receivedOf { it.command }.single()
            assertThat(sent.chunk).isNull()
            assertThat(sent.payload.size).isEqualTo(BridgeClient.CHUNK_THRESHOLD_BYTES)
        } finally {
            client.stop()
        }
    }

    @Test
    fun aPayloadAbove16MibIsNotSent() = runBridgeTest {
        val bridge = FakeBridge()
        val client = newClient(bridge)
        client.start()
        try {
            client.awaitUp()
            val payload = ByteArray((BridgeClient.MAX_JOINED_PAYLOAD_BYTES + 1).toInt()).toByteString()
            val reply = client.sendCommand(Command.Kind.KIND_EFS_READ, payload, 1_000L, readOnly = false)
            assertThat(reply).isEqualTo(BridgeReply.NotSent(BridgeReplyReasons.FRAME_TOO_LARGE))
            assertThat(bridge.receivedOf { it.command }).isEmpty()
        } finally {
            client.stop()
        }
    }

    // ---- unsolicited restore report ---------------------------------------------------------

    @Test
    fun aRestoreReportWithIdZeroIsASessionPushNotAReplyToARequest() = runBridgeTest {
        val bridge = FakeBridge()
        val client = newClient(bridge)
        client.start()
        try {
            client.awaitUp()
            val lateBefore = client.stats.value.lateReplies
            bridge.send(Frame(restore_report = RestoreReport(request_id = 0L)))
            val report = withTimeout(5_000L) { client.unsolicitedRestoreReports.first() }
            assertThat(report.request_id).isEqualTo(0L)
            assertThat(client.stats.value.lateReplies).isEqualTo(lateBefore)
            // A RestoreAll still gets its own report.
            val own = client.sendRestoreAll(2_000L)
            assertThat(own).isInstanceOf(BridgeReply.Answered::class.java)
        } finally {
            client.stop()
        }
    }

    // ---- health -----------------------------------------------------------------------------

    @Test
    fun healthListsEachUnsupportedRequestOnceAsASafeCode() {
        val health = BridgeHealth(
            state = BridgeState.UP,
            status = Health(unsupported_requests = listOf("nas_subscription_bind", "nas_subscription_bind", "Bad Name!")),
        )
        assertThat(health.unsupportedRequests).containsExactly("nas_subscription_bind", "badname").inOrder()
        assertThat(BridgeHealth.INITIAL.unsupportedRequests).isEmpty()
    }
}
