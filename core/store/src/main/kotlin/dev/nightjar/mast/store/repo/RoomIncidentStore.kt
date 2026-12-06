package dev.nightjar.mast.store.repo

import androidx.room.withTransaction
import androidx.sqlite.db.SimpleSQLiteQuery
import dev.nightjar.mast.core.api.model.detection.CategoryCounts
import dev.nightjar.mast.core.api.model.detection.Finding
import dev.nightjar.mast.core.api.model.detection.GateId
import dev.nightjar.mast.core.api.model.detection.Incident
import dev.nightjar.mast.core.api.model.detection.IncidentId
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.InfoFold
import dev.nightjar.mast.core.api.model.detection.InfoFolds
import dev.nightjar.mast.core.api.model.detection.RawSeverity
import dev.nightjar.mast.core.api.model.detection.SignalClass
import dev.nightjar.mast.core.api.model.detection.UserVerdict
import dev.nightjar.mast.core.api.model.detection.Verdict
import dev.nightjar.mast.core.api.model.detection.defaultSignalClass
import dev.nightjar.mast.core.api.model.entity.JournalRecord
import dev.nightjar.mast.core.api.model.policy.JournalState
import dev.nightjar.mast.core.api.store.IncidentStore
import dev.nightjar.mast.core.api.store.JournalStore
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.dal.api.plugin.TxnId
import dev.nightjar.mast.store.api.CellKey
import dev.nightjar.mast.store.api.FindingEvidenceRow
import dev.nightjar.mast.store.api.FindingRow
import dev.nightjar.mast.store.api.IncidentActionRow
import dev.nightjar.mast.store.api.IncidentCellRow
import dev.nightjar.mast.store.api.IncidentGateRow
import dev.nightjar.mast.store.api.IncidentRow
import dev.nightjar.mast.store.api.IncidentState
import dev.nightjar.mast.store.db.NightJarDatabase
import dev.nightjar.mast.store.incidents.InfoDailyCountEntity
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.mapLatest
import nightjar.contract.v1.Confidence
import java.security.MessageDigest
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeParseException
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The Room-backed [IncidentStore] over the incident group tables.
 *
 * How the model maps to the tables:
 * - `incidents` holds the incident row. The verdict codes, the state, the wall-clock span, the fold
 *   count, the user verdict and the review time map one to one. `verdict_max` keeps the highest
 *   verdict that was ever stored. `signature_hash` is a SHA-256 of the incident type, the signal
 *   keys and the tower clusters.
 * - `incident_sims` links the SIM rows of the real slots. A slot with no `sims` row at the
 *   incident start cannot be linked; the slot then comes back from the findings of that slot.
 *   An incident with no linked SIM and no SIM finding comes back as device-wide.
 * - `incident_cells` holds each cell in the role "serving". The first cell is also the primary
 *   cell. Cells come back with the primary cell first, then the others in key order.
 * - `incident_gates` holds one row per applied gate. A gate that stays keeps its first fired time.
 * - `incident_actions` holds one row per journal transaction. An action row is history: a later
 *   upsert without the transaction does not remove it. A transaction with no journal row cannot be
 *   linked and is skipped. The feature, the outcome and the initiator come from the journal
 *   record of the transaction; each upsert refreshes the outcome. A value the journal does not
 *   tell is "unknown", never a guess.
 * - `findings` holds each finding. The fields without a column go into the gate column, see
 *   [FindingCodec]. `finding_evidence` links the `events` rows of each evidence sequence number
 *   near the finding time, so retention keeps the evidence events. A sequence number is unique
 *   only per source and boot, so one row is linked for each number: of the rows in the window that
 *   belong to the SIM of the finding (or to no SIM), the nearest to the finding time. The
 *   triggering event matches on its source and backend too. An event that is not yet committed
 *   when the finding is written stays unlinked; the sequence numbers stay in the detail.
 *
 * The tables hold no elapsed real time. [Incident.startNs], [Incident.endNs] and
 * [Finding.tsElapsedNs] come back recomputed from the wall-clock times against the current boot,
 * as the model allows. [Incident.endNs] is never before [Incident.startNs].
 *
 * Findings come back ordered by wall-clock time, then by insertion order. Rows that do not decode
 * (an unknown incident type, verdict or severity, or a time before the epoch) are left out.
 *
 * Every write runs in one transaction.
 */
@Singleton
class RoomIncidentStore @Inject constructor(
    private val db: NightJarDatabase,
    private val clock: StoreRepoClock,
    private val journal: JournalStore,
) : IncidentStore {

    override suspend fun upsert(incident: Incident): IncidentId {
        require(incident.id.value >= 0) { "An incident ID cannot be negative: ${incident.id.value}" }
        return db.withTransaction { write(incident) }
    }

    override suspend fun addFindings(id: IncidentId, findings: List<Finding>) {
        if (findings.isEmpty()) return
        db.withTransaction<Unit> {
            val row = db.incidentDao().incident(id.value) ?: return@withTransaction
            val current = load(row, ClockReading.of(clock)) ?: return@withTransaction
            val added = findings.distinct().filter { wanted -> current.signals.none { sameFinding(it, wanted) } }
            if (added.isNotEmpty()) write(current.copy(signals = current.signals + added))
        }
    }

    // The reads run without a transaction: in WAL mode a read sees one snapshot per statement and runs
    // beside the writer. A transaction would hold the one write connection for the whole read, and every
    // other read and write of the store would wait behind it. A list costs one statement per table.

    override suspend fun get(id: IncidentId): Incident? =
        db.incidentDao().incident(id.value)?.let { loadAll(listOf(it), ClockReading.of(clock), withFindings = true).firstOrNull() }

    override suspend fun getMany(ids: Collection<IncidentId>): List<Incident> {
        if (ids.isEmpty()) return emptyList()
        val rows = db.incidentDao().incidentsByIds(ids.map { it.value })
        return loadAll(rows, ClockReading.of(clock), withFindings = true)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    override fun observeOpen(): Flow<List<Incident>> = combine(
        db.incidentDao().observeIncidents(IncidentState.OPEN),
        db.invalidationTracker.createFlow(*CHILD_TABLES, emitInitialState = true),
    ) { rows, _ -> rows }
        .conflate()
        .mapLatest { rows ->
            loadAll(rows.filter { it.state == IncidentState.OPEN }, ClockReading.of(clock), withFindings = true)
                .sortedWith(NEWEST_FIRST)
        }
        .distinctUntilChanged()

    override suspend fun list(fromMs: Long, toMs: Long, limit: Int): List<Incident> =
        listIncidents(fromMs, toMs, limit, withFindings = true)

    override suspend fun listSummaries(fromMs: Long, toMs: Long, limit: Int): List<Incident> =
        listIncidents(fromMs, toMs, limit, withFindings = false)

    override suspend fun listAlerts(fromMs: Long, toMs: Long, limit: Int): List<Incident> =
        listAlertRows(fromMs, toMs, limit, withFindings = true)

    override suspend fun listAlertSummaries(fromMs: Long, toMs: Long, limit: Int): List<Incident> =
        listAlertRows(fromMs, toMs, limit, withFindings = false)

    private suspend fun listAlertRows(fromMs: Long, toMs: Long, limit: Int, withFindings: Boolean): List<Incident> {
        require(limit >= 1) { "The limit must be 1 or more: $limit" }
        if (fromMs > toMs) return emptyList()
        // The verdict filter runs before the limit, so Info incidents never push an alert out of the window.
        val ids = db.incidentDao().incidentIds(
            SimpleSQLiteQuery(LIST_ALERT_IDS_LIMIT_SQL, arrayOf<Any>(Verdict.INFO.code, fromMs, toMs, limit)),
        )
        val rows = db.incidentDao().incidentsByIds(ids)
        return loadAll(rows, ClockReading.of(clock), withFindings = withFindings).sortedWith(NEWEST_FIRST)
    }

    override suspend fun incidentsForCell(cellKey: String, limit: Int): List<Incident> {
        require(limit >= 1) { "The limit must be 1 or more: $limit" }
        val ids = db.incidentDao().incidentIds(SimpleSQLiteQuery(LIST_IDS_OF_CELL_SQL, arrayOf<Any>(cellKey, limit)))
        val rows = db.incidentDao().incidentsByIds(ids)
        return loadAll(rows, ClockReading.of(clock), withFindings = false).sortedWith(NEWEST_FIRST)
    }

    override suspend fun listSummariesOfType(type: IncidentType, fromMs: Long, toMs: Long, limit: Int): List<Incident> =
        listIncidents(fromMs, toMs, limit, withFindings = false, kind = type.key)

    /**
     * The live Info incidents of the range (read by the verdict column, so incidents of other
     * verdicts are not loaded), folded by local day, joined with the daily counts of Info
     * incidents that retention already aged out. A damaged count row (a bad date, an unknown type,
     * a damaged SIM text or a count below 1) is left out.
     */
    override suspend fun infoFolds(fromMs: Long, toMs: Long, zone: ZoneId): List<InfoFold> {
        if (fromMs > toMs) return emptyList()
        val ids = db.incidentDao().incidentIds(
            SimpleSQLiteQuery(LIST_INFO_IDS_SQL, arrayOf<Any>(Verdict.INFO.code, fromMs, toMs)),
        )
        val live = loadAll(db.incidentDao().incidentsByIds(ids), ClockReading.of(clock), withFindings = false)
        val fromDay = InfoFolds.dayOf(fromMs.coerceIn(0L, MAX_EPOCH_MS), zone).toString()
        val toDay = InfoFolds.dayOf(toMs.coerceIn(0L, MAX_EPOCH_MS), zone).toString()
        val rolled = db.infoDailyCountDao().between(fromDay, toDay).mapNotNull { it.toFold() }
        return InfoFolds.fold(live, zone, rolled)
    }

    override suspend fun categoryCounts(fromMs: Long, toMs: Long, zone: ZoneId): CategoryCounts {
        if (fromMs > toMs) return CategoryCounts.EMPTY
        val ids = db.incidentDao().incidentIds(
            SimpleSQLiteQuery(LIST_ALERT_IDS_SQL, arrayOf<Any>(Verdict.INFO.code, fromMs, toMs)),
        )
        val alerts = loadAll(db.incidentDao().incidentsByIds(ids), ClockReading.of(clock), withFindings = false)
        return CategoryCounts.of(alerts, infoFolds(fromMs, toMs, zone))
    }

    /** The fold of one daily count row, or null when the row is damaged. */
    private fun InfoDailyCountEntity.toFold(): InfoFold? {
        val date = try {
            LocalDate.parse(day)
        } catch (_: DateTimeParseException) {
            return null
        }
        val type = IncidentType.fromKey(kind) ?: return null
        val slots = InfoFolds.decodeSims(sims) ?: return null
        if (findingCount < 1 || startMs < 0) return null
        return InfoFold(
            day = date,
            type = type,
            sims = slots,
            count = findingCount.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
            firstMs = startMs,
            lastMs = maxOf(startMs, endMs),
        )
    }

    private suspend fun listIncidents(
        fromMs: Long,
        toMs: Long,
        limit: Int,
        withFindings: Boolean,
        kind: String? = null,
    ): List<Incident> {
        require(limit >= 1) { "The limit must be 1 or more: $limit" }
        if (fromMs > toMs) return emptyList()
        // The type filter runs before the limit, so a rare type is found among many other incidents.
        val query = if (kind == null) {
            SimpleSQLiteQuery(LIST_IDS_SQL, arrayOf<Any>(fromMs, toMs, limit))
        } else {
            SimpleSQLiteQuery(LIST_IDS_OF_KIND_SQL, arrayOf<Any>(kind, fromMs, toMs, limit))
        }
        val ids = db.incidentDao().incidentIds(query)
        val rows = db.incidentDao().incidentsByIds(ids)
        return loadAll(rows, ClockReading.of(clock), withFindings).sortedWith(NEWEST_FIRST)
    }

    override suspend fun markReviewed(id: IncidentId) {
        db.withTransaction<Unit> {
            val row = db.incidentDao().incident(id.value) ?: return@withTransaction
            if (row.reviewedMs == null) db.incidentDao().updateIncident(row.copy(reviewedMs = clock.wallMs()))
        }
    }

    override suspend fun setUserVerdict(id: IncidentId, verdict: UserVerdict) {
        db.withTransaction<Unit> {
            val row = db.incidentDao().incident(id.value) ?: return@withTransaction
            if (row.userVerdict == verdict.key) return@withTransaction
            val at = if (verdict.key == null) null else clock.wallMs()
            db.incidentDao().updateIncident(row.copy(userVerdict = verdict.key, userVerdictMs = at))
        }
    }

    // ----- Write path (inside a transaction) -----

    private suspend fun write(incident: Incident): IncidentId {
        val incidents = db.incidentDao()
        val nowMs = clock.wallMs()
        val existing = if (incident.id.value == 0L) null else incidents.incident(incident.id.value)
        val cellKeys = incident.cells.mapNotNull { CellKey.of(it) }.distinct()
        val userVerdictKey = incident.userVerdict.key
        val row = IncidentRow(
            id = existing?.id ?: incident.id.value,
            kind = incident.type.key,
            verdict = incident.verdict.code,
            verdictMax = maxOf(existing?.verdictMax ?: incident.verdict.code, incident.verdict.code),
            verdictPreGate = incident.verdictBeforeGates.code,
            state = if (incident.open) IncidentState.OPEN else IncidentState.CLOSED,
            signatureHash = signatureOf(incident),
            primaryCellKey = cellKeys.firstOrNull(),
            openedMs = incident.startEpochMs,
            lastMs = incident.endEpochMs,
            closedMs = if (incident.open) null else existing?.closedMs ?: nowMs,
            foldCount = incident.foldCount,
            userVerdict = userVerdictKey,
            userVerdictMs = when {
                userVerdictKey == null -> null
                existing?.userVerdict == userVerdictKey -> existing.userVerdictMs ?: nowMs
                else -> nowMs
            },
            reviewedMs = if (incident.reviewed) existing?.reviewedMs ?: nowMs else null,
            ruleVersion = existing?.ruleVersion ?: RULE_VERSION,
        )
        val id = if (existing == null) incidents.insertIncident(row) else row.id.also { incidents.updateIncident(row) }

        writeSims(id, incident)
        exec("DELETE FROM incident_cells WHERE incident_id = ?", id)
        incidents.addCells(cellKeys.map { IncidentCellRow(incidentId = id, cellKey = it, role = ROLE_SERVING) })
        writeGates(id, incident.gatesApplied, nowMs)
        writeActions(id, incident.actionsTaken, nowMs)
        writeFindings(id, incident.type, incident.signals)
        return IncidentId(id)
    }

    private suspend fun writeSims(id: Long, incident: Incident) {
        exec("DELETE FROM incident_sims WHERE incident_id = ?", id)
        val simIds = incident.sims.filterNot { it.isDevice }
            .mapNotNull { db.eventDao().simIdForSlot(it, incident.startEpochMs) }
            .distinct()
        db.incidentDao().addSims(id, simIds)
    }

    private suspend fun writeGates(id: Long, gates: Set<GateId>, nowMs: Long) {
        val incidents = db.incidentDao()
        val before = incidents.gates(id).associateBy { it.gateId }
        exec("DELETE FROM incident_gates WHERE incident_id = ?", id)
        for (gate in gates.sortedBy { it.id }) {
            val kept = before[gate.id]
            incidents.putGate(
                IncidentGateRow(
                    incidentId = id,
                    gateId = gate.id,
                    firedMs = kept?.firedMs ?: nowMs,
                    detail = kept?.detail,
                ),
            )
        }
    }

    /**
     * Links each journal transaction of [txns] to incident [id]. The feature, the outcome and who
     * started it come from the journal record of the transaction, never from a guess. A row that is
     * already linked gets the current outcome of its record, so a later revert shows. A record that
     * cannot be read gives [UNKNOWN] for the values it would give.
     */
    private suspend fun writeActions(id: Long, txns: List<TxnId>, nowMs: Long) {
        val incidents = db.incidentDao()
        val linked = incidents.actions(id).filter { it.journalTxn != null }.associateBy { it.journalTxn }
        val written = HashSet<String>()
        for (txn in txns.distinct()) {
            val text = txn.toText()
            if (!written.add(text) || !journalHas(text)) continue
            val record = journal.get(txn)
            val outcome = outcomeOf(record)
            val existing = linked[text]
            if (existing != null) {
                if (existing.outcome != outcome) updateOutcome(existing.id, outcome)
                continue
            }
            incidents.insertAction(
                IncidentActionRow(
                    incidentId = id,
                    featureId = record?.featureId ?: UNKNOWN,
                    journalTxn = text,
                    initiatedBy = initiatedByOf(record),
                    outcome = outcome,
                    tsMs = record?.begunMs ?: nowMs,
                ),
            )
        }
    }

    private fun updateOutcome(actionId: Long, outcome: String) {
        db.openHelper.writableDatabase.compileStatement(UPDATE_OUTCOME_SQL).use { statement ->
            statement.bindString(1, outcome)
            statement.bindLong(2, actionId)
            statement.executeUpdateDelete()
        }
    }

    /**
     * Makes the finding rows of incident [id] hold exactly [signals]. A stored row that decodes to a
     * wanted finding is kept with its id; the other stored rows are deleted and the missing findings
     * are inserted.
     */
    private suspend fun writeFindings(id: Long, incidentType: IncidentType, signals: List<Finding>) {
        val now = ClockReading.of(clock)
        val stored = db.findingDao().findingsForIncident(id).map { row ->
            row to decodeFinding(row, incidentType, now)
        }.toMutableList()
        for (finding in signals) {
            val match = stored.indexOfFirst { (_, decoded) -> decoded != null && sameFinding(decoded, finding) }
            if (match >= 0) {
                stored.removeAt(match)
                continue
            }
            insertFinding(id, finding)
        }
        for ((row, _) in stored) exec("DELETE FROM findings WHERE id = ?", row.id)
    }

    private suspend fun insertFinding(incidentId: Long, finding: Finding) {
        val simId = if (finding.sim.isDevice) null else db.eventDao().simIdForSlot(finding.sim, finding.tsEpochMs)
        val findingId = db.findingDao().insertFinding(
            FindingRow(
                incidentId = incidentId,
                analyzerId = finding.analyzerId,
                analyzerVersion = finding.analyzerVersion,
                analyzerOrigin = ORIGIN_BUNDLED,
                signalId = finding.signalKey,
                severity = finding.rawSeverity.key,
                strength = finding.signalClass.key,
                reasonKey = finding.reason,
                simId = simId,
                cellKey = finding.cellKey?.let { CellKey.of(it) },
                tsMs = finding.tsEpochMs,
                gatesEvaluated = FindingCodec.encode(finding),
                replayRunId = null,
            ),
        )
        val evidence = finding.evidenceSeqs.distinct().mapIndexedNotNull { index, seq ->
            eventIdFor(seq, finding, simId)?.let { eventId ->
                FindingEvidenceRow(findingId = findingId, eventId = eventId, seq = index)
            }
        }
        db.findingDao().insertEvidence(evidence)
    }

    /** The sequence numbers of the `events` rows [eventIds], in that order. Rows that aged out are left out. */
    private fun seqsOfEvents(eventIds: List<Long>): List<Long> = eventIds.mapNotNull { id ->
        db.openHelper.writableDatabase.query(EVENT_SEQ_SQL, arrayOf<Any?>(id)).use { cursor ->
            if (cursor.moveToFirst()) cursor.getLong(0) else null
        }
    }.distinct()

    /**
     * The `events` row ID of the evidence event with the sequence number [seq] of [finding], or null
     * when no row fits. A sequence number is unique only per boot and source, so a match on the
     * number alone can name an event of another source. A row must pass these tests:
     * - It lies from [EVIDENCE_LOOKBACK_MS] before the finding time to [EVIDENCE_LOOKAHEAD_MS] after it.
     * - It belongs to the SIM of the finding, or to no SIM (a device-wide event, which every SIM
     *   lane also sees). A device-wide finding takes only rows of no SIM. [simId] is the SIM row of
     *   the finding.
     * - For the triggering event of the finding, whose source and backend the finding names, the
     *   source and the backend must be the same. Such an event that is not committed yet stays
     *   unlinked, and no event of another source takes its place.
     *
     * Of the rows that remain, the row nearest to the finding time wins, then the newest row. One
     * row is linked for one number. A number with no fitting row stays unlinked; the finding keeps
     * the number itself, so the evidence list never loses it.
     */
    private fun eventIdFor(seq: Long, finding: Finding, simId: Long?): Long? {
        val args = ArrayList<Any?>(MAX_EVIDENCE_ARGS)
        val sql = StringBuilder(EVENT_ID_SQL)
        args += seq
        args += saturatingSubtract(finding.tsEpochMs, EVIDENCE_LOOKBACK_MS)
        args += saturatingAdd(finding.tsEpochMs, EVIDENCE_LOOKAHEAD_MS)
        if (simId == null) {
            sql.append(" AND sim_id IS NULL")
        } else {
            sql.append(" AND (sim_id IS NULL OR sim_id = ?)")
            args += simId
        }
        val source = finding.sourceEventSource
        val backend = finding.sourceEventBackend
        if (finding.sourceEventSeq == seq && source != null && backend != null) {
            sql.append(" AND source = ? AND backend = ?")
            args += source
            args += backend
        }
        sql.append(" ORDER BY ABS(ts_ms - ?) ASC, id DESC LIMIT 1")
        args += finding.tsEpochMs
        return db.openHelper.writableDatabase.query(sql.toString(), args.toTypedArray()).use { cursor ->
            if (cursor.moveToFirst()) cursor.getLong(0) else null
        }
    }

    // ----- Read path (no transaction) -----

    /** One incident with all its parts, for the write path (inside a transaction). */
    private suspend fun load(row: IncidentRow, now: ClockReading): Incident? =
        loadAll(listOf(row), now, withFindings = true).firstOrNull()

    /**
     * The incidents of [rows], one statement per child table for the whole list. With [withFindings]
     * false the findings stay out of [Incident.signals] (a summary). A summary still reads the findings
     * of an incident that has no linked SIM, because its SIM slots come from them. Rows that do not
     * decode are left out. The order of [rows] is kept.
     */
    private suspend fun loadAll(rows: List<IncidentRow>, now: ClockReading, withFindings: Boolean): List<Incident> {
        if (rows.isEmpty()) return emptyList()
        val ids = rows.map { it.id }
        val incidents = db.incidentDao()
        val cells = incidents.cellsFor(ids)
        val gates = incidents.gatesFor(ids)
        val actions = incidents.actionsFor(ids)
        val simIds = incidents.simIdsFor(ids)
        val slots = SlotCache()
        val linked = HashMap<Long, Set<SimSlot>>()
        for (id in ids) linked[id] = simIds[id].orEmpty().mapNotNullTo(LinkedHashSet()) { slots.slotOf(it) }
        val findingIds = if (withFindings) ids else ids.filter { linked[it].isNullOrEmpty() }
        val storedFindings = if (findingIds.isEmpty()) emptyMap() else db.findingDao().findingsForIncidents(findingIds)
        val decoded = decodeFindings(rows, storedFindings, now, slots)
        return rows.mapNotNull { row ->
            val signals = decoded[row.id].orEmpty()
            assemble(
                row = row,
                now = now,
                signals = if (withFindings) signals else emptyList(),
                sims = simsOf(linked[row.id].orEmpty(), signals),
                cells = cells[row.id].orEmpty(),
                gates = gates[row.id].orEmpty(),
                actions = actions[row.id].orEmpty(),
            )
        }
    }

    private fun assemble(
        row: IncidentRow,
        now: ClockReading,
        signals: List<Finding>,
        sims: Set<SimSlot>,
        cells: List<IncidentCellRow>,
        gates: List<IncidentGateRow>,
        actions: List<IncidentActionRow>,
    ): Incident? {
        val type = IncidentType.fromKey(row.kind) ?: return null
        val verdict = Verdict.fromCode(row.verdict) ?: return null
        val verdictBeforeGates = Verdict.fromCode(row.verdictPreGate) ?: return null
        if (row.openedMs < 0 || row.lastMs < 0) return null
        val cellRows = cells.map { it.cellKey }.distinct()
        val primary = row.primaryCellKey?.takeIf { it in cellRows }
        val orderedCells = listOfNotNull(primary) + cellRows.filter { it != primary }.sorted()
        val startNs = now.elapsedNsAt(row.openedMs)
        return try {
            Incident(
                id = IncidentId(row.id),
                type = type,
                verdict = verdict,
                verdictBeforeGates = verdictBeforeGates,
                sims = sims,
                cells = orderedCells.mapNotNull { CellKey.toProto(it) },
                startNs = startNs,
                endNs = maxOf(startNs, now.elapsedNsAt(row.lastMs)),
                startEpochMs = row.openedMs,
                endEpochMs = row.lastMs,
                open = row.state == IncidentState.OPEN,
                foldCount = maxOf(1, row.foldCount),
                signals = signals,
                gatesApplied = gates.mapNotNullTo(LinkedHashSet()) { GateId.fromId(it.gateId) },
                actionsTaken = actions
                    .mapNotNull { action -> action.journalTxn?.let { TxnId.parse(it) } }
                    .distinct(),
                userVerdict = UserVerdict.fromKey(row.userVerdict) ?: UserVerdict.NONE,
                reviewed = row.reviewedMs != null,
            )
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    /** The linked SIM slots; else the SIM slots of the findings; else the device. */
    private fun simsOf(linked: Set<SimSlot>, signals: List<Finding>): Set<SimSlot> {
        if (linked.isNotEmpty()) return linked
        val fromFindings = signals.map { it.sim }.filterNotTo(LinkedHashSet()) { it.isDevice }
        return fromFindings.ifEmpty { setOf(SimSlot.DEVICE) }
    }

    /**
     * The decoded findings of each incident in [rows] that has stored findings. The evidence links of
     * the findings that have no detail come in one statement; the SIM slots come from [slots].
     */
    private suspend fun decodeFindings(
        rows: List<IncidentRow>,
        stored: Map<Long, List<FindingRow>>,
        now: ClockReading,
        slots: SlotCache,
    ): Map<Long, List<Finding>> {
        if (stored.isEmpty()) return emptyMap()
        val columns = HashMap<Long, DecodedFindingColumn>()
        for (list in stored.values) for (row in list) columns[row.id] = FindingCodec.decode(row.gatesEvaluated)
        val needEvidence = columns.filterValues { it.detail == null }.keys
        val evidence = if (needEvidence.isEmpty()) emptyMap() else db.findingDao().evidenceForFindings(needEvidence)
        val out = HashMap<Long, List<Finding>>()
        for (row in rows) {
            val type = IncidentType.fromKey(row.kind) ?: continue
            val list = stored[row.id] ?: continue
            out[row.id] = list.mapNotNull { finding ->
                val column = columns.getValue(finding.id)
                val sim = column.detail?.sim ?: finding.simId?.let { slots.slotOf(it) } ?: SimSlot.DEVICE
                val seqs = column.detail?.evidenceSeqs
                    ?: seqsOfEvents(evidence[finding.id].orEmpty().map { it.eventId })
                buildFinding(finding, column, type, now, sim, seqs)
            }
        }
        return out
    }

    /** The SIM slot of a SIM row, read once per load. A SIM row with no slot now has none. */
    private inner class SlotCache {
        private val known = HashMap<Long, SimSlot?>()

        suspend fun slotOf(simId: Long): SimSlot? {
            if (known.containsKey(simId)) return known[simId]
            return db.eventDao().slotForSimId(simId).also { known[simId] = it }
        }
    }

    /** One finding with its SIM and evidence read, for the write path. */
    private suspend fun decodeFinding(row: FindingRow, incidentType: IncidentType, now: ClockReading): Finding? {
        if (row.tsMs < 0) return null
        val column = FindingCodec.decode(row.gatesEvaluated)
        val detail = column.detail
        val sim = detail?.sim ?: row.simId?.let { db.eventDao().slotForSimId(it) } ?: SimSlot.DEVICE
        val evidence = detail?.evidenceSeqs ?: seqsOfEvents(db.findingDao().evidence(row.id).map { it.eventId })
        return buildFinding(row, column, incidentType, now, sim, evidence)
    }

    private fun buildFinding(
        row: FindingRow,
        column: DecodedFindingColumn,
        incidentType: IncidentType,
        now: ClockReading,
        sim: SimSlot,
        evidence: List<Long>,
    ): Finding? {
        if (row.tsMs < 0) return null
        val detail = column.detail
        val rawSeverity = RawSeverity.fromKey(row.severity) ?: return null
        return try {
            Finding(
                analyzerId = row.analyzerId,
                analyzerVersion = row.analyzerVersion,
                sim = sim,
                rawSeverity = rawSeverity,
                signalClass = SignalClass.fromKey(row.strength) ?: defaultSignalClass(rawSeverity),
                incidentType = detail?.incidentType ?: incidentType,
                reason = row.reasonKey,
                signalKey = row.signalId,
                phenomenon = detail?.phenomenon ?: row.signalId,
                tags = detail?.tags.orEmpty(),
                clusterKey = detail?.clusterKey ?: Finding.NO_CLUSTER,
                evidenceSeqs = evidence,
                gatesEvaluated = column.gates,
                rateBased = detail?.rateBased ?: false,
                // A row without the detail claims the lowest confidence, never more than it can show.
                confidence = detail?.confidence ?: Confidence.CONFIDENCE_LOW,
                cellKey = row.cellKey?.let { CellKey.toProto(it) },
                tsElapsedNs = now.elapsedNsAt(row.tsMs),
                tsEpochMs = row.tsMs,
                formatArgs = detail?.formatArgs.orEmpty(),
                // The trigger survives a restart, so a reloaded finding still counts once with
                // the other findings of the same event.
                sourceEventSeq = detail?.sourceEventSeq,
                sourceEventSource = detail?.sourceEventSource,
                sourceEventBackend = detail?.sourceEventBackend,
            )
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    // ----- Helpers -----

    private fun exec(sql: String, vararg args: Any) {
        db.openHelper.writableDatabase.execSQL(sql, args)
    }

    private fun journalHas(txnText: String): Boolean =
        db.query(SimpleSQLiteQuery(JOURNAL_HAS_SQL, arrayOf<Any>(txnText))).use { it.moveToFirst() }

    internal companion object {
        /** The rule-set version written to a new incident row. */
        const val RULE_VERSION: String = "1"

        /** The cell role of every incident cell: the model holds the involved serving cells. */
        const val ROLE_SERVING: String = "serving"

        /**
         * The action value when the journal does not tell it. The schema comments list
         * applied | failed | vetoed | reverted for the outcome and user | policy | notification for
         * the initiator; the columns have no check, and no listed value is honest here.
         */
        const val UNKNOWN: String = "unknown"

        const val OUTCOME_APPLIED: String = "applied"
        const val OUTCOME_FAILED: String = "failed"
        const val OUTCOME_VETOED: String = "vetoed"
        const val OUTCOME_REVERTED: String = "reverted"

        const val INITIATED_BY_USER: String = "user"
        const val INITIATED_BY_POLICY: String = "policy"

        private const val UPDATE_OUTCOME_SQL = "UPDATE incident_actions SET outcome = ? WHERE id = ?"

        /**
         * The outcome of the transaction [record]: committed is applied, failed is failed, reverted
         * is reverted, and an abort whose reason names a veto is vetoed. A transaction that is still
         * open, another abort, or a missing record is [UNKNOWN].
         */
        fun outcomeOf(record: JournalRecord?): String = when (record?.state) {
            JournalState.COMMITTED -> OUTCOME_APPLIED
            JournalState.FAILED -> OUTCOME_FAILED
            JournalState.REVERTED -> OUTCOME_REVERTED
            JournalState.ABORTED ->
                if (record?.abortReason?.contains("veto", ignoreCase = true) == true) OUTCOME_VETOED else UNKNOWN
            JournalState.BEGUN, null -> UNKNOWN
        }

        /**
         * Who started the transaction [record], from its journal trigger. The reconciler writes
         * `source:` and the layer that wanted the value, or `user` for the user's own toggle. A preset or
         * an overlay (a trigger rule or an attack response) is the policy; the user's toggle, an
         * override, a research change or a restore-all is the user. A lockdown can come from the user or
         * from a rule, and a missing record or another trigger is [UNKNOWN].
         */
        fun initiatedByOf(record: JournalRecord?): String {
            val trigger = record?.trigger ?: return UNKNOWN
            val source = trigger.removePrefix(SOURCE_TRIGGER_PREFIX)
            return when {
                source == "preset" || source.startsWith("overlay:") || trigger.startsWith("trigger:") -> INITIATED_BY_POLICY
                source == "override" || trigger == "user" || trigger == "research" || trigger == "restore_all" -> INITIATED_BY_USER
                else -> UNKNOWN
            }
        }

        /** The prefix of a reconciler trigger that names the source of the desired value. */
        private const val SOURCE_TRIGGER_PREFIX: String = "source:"

        /** The finding model has no origin. Every stored finding is marked as bundled. */
        const val ORIGIN_BUNDLED: String = "bundled"

        private val CHILD_TABLES = arrayOf(
            "incident_sims",
            "incident_cells",
            "incident_gates",
            "incident_actions",
            "findings",
            "finding_evidence",
            "sims",
        )

        private const val LIST_IDS_SQL =
            "SELECT id FROM incidents WHERE opened_ms >= ? AND opened_ms <= ? ORDER BY opened_ms DESC, id DESC LIMIT ?"

        private const val LIST_IDS_OF_KIND_SQL =
            "SELECT id FROM incidents WHERE kind = ? AND opened_ms >= ? AND opened_ms <= ? " +
                "ORDER BY opened_ms DESC, id DESC LIMIT ?"

        private const val LIST_INFO_IDS_SQL =
            "SELECT id FROM incidents WHERE verdict = ? AND opened_ms >= ? AND opened_ms <= ? " +
                "ORDER BY opened_ms DESC, id DESC"

        private const val LIST_ALERT_IDS_SQL =
            "SELECT id FROM incidents WHERE verdict <> ? AND opened_ms >= ? AND opened_ms <= ? " +
                "ORDER BY opened_ms DESC, id DESC"

        private const val LIST_ALERT_IDS_LIMIT_SQL =
            "SELECT id FROM incidents WHERE verdict <> ? AND opened_ms >= ? AND opened_ms <= ? " +
                "ORDER BY opened_ms DESC, id DESC LIMIT ?"

        /** The last millisecond of year 9999: the latest day that an ISO date text can hold. */
        private const val MAX_EPOCH_MS = 253_402_300_799_999L

        private const val LIST_IDS_OF_CELL_SQL =
            "SELECT id FROM incidents WHERE id IN (SELECT incident_id FROM incident_cells WHERE cell_key = ?) " +
                "ORDER BY opened_ms DESC, id DESC LIMIT ?"

        private const val JOURNAL_HAS_SQL = "SELECT 1 FROM journal WHERE txn_id = ? LIMIT 1"

        // The most bind arguments of the evidence lookup: seq, from, to, SIM, source, backend, time.
        private const val MAX_EVIDENCE_ARGS = 7

        // The fixed start of the evidence lookup. The caller adds the SIM and source tests and the order.
        private const val EVENT_ID_SQL = "SELECT id FROM events WHERE seq = ? AND ts_ms >= ? AND ts_ms <= ?"

        private const val EVENT_SEQ_SQL = "SELECT seq FROM events WHERE id = ?"

        /** How far before a finding its evidence events can be. */
        const val EVIDENCE_LOOKBACK_MS: Long = 24L * 60L * 60L * 1_000L

        /** How far after a finding its evidence events can be (a wall clock that moved back). */
        const val EVIDENCE_LOOKAHEAD_MS: Long = 60L * 1_000L

        /** Newest first: by start time, then by ID. */
        val NEWEST_FIRST: Comparator<Incident> =
            compareByDescending<Incident> { it.startEpochMs }.thenByDescending { it.id.value }

        /**
         * True when [stored] is [wanted] as the tables can hold it: equal apart from the elapsed time,
         * which the tables recompute.
         */
        fun sameFinding(stored: Finding, wanted: Finding): Boolean =
            stored == wanted.copy(tsElapsedNs = stored.tsElapsedNs)

        /** The folding key: incident type, signal keys and tower clusters, sorted, hashed. */
        fun signatureOf(incident: Incident): String {
            val signals = incident.signals.map { it.signalKey }.distinct().sorted()
            val clusters = incident.signals.map { it.clusterKey }
                .filter { it != Finding.NO_CLUSTER }
                .distinct()
                .sorted()
            val text = buildString {
                append(incident.type.key)
                append('|')
                append(signals.joinToString(","))
                append('|')
                append(clusters.joinToString(","))
            }
            val digest = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
            return digest.joinToString("") { "%02x".format(it.toInt() and 0xff) }
        }
    }
}
