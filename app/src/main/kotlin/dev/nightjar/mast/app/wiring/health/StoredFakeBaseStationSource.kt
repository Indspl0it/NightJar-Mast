package dev.nightjar.mast.app.wiring.health

import dev.nightjar.mast.core.api.analyzer.descriptor.AnalyzerDescriptor
import dev.nightjar.mast.core.api.event.EventType
import dev.nightjar.mast.core.api.security.NjLog
import dev.nightjar.mast.store.api.FindingDao
import dev.nightjar.mast.ui.health.vm.FakeBaseStationSource
import dev.nightjar.mast.ui.health.vm.FakeBaseStationUse
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withContext

/**
 * The fake base station reports of the modem check, from the stored live findings of its signals.
 * A modem that blocks a fake base station sends one normalized blocked-base-station event per report
 * (on the reference phone the OEM key-log hook delivers it), and each valid report makes one finding.
 *
 * The signals are not written here. They come from the installed detector descriptors that consume
 * the blocked-base-station event, so a new or renamed detector needs no code change. The window is
 * the last 7 days up to [nowMs].
 *
 * A failed read gives null (not known), never 0, and logs the cause once. No detector that consumes
 * the event also gives null: the phone has no such check, so there is no count to show.
 *
 * @param findings the finding store.
 * @param signals the signal keys to count. It is called on [io], because the descriptors can be read
 *   from the app assets on first use.
 * @param io the dispatcher of the store read.
 * @param nowMs the clock.
 */
class StoredFakeBaseStationSource(
    private val findings: FindingDao,
    private val signals: () -> Set<String>,
    private val io: CoroutineContext,
    private val nowMs: () -> Long = System::currentTimeMillis,
) : FakeBaseStationSource {
    override suspend fun lastWeek(): FakeBaseStationUse? = try {
        val now = nowMs()
        withContext(io) {
            val keys = signals()
            if (keys.isEmpty()) {
                null
            } else {
                // A finding row has one signal, so the per-key lists never share a row.
                val rows = keys.flatMap { key -> findings.findingsBySignal(key, now - WEEK_MS, now) }
                FakeBaseStationUse(count = rows.size, latestMs = rows.maxOfOrNull { it.tsMs })
            }
        }
    } catch (error: CancellationException) {
        throw error
    } catch (@Suppress("TooGenericExceptionCaught") error: Exception) {
        NjLog.w(LOG_TAG, "The fake base station finding read failed (${error.javaClass.simpleName}).", error)
        null
    }

    companion object {
        const val WEEK_MS: Long = 7L * 24 * 60 * 60 * 1000
        private const val LOG_TAG: String = "NightJarHealth"

        /**
         * The signal keys of the detectors in [descriptors] that consume the blocked-base-station event:
         * each declared signal key and the emitted reason, each key once.
         */
        fun signalsOf(descriptors: List<AnalyzerDescriptor>): Set<String> = descriptors
            .filter { EventType.FAKE_BS_BLOCKED in it.consumedEventTypes }
            .flatMap { descriptor -> descriptor.signals.map { it.key } + listOfNotNull(descriptor.emit?.reason) }
            .filter { it.isNotBlank() }
            .toSet()
    }
}
