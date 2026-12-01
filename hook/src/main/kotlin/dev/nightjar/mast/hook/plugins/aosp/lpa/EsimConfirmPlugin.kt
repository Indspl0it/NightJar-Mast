package dev.nightjar.mast.hook.plugins.aosp.lpa

import android.os.SystemClock
import dev.nightjar.mast.hook.core.DeviceInfo
import dev.nightjar.mast.hook.core.HookCall
import dev.nightjar.mast.hook.core.HookCallback
import dev.nightjar.mast.hook.core.HookPlugin
import dev.nightjar.mast.hook.core.HookSink
import dev.nightjar.mast.hook.core.NjHook
import dev.nightjar.mast.hook.entry.HookScope
import dev.nightjar.mast.hook.payload.confirm.ConfirmChannel
import dev.nightjar.mast.hook.payload.confirm.ConfirmOutcome
import dev.nightjar.mast.hook.payload.confirm.ConfirmResult
import dev.nightjar.mast.hook.payload.confirm.TimeoutDefault
import dev.nightjar.mast.hook.payload.ipc.HookChannels
import dev.nightjar.mast.hook.payload.ipc.PolicySnapshots
import nightjar.contract.v1.NormalizedEvent
import java.lang.reflect.Member
import java.lang.reflect.Method

/** Holds one operation and asks the user. Same contract as ConfirmChannel.request(). */
fun interface EsimConfirmRequester {
    fun request(
        kind: Int,
        details: ByteArray,
        timeoutDefault: TimeoutDefault,
        resume: (ConfirmOutcome) -> Unit,
    ): ConfirmResult
}

/**
 * Asks the user before an eSIM profile download or switch that the user did not start.
 *
 * Targets, in the phone process: `EuiccController.downloadSubscription` (the form with the port
 * index, which every download passes through, or the public form on builds without it),
 * `switchToSubscription` and `switchToSubscriptionWithPort`. Every request from any app passes
 * there, also from the LPA's own screens.
 *
 * Per call ([EsimConfirm.userStarted]): a request with the consent from a system dialog, a request
 * from Settings, and a request from the LPA while its screens are in front run at once. Any other
 * download or switch is held while confirmation is on ([EsimConfirmGuard]):
 * - The hook skips the stock call and asks the user through the app.
 * - Allowed: the hook runs the stock call later, with the caller's identity.
 * - Refused, or no answer in time: the operation does not run. The caller gets the stock error
 *   result, and the report asks the app to tell the user ([EsimConfirm.event] `notify_user`).
 *   A profile operation is never stopped silently.
 * - A call holds nothing: the hook asks the user at once, whatever the phone does.
 * - App not reachable (no connection, or the connection is lost while the operation is held): the
 *   operation does not run. The caller gets the stock error result, and one quiet notice tells the
 *   user ([ConfirmOutcome.REFUSED_UNREACHABLE]).
 * - A limit, or a fault of the hold: the operation runs as stock (fail open for telephony).
 * A switch to no profile (a disable) is never held. With confirmation off, the hook only reports.
 *
 * Each hooked call settles once, when the wrapper has run [HookCallback.after]. A hold that ends
 * before that (the app answers fast) waits for it, so the stock call never runs
 * twice and never runs while the skip applies.
 */
@NjHook
class EsimConfirmPlugin internal constructor(
    private val targetClass: String,
    private val host: EsimHost,
    private val confirmOn: () -> Boolean,
    private val requester: EsimConfirmRequester,
    private val attach: (String) -> Unit,
    private val send: (NormalizedEvent) -> Unit,
    private val elapsedNanos: () -> Long,
    private val wallMillis: () -> Long,
) : HookPlugin {

    constructor() : this(
        targetClass = TARGET_CLASS,
        host = AndroidEsimHost(),
        confirmOn = { EsimConfirmGuard.confirm },
        requester = { kind, details, timeoutDefault, resume ->
            ConfirmChannel.request(kind, details, timeoutDefault, resume)
        },
        attach = { id -> HookChannels.attach(id) },
        send = { event -> HookChannels.send(event) },
        elapsedNanos = SystemClock::elapsedRealtimeNanos,
        wallMillis = System::currentTimeMillis,
    )

    override val id: String = ID

    override val scope: HookScope = HookScope.PHONE

    override fun matches(device: DeviceInfo, apiLevel: Int): Boolean = true

    override fun install(classLoader: ClassLoader, sink: HookSink) {
        PolicySnapshots.register(EsimConfirmPolicy::apply)
        val owner = try {
            Class.forName(targetClass, false, classLoader)
        } catch (_: ClassNotFoundException) {
            sink.markUnresolved(targetClass, "class not found")
            return
        } catch (e: LinkageError) {
            sink.markUnresolved(targetClass, "class does not load: ${e.javaClass.simpleName}")
            return
        }
        val targets = try {
            EsimTargets.find(owner, host.stringClass, host.bundleClass, host.pendingIntentClass)
        } catch (e: LinkageError) {
            sink.markUnresolved(targetClass, "methods do not load: ${e.javaClass.simpleName}")
            return
        } catch (_: SecurityException) {
            sink.markUnresolved(targetClass, "methods not readable")
            return
        }
        if (targets.downloads.isEmpty()) sink.markUnresolved("$targetClass#$DOWNLOAD_METHOD", "method not found")
        if (targets.switches.isEmpty()) sink.markUnresolved("$targetClass#$SWITCH_METHOD", "method not found")
        var hooked = 0
        for (target in targets.downloads + targets.switches) {
            if (sink.safeHook(target.method, OperationCallback(sink, target))) hooked++
        }
        if (hooked > 0) attach(sink.hookId)
    }

    /** What the end of a hold does. */
    private sealed interface Step {
        /** The skip did not apply, so the stock call already ran. Only report it. */
        data object RanStock : Step

        /** Run the operation (allowed) or send the error (not allowed) now. */
        data class Act(val outcome: ConfirmOutcome) : Step
    }

    /**
     * One held operation. It settles when the wrapper has run [HookCallback.after] of its call.
     * An outcome that comes earlier waits for that, so the end of the hold and the skip never
     * race: the stock call runs once at most, and only when the skip applied.
     */
    private class Held(
        val request: EsimRequest,
        val method: Method,
        val thisObject: Any?,
        val args: Array<Any?>,
        val caller: Long?,
        val target: EsimTarget,
    ) {
        private val lock = Any()
        private var settled = false
        private var ranStock = false
        private var early: ConfirmOutcome? = null
        private var acted = false

        /** The hold ended with [outcome]. Returns the step to run now, or null when after() runs it. */
        fun resumed(outcome: ConfirmOutcome): Step? = synchronized(lock) {
            if (!settled) {
                early = outcome
                null
            } else {
                stepFor(outcome)
            }
        }

        /** after() ran. [committed] is true when the skip applied. Returns the step for an earlier outcome, or null. */
        fun settled(committed: Boolean): Step? = synchronized(lock) {
            settled = true
            ranStock = !committed
            val outcome = early
            early = null
            if (outcome == null) null else stepFor(outcome)
        }

        // Callers hold lock.
        private fun stepFor(outcome: ConfirmOutcome): Step? {
            if (ranStock) return Step.RanStock
            if (acted) return null
            acted = true
            return Step.Act(outcome)
        }
    }

    private inner class OperationCallback(private val sink: HookSink, private val target: EsimTarget) : HookCallback {
        private val heldOnThread = ThreadLocal<Held?>()

        override fun before(call: HookCall) {
            heldOnThread.set(null)
            val args = Array(call.argCount) { call.arg(it) }
            val confirm = confirmOn()
            // The foreground check is a binder call. It runs here only when the answer decides
            // whether to ask the user. With confirmation off it runs later, on the hook thread.
            val request = target.read(args, host, resolveForeground = confirm)
            val nanos = elapsedNanos()
            val wall = wallMillis()
            if (!confirm) {
                observe(request, nanos, wall)
                return
            }
            if (!EsimConfirm.needsConfirmation(request, confirm)) {
                val outcome = if (EsimConfirm.userStarted(request)) "user_started" else "observed"
                report(request, outcome, notifyUser = false, nanos, wall)
                return
            }
            val details = NormalizedEvent.ADAPTER.encode(EsimConfirm.details(request, nanos, wall))
            val caller = host.callerToken()
            val method = target.method
            val thisObject = call.thisObject
            val held = Held(request, method, thisObject, args, caller, target)
            val result = requester.request(request.operation.confirmKind, details, TimeoutDefault.DROP) { outcome ->
                held.resumed(outcome)?.let { perform(held, it) }
            }
            when (result) {
                is ConfirmResult.Passed ->
                    report(request, result.outcome.name.lowercase(), notifyUser = false, nanos, wall)
                is ConfirmResult.Held -> {
                    // Skip the stock call now. It runs later from the end of the hold, or never.
                    heldOnThread.set(held)
                    call.holdOperation()
                }
                is ConfirmResult.Refused -> {
                    // Nobody can be asked. Skip the stock call. after() sends the error and the notice.
                    heldOnThread.set(held)
                    call.holdOperation()
                    held.resumed(result.outcome)?.let { perform(held, it) }
                }
            }
        }

        override fun after(call: HookCall) {
            val held = heldOnThread.get() ?: return
            heldOnThread.set(null)
            // The wrapper applies the skip only when the hook is on. When it did not apply, the
            // stock call ran now, so no end of the hold may run it again or send an error.
            held.settled(call.beforeCommitted)?.let { perform(held, it) }
        }

        /** Carries out the end of one hold. It runs once for each held operation. */
        private fun perform(held: Held, step: Step) {
            val nanos = elapsedNanos()
            val wall = wallMillis()
            when (step) {
                Step.RanStock -> report(held.request, "ran_as_stock", notifyUser = false, nanos, wall)
                is Step.Act -> {
                    val outcome = step.outcome
                    if (outcome.allowsOperation) {
                        // Without the caller's identity the stock call would run with the phone's rights,
                        // so it does not run at all: the caller gets the error result instead.
                        val ran = host.runAsCaller(held.caller) { host.invokeOriginal(held.method, held.thisObject, held.args) }
                        if (!ran) host.sendError(held.target.callbackOf(held.args))
                        report(held.request, outcome.name.lowercase(), notifyUser = !ran, nanos, wall)
                    } else {
                        host.sendError(held.target.callbackOf(held.args))
                        // The user refused: the user knows. Any other stop needs a clear message.
                        val notify = outcome != ConfirmOutcome.DENIED
                        report(held.request, outcome.name.lowercase(), notifyUser = notify, nanos, wall)
                    }
                }
            }
        }

        /** Reports one operation with confirmation off. The foreground check runs off the hooked thread. */
        private fun observe(request: EsimRequest, nanos: Long, wall: Long) {
            sink.background {
                val full = if (request.callingPackage in EsimConfirm.LPA_PACKAGES) {
                    request.copy(lpaInForeground = host.lpaInForeground())
                } else {
                    request
                }
                val outcome = if (EsimConfirm.userStarted(full)) "user_started" else "observed"
                send(EsimConfirm.event(EsimConfirm.EVENT_TYPE, full, outcome, notifyUser = false, nanos, wall))
            }
        }

        private fun report(request: EsimRequest, outcome: String, notifyUser: Boolean, nanos: Long, wall: Long) {
            val event = EsimConfirm.event(EsimConfirm.EVENT_TYPE, request, outcome, notifyUser, nanos, wall)
            sink.background { send(event) }
        }
    }

    internal companion object {
        const val ID: String = "esim_confirm"
        const val TARGET_CLASS: String = "com.android.internal.telephony.euicc.EuiccController"
        const val DOWNLOAD_METHOD: String = "downloadSubscription"
        const val SWITCH_METHOD: String = "switchToSubscription"
        const val SWITCH_WITH_PORT_METHOD: String = "switchToSubscriptionWithPort"
    }
}

/** One hooked method and where its arguments are. */
class EsimTarget internal constructor(
    val method: Method,
    val operation: EsimOperation,
    private val packageIndex: Int,
    private val bundleIndex: Int?,
    private val callbackIndex: Int,
    private val switchAfterIndex: Int?,
    private val subscriptionIdIndex: Int?,
    private val forceDeactivateIndex: Int? = null,
) {
    /** The request of one call. A switch to subscription id -1 is a disable. */
    fun read(args: Array<Any?>, host: EsimHost, resolveForeground: Boolean = true): EsimRequest {
        val subscriptionId = subscriptionIdIndex?.let { args.getOrNull(it) as? Int }
        val operation = if (operation == EsimOperation.SWITCH && subscriptionId == INVALID_SUBSCRIPTION_ID) {
            EsimOperation.DISABLE
        } else {
            operation
        }
        val callingPackage = args.getOrNull(packageIndex) as? String
        return EsimRequest(
            operation = operation,
            callingPackage = callingPackage,
            // The resume after the LPA consent dialog calls the internal form with
            // forceDeactivateSim true, and its bundle is often null.
            consent = host.hasConsent(bundleIndex?.let { args.getOrNull(it) }) ||
                forceDeactivateIndex?.let { args.getOrNull(it) as? Boolean } == true,
            lpaInForeground = if (resolveForeground && callingPackage in EsimConfirm.LPA_PACKAGES) host.lpaInForeground() else null,
            switchAfterDownload = switchAfterIndex?.let { args.getOrNull(it) as? Boolean } ?: false,
        )
    }

    /** The caller's callback (a PendingIntent), or null. */
    fun callbackOf(args: Array<Any?>): Any? = args.getOrNull(callbackIndex)

    internal companion object {
        const val INVALID_SUBSCRIPTION_ID: Int = -1
    }
}

/** The hook targets of one EuiccController class. */
class EsimTargets internal constructor(val downloads: List<EsimTarget>, val switches: List<EsimTarget>) {
    internal companion object {
        /**
         * Finds the targets. A download or switch method must take the caller package (a String)
         * and a callback (a PendingIntent).
         * - When both download forms exist, only the longer one is hooked: the public form calls
         *   it, and a hook on both would hold one download twice.
         * - When an internal switch form exists (a switchToSubscription with a boolean argument),
         *   only it is hooked: both public switch forms call it. Without it, every public switch
         *   form is hooked.
         * - On the internal forms, forceDeactivateSim (the second boolean of the download, the
         *   first boolean of the switch) is true only when the call resumes after the LPA consent
         *   dialog. It counts as consent.
         */
        fun find(
            owner: Class<*>,
            stringClass: String,
            bundleClass: String,
            pendingIntentClass: String,
        ): EsimTargets {
            val all = owner.declaredMethods.sortedBy { it.toGenericString() }
            val downloads = all
                .filter { it.name == EsimConfirmPlugin.DOWNLOAD_METHOD }
                .mapNotNull { target(it, EsimOperation.DOWNLOAD, stringClass, bundleClass, pendingIntentClass) }
            val longest = downloads.maxOfOrNull { it.method.parameterTypes.size }
            val switchNames = setOf(EsimConfirmPlugin.SWITCH_METHOD, EsimConfirmPlugin.SWITCH_WITH_PORT_METHOD)
            val switches = all
                .filter { it.name in switchNames }
                .mapNotNull { target(it, EsimOperation.SWITCH, stringClass, bundleClass, pendingIntentClass) }
            val internalSwitches = switches.filter { BOOLEAN in it.method.parameterTypes.map { type -> type.name } }
            return EsimTargets(
                downloads.filter { it.method.parameterTypes.size == longest },
                internalSwitches.ifEmpty { switches },
            )
        }

        private const val BOOLEAN = "boolean"

        private fun target(
            method: Method,
            operation: EsimOperation,
            stringClass: String,
            bundleClass: String,
            pendingIntentClass: String,
        ): EsimTarget? {
            val types = method.parameterTypes.map { it.name }
            val packageIndex = types.indexOf(stringClass).takeIf { it >= 0 } ?: return null
            val callbackIndex = types.indexOf(pendingIntentClass).takeIf { it >= 0 } ?: return null
            val intIndexes = types.indices.filter { types[it] == "int" }
            val booleanIndexes = types.indices.filter { types[it] == BOOLEAN }
            // Internal forms only: the download has two booleans (switchAfterDownload,
            // forceDeactivateSim), the switch has forceDeactivateSim first.
            val forceDeactivateIndex = when (operation) {
                EsimOperation.DOWNLOAD -> booleanIndexes.getOrNull(1)
                EsimOperation.SWITCH -> booleanIndexes.firstOrNull()
                EsimOperation.DISABLE -> null
            }
            return EsimTarget(
                method = method,
                operation = operation,
                packageIndex = packageIndex,
                bundleIndex = types.indexOf(bundleClass).takeIf { it >= 0 },
                callbackIndex = callbackIndex,
                switchAfterIndex = types.indexOf("boolean").takeIf { it >= 0 && operation == EsimOperation.DOWNLOAD },
                // switchToSubscription(cardId, subscriptionId, ...) and the port form: the second int.
                subscriptionIdIndex = if (operation == EsimOperation.SWITCH) intIndexes.getOrNull(1) else null,
                forceDeactivateIndex = forceDeactivateIndex,
            )
        }
    }
}

/** The Android parts of the plug-in. Every method returns a failure value instead of throwing. */
interface EsimHost {
    val stringClass: String get() = "java.lang.String"
    val bundleClass: String get() = "android.os.Bundle"
    val pendingIntentClass: String get() = "android.app.PendingIntent"

    /** True when [bundle] holds the user's consent from a system resolution dialog. */
    fun hasConsent(bundle: Any?): Boolean

    /** True when an LPA process is in front, false when not, null when unknown. */
    fun lpaInForeground(): Boolean?

    /** A token of the binder caller's identity on this thread, or null when not readable. */
    fun callerToken(): Long?

    /**
     * Runs [block] with the caller identity of [token]. Returns false, without running [block],
     * when [token] is null, and false when [block] threw.
     */
    fun runAsCaller(token: Long?, block: () -> Unit): Boolean

    /** Runs the stock method without the hooks. Throws what the stock method throws. */
    fun invokeOriginal(method: Member, thisObject: Any?, args: Array<Any?>)

    /** Sends the stock error result to the caller's callback. Returns false when that failed. */
    fun sendError(callback: Any?): Boolean
}
