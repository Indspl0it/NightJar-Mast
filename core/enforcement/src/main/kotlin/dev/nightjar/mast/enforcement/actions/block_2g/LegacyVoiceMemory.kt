package dev.nightjar.mast.enforcement.actions.block_2g

import dev.nightjar.mast.core.api.action.ActionPlugin
import dev.nightjar.mast.core.api.model.entity.JournalRecord
import dev.nightjar.mast.core.api.model.policy.JournalState
import dev.nightjar.mast.core.api.service.platform.Clock
import dev.nightjar.mast.core.api.store.JournalStore
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.enforcement.actions.root_toggle.RootTogglePort
import dev.nightjar.mast.enforcement.actions.root_toggle.ToggleMemoryCodec
import dev.nightjar.mast.enforcement.mechanisms.rootbinder.RootToggle
import dev.nightjar.mast.enforcement.restore.JournalPages
import dev.nightjar.mast.enforcement.runtime.EnforcementEvents
import dev.nightjar.mast.enforcement.runtime.EnforcementLog
import dev.nightjar.mast.enforcement.runtime.EnforcementRuntime
import dev.nightjar.mast.enforcement.runtime.TransactionOutcome
import dev.nightjar.mast.enforcement.runtime.TxnIdSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import javax.inject.Provider

/**
 * Reads the file of the first version of the voice guard once. That version kept the old VoLTE
 * value of a SIM in a file, outside the journal. For each SIM in the file whose VoLTE now differs
 * from the old value, the change goes into the enforcement journal as one record: the old value is
 * the previous value, the value now is the new value. The runtime settles the record, so Restore
 * everything and the restore of the voice guard put the old value back. The migration itself
 * writes no VoLTE value. The file is deleted after that.
 *
 * A record is made once for each SIM. A start of the app that stops before the file is deleted
 * finds the record by its trigger and does not make a second one.
 */
class LegacyVoiceMemory(
    private val file: File,
    private val toggles: RootTogglePort,
    private val journal: JournalStore,
    private val runtime: Provider<EnforcementRuntime>,
    private val action: ActionPlugin,
    private val clock: Clock,
    private val log: EnforcementLog,
) {
    /** Adopts the old values into the journal and deletes the file. True when the file is gone. */
    suspend fun migrate(): Boolean {
        val text = try {
            withContext(Dispatchers.IO) { if (file.isFile) file.readText(Charsets.UTF_8) else null }
        } catch (e: CancellationException) {
            throw e
        } catch (_: IOException) {
            return false
        } ?: return true
        // A file that cannot be decoded holds no value that can be put back.
        val memory = ToggleMemoryCodec.decode(text)
        // The old guard wrote the file when it turned VoLTE on, so its time is the time of the change.
        // The record gets that time, so Restore everything (newest first) reverts a 2G block that
        // came later before this VoLTE record. Without a time, the record starts now.
        val changedMs = withContext(Dispatchers.IO) { file.lastModified() }
        val adopted = try {
            adoptedSlots()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.warn("legacy voice memory: the journal cannot be read, so the file stays.", e)
            return false
        }
        var settled = true
        for ((key, entry) in memory?.entries.orEmpty()) {
            val slot = key.removePrefix(KEY_PREFIX).toIntOrNull()?.takeIf { key.startsWith(KEY_PREFIX) } ?: continue
            val prior = entry.held[RootToggle.IMS_VOLTE.code] ?: continue
            if (!adopt(slot, prior, adopted[slot], changedMs)) settled = false
        }
        if (!settled) return false
        return try {
            withContext(Dispatchers.IO) { file.delete() }
        } catch (e: CancellationException) {
            throw e
        } catch (_: SecurityException) {
            false
        }
    }

    /** The newest record of each SIM that an earlier run of the migration made. */
    private suspend fun adoptedSlots(): Map<Int, JournalRecord> {
        val found = HashMap<Int, JournalRecord>()
        JournalPages.forEachPage(journal) { page ->
            for (record in page) {
                val sim = record.sim ?: continue
                if (record.trigger != TRIGGER || record.featureId != VolteGuardAction.FEATURE_ID) continue
                found.putIfAbsent(sim.index, record)
            }
        }
        return found
    }

    /** True when the SIM needs nothing more: nothing to put back, or the change is in the journal and settled. */
    private suspend fun adopt(slot: Int, prior: Boolean, earlier: JournalRecord?, changedMs: Long): Boolean {
        if (earlier != null) return settle(earlier)
        val now = toggles.read(RootToggle.IMS_VOLTE, slot) ?: return false
        if (now == prior) return true
        if (!TxnIdSource.PROCESS.seedFrom(journal, log)) return false
        val record = try {
            JournalRecord(
                txnId = TxnIdSource.PROCESS.next(clock.wallMs()),
                featureId = VolteGuardAction.FEATURE_ID,
                actionId = action.meta.id,
                mechanism = VolteGuardAction.MECHANISM,
                target = EnforcementEvents.targetText(VolteGuardAction.targetOf(slot)),
                sim = SimSlot(slot),
                prevValue = text(prior),
                newValue = text(now),
                state = JournalState.BEGUN,
                trigger = TRIGGER,
                begunMs = begunMs(changedMs),
            )
        } catch (e: IllegalArgumentException) {
            log.warn("legacy voice memory: the record is not in canonical form.", e)
            return false
        }
        val persisted = try {
            journal.begin(record)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.warn("legacy voice memory: the record cannot be stored.", e)
            false
        }
        if (!persisted) return false
        return settle(record)
    }

    /** Settles an open record with the runtime. A record that is not open is settled already. */
    private suspend fun settle(record: JournalRecord): Boolean {
        if (record.state != JournalState.BEGUN) return true
        return when (runtime.get().resolve(record, action)) {
            // The value is the new value (committed), the old value (aborted) or another value (failed).
            // In each case no open change of the old guard is left to adopt.
            is TransactionOutcome.Committed, is TransactionOutcome.Aborted, is TransactionOutcome.Failed -> true
            // The value cannot be read now. The record stays open and the next start settles it.
            else -> false
        }
    }

    /** The time of the file when it is known and not in the future, else now. */
    private fun begunMs(changedMs: Long): Long {
        val now = clock.wallMs()
        return if (changedMs in 1 until now) changedMs else now
    }

    private fun text(enabled: Boolean): String = if (enabled) VolteGuardAction.ON else VolteGuardAction.OFF

    companion object {
        /** The name of the file in the no-backup folder. */
        const val FILE_NAME: String = "volte-guard.txt"

        /** The trigger text of the journal records that this migration makes. */
        const val TRIGGER: String = "legacy_voice_memory"

        private const val KEY_PREFIX = "volte_guard_sim"
    }
}
