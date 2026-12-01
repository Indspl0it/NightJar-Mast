package dev.nightjar.mast.backend.bridgeclient.ipc

import com.google.common.truth.Truth.assertThat
import nightjar.contract.v1.ExtAck
import nightjar.contract.v1.ExtStatus
import nightjar.contract.v1.SnapshotBegin
import nightjar.contract.v1.SnapshotItem
import nightjar.contract.v1.SnapshotRecord
import nightjar.contract.v1.SnapshotStatus
import okio.ByteString.Companion.encodeUtf8
import org.junit.Test

class BridgeClientSnapshotTest {
    @Test
    fun beginSendsItsItemsAndTheSerialAndGetsTheStatusWithItsId() = runBridgeTest {
        val bridge = FakeBridge()
        bridge.snapshotState = SnapshotStatus.State.STATE_SEALED_PARTIAL
        val client = newClient(bridge)
        client.start()
        try {
            client.awaitUp()
            val item = SnapshotItem(
                key = "airplane",
                state = SnapshotItem.State.STATE_VALUE,
                value_ = "0",
                provenance = SnapshotItem.Provenance.PROVENANCE_LIVE,
            )
            val answer = client.sendSnapshotBegin(
                SnapshotBegin(
                    scope = SnapshotBegin.Scope.SCOPE_SIM,
                    sim_slot = 1,
                    framework_items = listOf(item),
                    sim_serial_digits = "8991000000000000001".encodeUtf8(),
                ),
                2_000L,
            )

            val status = (answer as BridgeReply.Answered<SnapshotStatus>).value
            assertThat(status.state).isEqualTo(SnapshotStatus.State.STATE_SEALED_PARTIAL)
            val sent = bridge.receivedOf { it.snapshot_begin }.single()
            assertThat(status.request_id).isEqualTo(sent.request_id)
            assertThat(sent.request_id).isNotEqualTo(0L)
            assertThat(sent.version).isEqualTo(1)
            assertThat(sent.sim_slot).isEqualTo(1)
            assertThat(sent.framework_items).containsExactly(item)
            assertThat(sent.sim_serial_digits).isEqualTo("8991000000000000001".encodeUtf8())
        } finally {
            client.stop()
        }
    }

    @Test
    fun statusRequestAsksWithoutStartingASnapshot() = runBridgeTest {
        val bridge = FakeBridge()
        bridge.snapshotState = SnapshotStatus.State.STATE_NONE
        val client = newClient(bridge)
        client.start()
        try {
            client.awaitUp()
            val answer = client.sendSnapshotStatus(2_000L)

            val status = (answer as BridgeReply.Answered<SnapshotStatus>).value
            assertThat(status.state).isEqualTo(SnapshotStatus.State.STATE_NONE)
            assertThat(bridge.receivedOf { it.snapshot_begin }).isEmpty()
            assertThat(bridge.receivedOf { it.snapshot_status_request }.single().request_id)
                .isEqualTo(status.request_id)
        } finally {
            client.stop()
        }
    }

    @Test
    fun recordGetsTheAckOfItsOwnRequestAndNotOfARingClear() = runBridgeTest {
        val bridge = FakeBridge()
        val client = newClient(bridge)
        client.start()
        try {
            client.awaitUp()
            val answer = client.sendSnapshotRecord(
                SnapshotRecord(
                    txn_id = 7L,
                    item = SnapshotItem(key = "airplane", state = SnapshotItem.State.STATE_VALUE, value_ = "0"),
                    sim_slot = -1,
                ),
                2_000L,
            )

            val ack = (answer as BridgeReply.Answered<ExtAck>).value
            assertThat(ack.status).isEqualTo(ExtStatus.EXT_STATUS_OK)
            val sent = bridge.receivedOf { it.snapshot_record }.single()
            assertThat(ack.request_id).isEqualTo(sent.request_id)
            assertThat(sent.txn_id).isEqualTo(7L)
            assertThat(sent.sim_slot).isEqualTo(-1)
        } finally {
            client.stop()
        }
    }

    @Test
    fun aRefusedRecordIsAnsweredWithTheRefusalStatus() = runBridgeTest {
        val bridge = FakeBridge()
        bridge.snapshotRecordAnswer = ExtStatus.EXT_STATUS_REFUSED
        val client = newClient(bridge)
        client.start()
        try {
            client.awaitUp()
            val answer = client.sendSnapshotRecord(SnapshotRecord(txn_id = 1L, sim_slot = -1), 2_000L)

            val ack = (answer as BridgeReply.Answered<ExtAck>).value
            assertThat(ack.status).isEqualTo(ExtStatus.EXT_STATUS_REFUSED)
        } finally {
            client.stop()
        }
    }

    @Test
    fun aRecordWithNoAnswerEndsUnknownAtTheTimeLimit() = runBridgeTest {
        val bridge = FakeBridge()
        bridge.snapshotRecordAnswer = null
        val client = newClient(bridge)
        client.start()
        try {
            client.awaitUp()
            val answer = client.sendSnapshotRecord(SnapshotRecord(txn_id = 1L, sim_slot = -1), 300L)

            assertThat(answer).isInstanceOf(BridgeReply.Unknown::class.java)
        } finally {
            client.stop()
        }
    }

    @Test
    fun nothingGoesOutWhileTheBridgeIsDown() = runBridgeTest {
        val bridge = FakeBridge()
        val client = newClient(bridge)

        val answer = client.sendSnapshotStatus(2_000L)

        assertThat(answer).isEqualTo(BridgeReply.NotSent(BridgeReplyReasons.NOT_CONNECTED))
    }
}
