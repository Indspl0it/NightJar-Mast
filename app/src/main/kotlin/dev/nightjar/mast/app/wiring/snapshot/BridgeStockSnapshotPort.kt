package dev.nightjar.mast.app.wiring.snapshot

import dev.nightjar.mast.backend.bridgeclient.command.BridgeCommands
import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeReply
import dev.nightjar.mast.enforcement.runtime.TxnIdSource
import dev.nightjar.mast.enforcement.snapshot.SnapshotAnswer
import dev.nightjar.mast.enforcement.snapshot.SnapshotOrigin
import dev.nightjar.mast.enforcement.snapshot.SnapshotReport
import dev.nightjar.mast.enforcement.snapshot.SnapshotScope
import dev.nightjar.mast.enforcement.snapshot.SnapshotState
import dev.nightjar.mast.enforcement.snapshot.StockItem
import dev.nightjar.mast.enforcement.snapshot.StockPriorRecorder
import dev.nightjar.mast.enforcement.snapshot.StockProvenance
import dev.nightjar.mast.enforcement.snapshot.StockSnapshotPort
import dev.nightjar.mast.enforcement.snapshot.StockState
import nightjar.contract.v1.ExtStatus
import nightjar.contract.v1.SnapshotBegin
import nightjar.contract.v1.SnapshotItem
import nightjar.contract.v1.SnapshotStatus
import okio.ByteString
import okio.ByteString.Companion.toByteString

/**
 * The stock snapshot and the prior records of the app, over the bridge commands.
 *
 * The SIM serial number goes only in one begin request, as digits, and the bridge keeps the SIM
 * key that it makes from it. This class never writes it to a log or to disk.
 *
 * @param commands the bridge commands. Taken at each call, so the bridge client builds late.
 * @param wallMs the wall clock, for the transaction IDs of the records.
 */
class BridgeStockSnapshotPort(
    private val commands: () -> BridgeCommands,
    private val wallMs: () -> Long,
) : StockSnapshotPort, StockPriorRecorder {
    override suspend fun begin(
        scope: SnapshotScope,
        slot: Int,
        items: List<StockItem>,
        serialDigits: ByteArray?,
    ): SnapshotAnswer = answerOf(
        commands().snapshotBegin(
            scope = when (scope) {
                SnapshotScope.GLOBAL -> SnapshotBegin.Scope.SCOPE_GLOBAL
                SnapshotScope.SIM -> SnapshotBegin.Scope.SCOPE_SIM
            },
            simSlot = slot,
            frameworkItems = items.map(::protoOf),
            simSerialDigits = serialDigits?.toByteString() ?: ByteString.EMPTY,
        ),
    )

    override suspend fun status(): SnapshotAnswer = answerOf(commands().snapshotStatus())

    override suspend fun record(item: StockItem, slot: Int): Boolean {
        // The record has no journal transaction of the bridge yet, so it takes an ID of this process.
        val txn = TxnIdSource.PROCESS.next(wallMs()).value
        val reply = commands().snapshotRecord(txn, protoOf(item), slot)
        // A prior counts as saved only when the status is OK and the error code is empty.
        return reply is BridgeReply.Answered &&
            reply.value.status == ExtStatus.EXT_STATUS_OK &&
            reply.value.error_code.isEmpty()
    }

    private fun answerOf(reply: BridgeReply<SnapshotStatus>): SnapshotAnswer = when (reply) {
        is BridgeReply.Answered -> reportOf(reply.value)
        is BridgeReply.NotSent -> SnapshotAnswer.Failed(reply.reason)
        is BridgeReply.Unknown -> SnapshotAnswer.Failed(reply.reason)
    }

    private fun reportOf(status: SnapshotStatus): SnapshotAnswer {
        if (status.status != ExtStatus.EXT_STATUS_OK) {
            return SnapshotAnswer.Failed(status.error_code.ifEmpty { status.status.name.lowercase() })
        }
        // An answer with an error code is not a report. The coordinator keeps its stored report.
        if (status.error_code.isNotEmpty()) return SnapshotAnswer.Failed(status.error_code)
        val state = when (status.state) {
            SnapshotStatus.State.STATE_NONE -> SnapshotState.NONE
            SnapshotStatus.State.STATE_SEALED -> SnapshotState.SEALED
            SnapshotStatus.State.STATE_SEALED_PARTIAL -> SnapshotState.SEALED_PARTIAL
            SnapshotStatus.State.STATE_DAMAGED -> SnapshotState.DAMAGED
            SnapshotStatus.State.STATE_NEWER_SCHEMA -> SnapshotState.NEWER_SCHEMA
            // The bridge sent no state: nothing is known, and a snapshot must never start on a guess.
            SnapshotStatus.State.STATE_UNSPECIFIED -> return SnapshotAnswer.Failed("no_state")
        }
        val origin = when (status.origin) {
            SnapshotStatus.Origin.ORIGIN_FRESH -> SnapshotOrigin.FRESH
            SnapshotStatus.Origin.ORIGIN_CARRIED_OVER -> SnapshotOrigin.CARRIED_OVER
            SnapshotStatus.Origin.ORIGIN_AFTER_EARLIER_INSTALL -> SnapshotOrigin.AFTER_EARLIER_INSTALL
            SnapshotStatus.Origin.ORIGIN_UPGRADED -> SnapshotOrigin.UPGRADED
            SnapshotStatus.Origin.ORIGIN_UNSPECIFIED -> SnapshotOrigin.UNKNOWN
        }
        return SnapshotAnswer.Reported(
            SnapshotReport(
                state = state,
                origin = origin,
                generation = status.generation,
                unknownKeys = status.unknown_items.map { it.key }.toSet(),
                simKeyPrefixes = status.sim_key_prefixes,
                openJournalEntries = status.open_journal_entries,
            ),
        )
    }

    private fun protoOf(item: StockItem): SnapshotItem = SnapshotItem(
        key = item.key,
        state = when (item.state) {
            StockState.VALUE -> SnapshotItem.State.STATE_VALUE
            StockState.ABSENT -> SnapshotItem.State.STATE_ABSENT
            StockState.UNKNOWN -> SnapshotItem.State.STATE_UNKNOWN
        },
        value_ = if (item.state == StockState.VALUE) item.value else "",
        provenance = when (item.provenance) {
            StockProvenance.LIVE -> SnapshotItem.Provenance.PROVENANCE_LIVE
            StockProvenance.JOURNAL -> SnapshotItem.Provenance.PROVENANCE_JOURNAL
        },
        reason = item.reason,
    )
}
