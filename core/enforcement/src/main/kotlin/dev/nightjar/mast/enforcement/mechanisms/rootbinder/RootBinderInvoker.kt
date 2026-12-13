package dev.nightjar.mast.enforcement.mechanisms.rootbinder

import dev.nightjar.mast.enforcement.runtime.AndroidEnforcementLog
import dev.nightjar.mast.enforcement.runtime.EnforcementLog
import dev.nightjar.mast.enforcement.snapshot.PutBack
import dev.nightjar.mast.enforcement.snapshot.StockCaptureGate
import dev.nightjar.mast.enforcement.snapshot.StockKeys
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Runs fixed privileged telephony calls through the uid-0 helper ([RootBinderMain]).
 *
 * - Only the calls of [RootBinderRequest] exist. There is no generic command, no shell text from a
 *   caller and no free binder method name.
 * - Requests and responses are protobuf frames on the standard input and output of the helper.
 * - Each call has a timeout of [CALL_TIMEOUT]. On a timeout the helper is stopped, so the blocked
 *   read ends, and the next call starts a new helper.
 * - Calls run one at a time. A call that started runs to its end even when the caller is
 *   cancelled, so a request and its response never get mixed up.
 * - When a binder method throws `UnsupportedOperationException` (the modem does not support the
 *   setting), the result is [RootBinderReasons.MODEM_UNSUPPORTED]. For any other exception it is
 *   [RootBinderReasons.API_THROWS]. In both cases the method is
 *   listed in [unavailable] until a later call of it works.
 * - A helper start that fails (no root, root denied) is not tried again at each call: calls get
 *   [RootBinderReasons.HELPER_UNAVAILABLE] at once until [startPossible] says that an event
 *   happened that can change the answer (app start, unlock, foreground). There is no timer and no
 *   backoff, so a caller that asks often can never start a root process in a loop.
 * - One helper serves many calls: the process starts at the first call and lives as long as the
 *   pipe to the app. It ends when the app closes the pipe ([close]) or dies. There is no idle exit.
 * - A read of a setting ([RootBinderRequest.GetAllowedNetworkTypes], [RootBinderRequest.GetToggle])
 *   that worked is kept for [readCacheMs]. The steps of one
 *   enforcement pass (observe, preflight, apply, verify) read the same setting several times, and
 *   the cache answers the repeats without a binder call. Any call that can change a setting, and
 *   any stop of the helper, drops the cache, so a read after a write always asks the phone. The
 *   radio power read is never kept. The GNSS lock read ([RootBinderRequest.GetGpsLock]) is never
 *   kept: a carrier configuration override reaches the configuration a short time after its call,
 *   so a read that is kept after the call can hold the old value when the change signal comes.
 */
@Singleton
class RootBinderInvoker internal constructor(
    private val launcher: RootHelperLauncher,
    private val io: CoroutineDispatcher,
    private val timeout: Duration,
    private val log: EnforcementLog,
    private val recorder: RootBinderRevertRecorder = RootBinderRevertRecorder.NONE,
    private val clockMs: () -> Long = { System.nanoTime() / NANOS_PER_MS },
    private val readCacheMs: Long = READ_CACHE_MS,
    private val captureGate: StockCaptureGate = StockCaptureGate.NONE,
) {
    @Inject
    constructor(
        launcher: RootHelperLauncher,
        log: AndroidEnforcementLog,
        recorder: RootBinderRevertRecorder,
        captureGate: StockCaptureGate,
    ) : this(
        launcher, Dispatchers.IO, CALL_TIMEOUT, log, recorder,
        captureGate = captureGate,
    )

    private val mutex = Mutex()
    private var helper: RootHelperProcess? = null
    private var nextId = 1L
    private var startFailed = false
    private val unavailableFlow = MutableStateFlow<Map<String, String>>(emptyMap())
    private val readCache = HashMap<RootBinderRequest, CachedRead>()

    /**
     * The binder methods that do not work on this phone, with the reason key
     * ([RootBinderReasons.API_THROWS] or [RootBinderReasons.API_MISSING]). The capability registry
     * shows these calls as unavailable with that reason.
     */
    val unavailable: StateFlow<Map<String, String>> = unavailableFlow.asStateFlow()

    /**
     * Runs [request]. It never throws.
     *
     * A setting change ([RootBinderRequest.SetAllowedNetworkTypes], [RootBinderRequest.SetToggle],
     * [RootBinderRequest.SetSelectionChannels], [RootBinderRequest.SetGpsLock]) goes in this order:
     * 1. It starts the stock snapshot of its scope through [captureGate] and does not wait for it.
     * 2. It reads the value now.
     * 3. It gives [recorder] the request that sets that value back, BEFORE the change, so that the
     *    bridge can put the setting back after the app is uninstalled.
     * 4. It makes the change.
     *
     * The change always runs at once. When the old value cannot be read, the record is not kept, or
     * the snapshot is not finished yet, the change still applies and the log says that the old value
     * was not saved.
     */
    suspend fun call(request: RootBinderRequest): RootBinderResult {
        val putBack = currentCoroutineContext()[PutBack] != null
        return withContext(NonCancellable) {
            val snapshotReady = putBack || changeSlot(request)?.let { captureGate.beforeChange(it.slot) } != false
            locked(request, snapshotReady)
        }
    }

    private suspend fun locked(request: RootBinderRequest, snapshotReady: Boolean): RootBinderResult =
        mutex.withLock {
            val cached = cachedRead(request)
            if (cached != null) return@withLock cached
            val saved = when (val plan = revertOf(request)) {
                Plan.NotNeeded -> true
                is Plan.Unreadable -> {
                    log.warn("Root helper: the old value for ${request.apiName} could not be read (${plan.reason}). It was not saved.")
                    false
                }
                is Revert -> record(request, plan)
            }
            // The change still applies. The user notice comes from the enforcement runtime, once for
            // each change and named by feature; the log keeps the detail here.
            if (saved && !snapshotReady) {
                log.warn("Root helper: ${request.apiName} changed before the stock snapshot finished. The old value may not be saved.")
            }
            val result = exchange(request)
            keepRead(request, result)
            result
        }

    /** The slot of a setting change: null slot for a setting that is not tied to a SIM. Null for a read. */
    private fun changeSlot(request: RootBinderRequest): ChangeSlot? = when (request) {
        is RootBinderRequest.SetAllowedNetworkTypes -> ChangeSlot(request.slot)
        is RootBinderRequest.SetToggle -> ChangeSlot(request.slot)
        is RootBinderRequest.SetSelectionChannels -> ChangeSlot(request.slot)
        is RootBinderRequest.SetGpsLock -> ChangeSlot(request.slot)
        else -> null
    }

    private class ChangeSlot(val slot: Int?)

    /** Gives [recorder] the record of [change]. False when it was not kept. Runs under [mutex]. */
    private suspend fun record(request: RootBinderRequest, change: Revert): Boolean {
        val applied = RootBinderWire.encodeRequest(RootBinderCodec.wireOf(REVERT_REQUEST_ID, request))
        return try {
            // A short request timeout: a bridge that does not answer must not hold the change.
            withTimeoutOrNull(RECORD_TIMEOUT) { recorder.record(change.setting, change.message, applied) } != null
        } catch (e: CancellationException) {
            throw e
        } catch (@Suppress("TooGenericExceptionCaught") e: RuntimeException) {
            log.warn("Root helper: the old value for ${request.apiName} was not kept. The change was made, and the old value was not saved.", e)
            false
        }
    }

    /** What the old value of a setting says about a change: it can be put back, it needs no put-back, or it could not be read. */
    private sealed interface Plan {
        data object NotNeeded : Plan
        data class Unreadable(val reason: String = RootBinderReasons.PRIOR_UNREADABLE) : Plan
    }

    /**
     * The plan of a change whose old value [read] did not give. A read that found no SIM, no root
     * or no helper keeps that reason, because it names the real cause. Any other failure is
     * [RootBinderReasons.PRIOR_UNREADABLE].
     */
    private fun unreadable(read: RootBinderResult): Plan.Unreadable {
        val reason = (read as? RootBinderResult.Unavailable)?.reason
        return if (reason in CAUSE_REASONS) Plan.Unreadable(reason.orEmpty()) else Plan.Unreadable()
    }

    /** The name of a setting and the encoded request that puts back its old value. */
    private class Revert(val setting: String, val message: ByteArray) : Plan

    /**
     * The setting name and the encoded request that puts back the value that [request] replaces,
     * as a [Revert]. [Plan.NotNeeded] when [request] changes no setting or the value already is the
     * requested value. [Plan.Unreadable] when the old value cannot be read or cannot be put back.
     * Runs under [mutex].
     */
    private suspend fun revertOf(request: RootBinderRequest): Plan {
        val (setting, back) = when (request) {
            is RootBinderRequest.SetAllowedNetworkTypes -> {
                val now = exchange(RootBinderRequest.GetAllowedNetworkTypes(request.slot, request.reason))
                val prev = (now as? RootBinderResult.LongValue)?.value ?: return unreadable(now)
                if (prev == request.mask) return Plan.NotNeeded
                val back = try {
                    RootBinderRequest.SetAllowedNetworkTypes(request.slot, request.reason, prev)
                } catch (e: IllegalArgumentException) {
                    return Plan.Unreadable()
                }
                StockKeys.nettype(request.reason.code, request.slot) to back
            }
            is RootBinderRequest.SetToggle -> {
                val now = exchange(RootBinderRequest.GetToggle(request.toggle, request.slot))
                val prev = (now as? RootBinderResult.BoolValue)?.value ?: return unreadable(now)
                if (prev == request.enabled) return Plan.NotNeeded
                StockKeys.toggle(request.toggle.code, request.slot) to
                    RootBinderRequest.SetToggle(request.toggle, prev, request.slot)
            }
            is RootBinderRequest.SetSelectionChannels -> {
                val now = exchange(RootBinderRequest.GetSelectionChannels(request.slot))
                val prev = (now as? RootBinderResult.Specs)?.specs ?: return unreadable(now)
                if (SelectionSpec.normalized(prev) == SelectionSpec.normalized(request.specs)) return Plan.NotNeeded
                val back = try {
                    RootBinderRequest.SetSelectionChannels(request.slot, prev)
                } catch (e: IllegalArgumentException) {
                    return Plan.Unreadable()
                }
                "${StockKeys.ROOT_BINDER_PREFIX}:selection:${request.slot}" to back
            }
            is RootBinderRequest.SetGpsLock -> {
                val now = exchange(RootBinderRequest.GetGpsLock(request.slot))
                val prev = (now as? RootBinderResult.LongValue)?.value ?: return unreadable(now)
                // A carrier configuration without the key reads as no lock bits: the override that
                // sets 0 puts the phone in the same state, so that is the way back.
                val before = if (prev == RootBinderRequest.GPS_LOCK_ABSENT) 0L else prev
                if (before == request.value.toLong()) return Plan.NotNeeded
                val back = try {
                    RootBinderRequest.SetGpsLock(request.slot, before.toInt())
                } catch (e: IllegalArgumentException) {
                    return Plan.Unreadable()
                }
                StockKeys.gpsLock(request.slot) to back
            }
            else -> return Plan.NotNeeded
        }
        val message = RootBinderWire.encodeRequest(RootBinderCodec.wireOf(REVERT_REQUEST_ID, back))
        return Revert(setting, message)
    }

    /**
     * A real event that can change the outcome of a helper start happened: the app started, the
     * phone unlocked, the app came to the foreground, or a service came up or died. The next call
     * tries to start the helper once. After a failed start, calls get
     * [RootBinderReasons.HELPER_UNAVAILABLE] until this is called. No timer calls it.
     */
    suspend fun startPossible() {
        mutex.withLock { startFailed = false }
    }

    /** Stops the helper. The next call starts a new one. */
    suspend fun close() {
        withContext(NonCancellable) {
            mutex.withLock { stopHelper() }
        }
    }

    /** The kept answer to [request], or null when there is none or it is too old. Runs under [mutex]. */
    private fun cachedRead(request: RootBinderRequest): RootBinderResult? {
        if (!isCacheable(request)) return null
        val kept = readCache[request] ?: return null
        val age = clockMs() - kept.atMs
        if (age !in 0 until readCacheMs) {
            readCache.remove(request)
            return null
        }
        return kept.result
    }

    /**
     * Keeps a read that worked and drops the whole cache after any other call. A call that can
     * change a setting may have changed it also when it failed, so the cache goes in every case.
     */
    private fun keepRead(request: RootBinderRequest, result: RootBinderResult) {
        // A read that is never kept changes nothing, so the kept reads stay.
        if (request is RootBinderRequest.GetGpsLock) return
        if (!isCacheable(request)) {
            readCache.clear()
            return
        }
        if (result is RootBinderResult.LongValue || result is RootBinderResult.BoolValue) {
            readCache[request] = CachedRead(result, clockMs())
        }
    }

    private fun isCacheable(request: RootBinderRequest): Boolean =
        readCacheMs > 0L && (
            request is RootBinderRequest.GetAllowedNetworkTypes ||
                request is RootBinderRequest.GetToggle
            )

    private suspend fun exchange(request: RootBinderRequest): RootBinderResult {
        // A method that this modem or framework does not have gives the same answer each time. The first
        // answer is kept for the process, so many callers at start do not each ask the helper and log it.
        // Any other failure stays open: the next call asks again, and a call that works clears the mark.
        // The radio power read is never kept: it must ask the phone each time.
        if (request !is RootBinderRequest.GetRadioPower) {
            when (val known = unavailableFlow.value[request.apiName]) {
                RootBinderReasons.MODEM_UNSUPPORTED, RootBinderReasons.API_MISSING ->
                    return RootBinderResult.Unavailable(known, mayHaveRun = false)
            }
        }
        val process = helper?.takeIf { alive(it) } ?: startHelper()
            ?: return RootBinderResult.Unavailable(RootBinderReasons.HELPER_UNAVAILABLE, mayHaveRun = false)
        val id = nextId
        nextId = if (nextId == Long.MAX_VALUE) 1L else nextId + 1L
        val message = RootBinderWire.encodeRequest(RootBinderCodec.wireOf(id, request))

        val sent = withContext(io) {
            try {
                RootBinderWire.writeFrame(process.requests, message)
                true
            } catch (e: IOException) {
                false
            }
        }
        if (!sent) {
            // The helper never read a whole request, so nothing ran.
            stopHelper()
            return RootBinderResult.Unavailable(RootBinderReasons.HELPER_UNAVAILABLE, mayHaveRun = false)
        }

        val response = when (val read = readResponse(process, limitFor(request))) {
            is Read.Frame -> RootBinderWire.decodeResponse(read.bytes)
            Read.TimedOut -> {
                stopHelper()
                log.warn("Root helper: ${request.apiName} did not answer in time.")
                return RootBinderResult.Unavailable(RootBinderReasons.TIMEOUT, mayHaveRun = true)
            }
            Read.Ended -> {
                stopHelper()
                return RootBinderResult.Unavailable(RootBinderReasons.HELPER_UNAVAILABLE, mayHaveRun = true)
            }
        }
        if (response == null || response.id != id) {
            stopHelper()
            log.warn("Root helper: the answer to ${request.apiName} is not valid.")
            return RootBinderResult.Unavailable(RootBinderReasons.PROTOCOL_ERROR, mayHaveRun = true)
        }
        return resultOf(request, response)
    }

    private fun resultOf(request: RootBinderRequest, response: WireResponse): RootBinderResult {
        val detail = response.detail.orEmpty()
        return when (response.status) {
            RootBinderWire.STATUS_OK -> okResult(request, response)
            RootBinderWire.STATUS_API_THROWS -> if (isServiceDown(detail)) serviceDown(request, detail) else {
                // The modem says "not supported" with this exception, so the capability shows that reason.
                val reason = if (detail.endsWith(UNSUPPORTED_OPERATION)) {
                    RootBinderReasons.MODEM_UNSUPPORTED
                } else {
                    RootBinderReasons.API_THROWS
                }
                mark(request, reason)
                log.warn("Root helper: ${request.apiName} threw $detail.")
                RootBinderResult.Unavailable(reason, mayHaveRun = true, detail = detail)
            }
            RootBinderWire.STATUS_API_MISSING -> {
                mark(request, RootBinderReasons.API_MISSING)
                RootBinderResult.Unavailable(RootBinderReasons.API_MISSING, mayHaveRun = false)
            }
            RootBinderWire.STATUS_NO_SUBSCRIPTION ->
                RootBinderResult.Unavailable(RootBinderReasons.NO_SUBSCRIPTION, mayHaveRun = false)
            RootBinderWire.STATUS_NOT_ROOT -> {
                stopHelper()
                RootBinderResult.Unavailable(RootBinderReasons.NEEDS_ROOT, mayHaveRun = false)
            }
            RootBinderWire.STATUS_INVALID ->
                RootBinderResult.Unavailable(RootBinderReasons.INVALID_REQUEST, mayHaveRun = false)
            else -> {
                stopHelper()
                RootBinderResult.Unavailable(RootBinderReasons.PROTOCOL_ERROR, mayHaveRun = true)
            }
        }
    }

    /** The result of a call that worked. A missing value is a protocol error. */
    private fun okResult(request: RootBinderRequest, response: WireResponse): RootBinderResult {
        val result = when (request) {
            is RootBinderRequest.GetAllowedNetworkTypes -> response.longValue?.let { RootBinderResult.LongValue(it) }
            is RootBinderRequest.SetAllowedNetworkTypes,
            is RootBinderRequest.GetToggle,
            -> response.boolValue?.let { RootBinderResult.BoolValue(it) }
            is RootBinderRequest.SetToggle -> response.boolValue?.let { RootBinderResult.BoolValue(it) }
                ?: RootBinderResult.Done
            is RootBinderRequest.GetEmergencyCall,
            is RootBinderRequest.GetRadioPower,
            is RootBinderRequest.RadioPowerOn,
            is RootBinderRequest.EraseForwarding,
            is RootBinderRequest.CheckCarrierPrivilege,
            -> response.boolValue?.let { RootBinderResult.BoolValue(it) }
            is RootBinderRequest.GetGpsLock -> when (response.boolValue) {
                true -> response.longValue?.let { RootBinderResult.LongValue(it) }
                false -> RootBinderResult.LongValue(RootBinderRequest.GPS_LOCK_ABSENT)
                null -> null
            }
            is RootBinderRequest.SetGpsLock -> RootBinderResult.Done
            is RootBinderRequest.GetSelectionChannels ->
                response.payload?.let(SelectionCodec::decode)?.let { RootBinderResult.Specs(it) }
            is RootBinderRequest.SetSelectionChannels -> response.boolValue?.let { RootBinderResult.BoolValue(it) }
            is RootBinderRequest.GetIccid -> when (response.boolValue) {
                true -> response.payload?.toString(Charsets.US_ASCII)?.let { RootBinderResult.Text(it) }
                false -> RootBinderResult.Done
                null -> null
            }
        }
        if (result == null) {
            stopHelper()
            return RootBinderResult.Unavailable(RootBinderReasons.PROTOCOL_ERROR, mayHaveRun = true)
        }
        unavailableFlow.update { it - request.apiName }
        return result
    }

    /**
     * The result of a call that found the system service not running (its process restarts): a
     * state that passes. The method is not marked as not working, and the caller reports "not
     * ready". A call to a binder that died may have reached the old process; a service that was
     * not registered got no call.
     */
    private fun serviceDown(request: RootBinderRequest, detail: String): RootBinderResult {
        log.warn("Root helper: ${request.apiName}: the system service is not running ($detail).")
        return RootBinderResult.Unavailable(
            RootBinderReasons.SERVICE_NOT_READY,
            mayHaveRun = detail != RootBinderWire.DETAIL_SERVICE_NOT_READY,
            detail = detail,
        )
    }

    /** True when [detail] says that the system service was not running: not registered, or its process died. */
    private fun isServiceDown(detail: String): Boolean =
        detail == RootBinderWire.DETAIL_SERVICE_NOT_READY || detail == RootBinderWire.DEAD_OBJECT ||
            detail == RootBinderWire.DETAIL_NOT_LOADED

    private fun mark(request: RootBinderRequest, reason: String) {
        unavailableFlow.update { it + (request.apiName to reason) }
    }

    /**
     * The longest time for [request]. A radio power on call gets more time: stopping the helper
     * before the phone service took the command could leave the radio off.
     */
    private fun limitFor(request: RootBinderRequest): Duration = when (request) {
        is RootBinderRequest.RadioPowerOn -> maxOf(timeout, RADIO_CALL_MARGIN)
        else -> timeout
    }

    /** Reads one response frame. A timer stops the helper after [limit], which ends the read. */
    private suspend fun readResponse(process: RootHelperProcess, limit: Duration): Read = coroutineScope {
        val timedOut = AtomicBoolean(false)
        val timer = launch {
            delay(limit)
            timedOut.set(true)
            destroy(process)
        }
        val bytes = try {
            withContext(io) { RootBinderWire.readFrame(process.responses) }
        } catch (e: IOException) {
            null
        }
        timer.cancel()
        // A whole frame that arrived just before the timer counts. The stopped helper is then
        // replaced at the next call, because it is no longer alive.
        when {
            bytes != null -> Read.Frame(bytes)
            timedOut.get() -> Read.TimedOut
            else -> Read.Ended
        }
    }

    private suspend fun startHelper(): RootHelperProcess? {
        // A failed start waits for the next real event ([startPossible]), never for a timer.
        if (startFailed) return null
        val started = try {
            launcher.start()
        } catch (e: CancellationException) {
            log.warn("Root helper: the start was cancelled.", e)
            null
        } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
            log.warn("Root helper: the start failed.", e)
            null
        }
        if (started == null) {
            log.warn("Root helper: not started. The next start waits for an event that can change the answer.")
        }
        startFailed = started == null
        helper = started
        return started
    }

    private fun stopHelper() {
        helper?.let(::destroy)
        helper = null
        readCache.clear()
    }

    private fun alive(process: RootHelperProcess): Boolean = try {
        process.isAlive()
    } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
        false
    }

    private fun destroy(process: RootHelperProcess) {
        try {
            process.destroy()
        } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
            log.warn("Root helper: the stop failed.", e)
        }
    }

    private class CachedRead(val result: RootBinderResult, val atMs: Long)

    private sealed interface Read {
        class Frame(val bytes: ByteArray) : Read
        data object TimedOut : Read
        data object Ended : Read
    }

    companion object {
        /** The longest wait for the bridge to keep the old value of a setting. */
        private val RECORD_TIMEOUT: Duration = 5.seconds

        /** Read failures that name their own cause: a refused change keeps that reason. */
        private val CAUSE_REASONS: Set<String> = setOf(
            RootBinderReasons.NO_SUBSCRIPTION,
            RootBinderReasons.NEEDS_ROOT,
            RootBinderReasons.HELPER_UNAVAILABLE,
        )

        /** The end of the exception class name that a modem uses to say that it does not support a setting. */
        private const val UNSUPPORTED_OPERATION = "UnsupportedOperationException"

        /** The longest time for one call, from the request to the response. */
        val CALL_TIMEOUT: Duration = 3.seconds

        /** How long a read that worked is kept: two seconds, about one enforcement pass. */
        const val READ_CACHE_MS: Long = 2_000L

        /** The start of every setting name that [RootBinderRevertRecorder] gets. */
        const val REVERT_PREFIX: String = StockKeys.ROOT_BINDER_PREFIX

        private const val NANOS_PER_MS: Long = 1_000_000L

        /** The request ID in a revert request. The one-shot helper answers with any ID. */
        private const val REVERT_REQUEST_ID: Long = 1L

        /** The time that a radio power on call may take: one command and some margin. */
        val RADIO_CALL_MARGIN: Duration = 10.seconds
    }
}
