package dev.nightjar.mast.research.write

import dev.nightjar.mast.dal.api.plugin.TxnId

/** A write gate that is open, or closed when [open] is false. */
internal fun gate(open: Boolean = true): WriteGate = WriteGate { open }

/** Keeps every audit row, or fails every row when [fail] is true. */
internal class RecordingAudit(var fail: Boolean = false) : ResearchWriteAudit {
    val rows = mutableListOf<ResearchWriteAuditEntry>()
    override suspend fun record(entry: ResearchWriteAuditEntry) {
        if (fail) throw IllegalStateException("database closed")
        rows += entry
    }
}

/** Answers every write with [answer] and keeps the requests. */
internal class ScriptedSubmitter(
    var answer: (ResearchWriteRequest) -> ResearchWriteOutcome,
    var records: List<ResearchWriteRecord> = emptyList(),
) : ResearchWriteSubmitter {
    val requests = mutableListOf<ResearchWriteRequest>()
    override suspend fun submit(request: ResearchWriteRequest): ResearchWriteOutcome {
        requests += request
        return answer(request)
    }

    override suspend fun recent(limit: Int): List<ResearchWriteRecord> = records.take(limit)
}

internal val TXN = TxnId(42L)

internal fun nvWrite(target: String = "/nv/item_files/modem/lte/test_knob", next: Byte = 1): ResearchWriteRequest =
    ResearchWriteRequest(WriteKind.NV_ITEM, target, previous = byteArrayOf(0), next = byteArrayOf(next))
