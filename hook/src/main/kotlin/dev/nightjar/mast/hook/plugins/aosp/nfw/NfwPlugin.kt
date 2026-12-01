package dev.nightjar.mast.hook.plugins.aosp.nfw

import android.os.SystemClock
import dev.nightjar.mast.hook.core.DeviceInfo
import dev.nightjar.mast.hook.core.HookCall
import dev.nightjar.mast.hook.core.HookCallback
import dev.nightjar.mast.hook.core.HookPlugin
import dev.nightjar.mast.hook.core.HookSink
import dev.nightjar.mast.hook.core.NjHook
import dev.nightjar.mast.hook.entry.HookScope
import dev.nightjar.mast.hook.payload.ipc.HookChannels
import nightjar.contract.v1.NormalizedEvent

/**
 * Logs every non-framework location (NFW) notification in the system server.
 *
 * The GNSS HAL tells the system server each time a network or chipset client gets (or asks for)
 * the location outside the framework. The server receives it in
 * `GnssVisibilityControl.reportNfwNotification` (the same signature on Android 14, 15 and 16).
 * The plug-in copies the arguments before the original method runs and sends a `LocationRequest`
 * event with source NFW from its own thread, so the event leaves the hooked thread at once.
 *
 * Observation only: the plug-in never changes an argument or a result, so the stock notification,
 * the location icon and the proxy-app behaviour stay the same. An argument of an unexpected type
 * is skipped, never guessed.
 */
@NjHook
class NfwPlugin internal constructor(
    private val targetClass: String,
    private val attach: (String) -> Unit,
    private val send: (NormalizedEvent) -> Unit,
    private val elapsedNanos: () -> Long,
    private val wallMillis: () -> Long,
) : HookPlugin {

    constructor() : this(
        targetClass = TARGET_CLASS,
        attach = { id -> HookChannels.attach(id) },
        send = { event -> HookChannels.send(event) },
        elapsedNanos = SystemClock::elapsedRealtimeNanos,
        wallMillis = System::currentTimeMillis,
    )

    override val id: String = ID

    override val scope: HookScope = HookScope.SYSTEM

    override fun matches(device: DeviceInfo, apiLevel: Int): Boolean = apiLevel >= MIN_API

    override fun install(classLoader: ClassLoader, sink: HookSink) {
        val method = sink.findMethod(targetClass, TARGET_METHOD, *PARAMETER_TYPES) ?: return
        val events = NfwEvents(elapsedNanos, wallMillis)
        if (sink.safeHook(method, NotificationCallback(sink, events))) attach(sink.hookId)
    }

    private inner class NotificationCallback(
        private val sink: HookSink,
        private val events: NfwEvents,
    ) : HookCallback {
        override fun before(call: HookCall) {
            val report = reportOf(call) ?: return
            sink.background { send(events.event(report)) }
        }
    }

    internal companion object {
        const val ID: String = "aosp_nfw_location"
        const val MIN_API: Int = 34
        const val TARGET_CLASS: String = "com.android.server.location.gnss.GnssVisibilityControl"
        const val TARGET_METHOD: String = "reportNfwNotification"

        /** proxyApp, protocolStack, otherProtocolStackName, requestor, requestorId, responseType, inEmergency, cached. */
        val PARAMETER_TYPES: Array<Any> = arrayOf(
            String::class.java,
            java.lang.Byte.TYPE,
            String::class.java,
            java.lang.Byte.TYPE,
            String::class.java,
            java.lang.Byte.TYPE,
            java.lang.Boolean.TYPE,
            java.lang.Boolean.TYPE,
        )

        /** The report in [call], or null when the call does not have the expected argument types. */
        fun reportOf(call: HookCall): NfwReport? {
            if (call.argCount != PARAMETER_TYPES.size) return null
            val protocol = call.arg(1) as? Byte ?: return null
            val requestor = call.arg(3) as? Byte ?: return null
            val response = call.arg(5) as? Byte ?: return null
            val emergency = call.arg(6) as? Boolean ?: return null
            val cached = call.arg(7) as? Boolean ?: return null
            return NfwReport(
                proxyAppPackage = call.arg(0) as? String,
                protocolStack = protocol.toInt() and BYTE_MASK,
                otherProtocolStackName = call.arg(2) as? String,
                requestor = requestor.toInt() and BYTE_MASK,
                requestorId = call.arg(4) as? String,
                responseType = response.toInt() and BYTE_MASK,
                inEmergencyMode = emergency,
                isCachedLocation = cached,
            )
        }

        private const val BYTE_MASK: Int = 0xFF
    }
}
