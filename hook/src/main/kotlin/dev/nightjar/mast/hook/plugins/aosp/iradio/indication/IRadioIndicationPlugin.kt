package dev.nightjar.mast.hook.plugins.aosp.iradio.indication

import android.os.SystemClock
import dev.nightjar.mast.hook.core.DeviceInfo
import dev.nightjar.mast.hook.core.HookCall
import dev.nightjar.mast.hook.core.HookCallback
import dev.nightjar.mast.hook.core.HookPlugin
import dev.nightjar.mast.hook.core.HookSink
import dev.nightjar.mast.hook.core.HookTargetData
import dev.nightjar.mast.hook.core.NjHook
import dev.nightjar.mast.hook.entry.HookScope
import dev.nightjar.mast.hook.payload.ipc.HookChannels
import dev.nightjar.mast.hook.payload.ipc.PolicySnapshots
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.PolicySnapshot
import java.lang.reflect.Method
import java.util.concurrent.atomic.AtomicLong

/**
 * Captures the two radio HAL security indications where the modem sends them:
 * `cellularIdentifierDisclosed` (an identity sent without protection) and
 * `securityAlgorithmsUpdated` (the cipher and integrity algorithms of a connection).
 *
 * Targets: `NetworkIndication.cellularIdentifierDisclosed(int, CellularIdentifierDisclosure)` and
 * `NetworkIndication.securityAlgorithmsUpdated(int, SecurityAlgorithmUpdate)` in the phone process.
 * The callback copies the plain fields in the before phase and sends the event from the hook's
 * background thread. Read-only: it stages no change, so the stock handling runs as before.
 *
 * The plug-in always hooks both methods. Some phones never send these indications, because their
 * vendor radio HAL has no sender for them. That is a fact about one phone build, so it is data:
 * the device profile item `not_sent` of this plug-in lists the method names that the build does not
 * send, and the app sends the list in the policy entry ([HookTargetData]). The plug-in then adds a
 * note to those targets in the manifest, so Health can say that the source is not available on
 * this phone. The hooks stay in place: a build that starts to send an indication is seen at once.
 */
@NjHook
class IRadioIndicationPlugin internal constructor(
    private val targetClass: String,
    private val attach: (String) -> Unit,
    private val send: (NormalizedEvent) -> Unit,
    private val elapsedNanos: () -> Long,
    private val wallMillis: () -> Long,
    private val registerPolicy: ((PolicySnapshot) -> Unit) -> Unit = { applier -> PolicySnapshots.register(applier) },
) : HookPlugin {

    constructor() : this(
        targetClass = TARGET_CLASS,
        attach = { id -> HookChannels.attach(id) },
        send = { event -> HookChannels.send(event) },
        elapsedNanos = SystemClock::elapsedRealtimeNanos,
        wallMillis = System::currentTimeMillis,
    )

    private val seq = AtomicLong(0)

    private val data = HookTargetData(ID)

    /** The targets that are hooked: the method name to the target label of the manifest. */
    private val hookedLabels = java.util.concurrent.ConcurrentHashMap<String, String>()

    /** The names that were last noted, so a repeated snapshot with the same names does nothing. */
    @Volatile
    private var notedNames: List<String>? = null

    override val id: String = ID

    override val scope: HookScope = HookScope.PHONE

    override fun matches(device: DeviceInfo, apiLevel: Int): Boolean = true

    override fun install(classLoader: ClassLoader, sink: HookSink) {
        val owner = try {
            Class.forName(targetClass, false, classLoader)
        } catch (_: ClassNotFoundException) {
            sink.markUnresolved(targetClass, "class not found")
            return
        } catch (e: LinkageError) {
            sink.markUnresolved(targetClass, "class does not load: ${e.javaClass.simpleName}")
            return
        }
        var hooked = 0
        hooked += hookEach(sink, owner, DISCLOSURE_METHOD) { DisclosureCallback(sink) }
        hooked += hookEach(sink, owner, ALGORITHMS_METHOD) { AlgorithmsCallback(sink) }
        if (hooked > 0) attach(sink.hookId)
        // The applier only copies the names and queues the note: it runs on a binder thread.
        registerPolicy { snapshot ->
            data.apply(snapshot)
            sink.background { noteUnsent(sink) }
        }
    }

    /** Adds the profile note to each hooked target that the profile lists as not sent on this build. */
    private fun noteUnsent(sink: HookSink) {
        val names = data.values(NOT_SENT_ITEM)
        if (names == notedNames) return
        notedNames = names
        for (name in names) {
            val label = hookedLabels[name] ?: continue
            sink.noteTarget(label, NOT_SENT_NOTE)
        }
    }

    private fun hookEach(sink: HookSink, owner: Class<*>, name: String, callback: () -> HookCallback): Int {
        val methods = try {
            indicationMethods(owner, name)
        } catch (e: LinkageError) {
            sink.markUnresolved("$targetClass#$name", "methods do not load: ${e.javaClass.simpleName}")
            return 0
        } catch (_: SecurityException) {
            sink.markUnresolved("$targetClass#$name", "methods not readable")
            return 0
        }
        if (methods.isEmpty()) {
            // Radio HAL before version 3: the indication does not exist.
            sink.markUnresolved("$targetClass#$name", "method not found")
            return 0
        }
        val count = methods.count { sink.safeHook(it, callback()) }
        if (count > 0) hookedLabels[name] = "${owner.name}#$name"
        return count
    }

    private inner class DisclosureCallback(private val sink: HookSink) : HookCallback {
        override fun before(call: HookCall) {
            val fields = IndicationReader.disclosure(payload(call)) ?: return
            val sim = IndicationReader.slotOf(call.thisObject)
            val nanos = elapsedNanos()
            val wall = wallMillis()
            sink.background { send(IndicationEvents.disclosure(fields, sim, seq.incrementAndGet(), nanos, wall)) }
        }
    }

    private inner class AlgorithmsCallback(private val sink: HookSink) : HookCallback {
        override fun before(call: HookCall) {
            val fields = IndicationReader.algorithms(payload(call)) ?: return
            val sim = IndicationReader.slotOf(call.thisObject)
            val nanos = elapsedNanos()
            val wall = wallMillis()
            sink.background {
                IndicationEvents.algorithms(fields, sim, seq.incrementAndGet(), nanos, wall)?.let(send)
            }
        }
    }

    /** The parcelable argument: the last argument of the two-argument indication method. */
    private fun payload(call: HookCall): Any? = if (call.argCount == 2) call.arg(1) else null

    internal companion object {
        const val ID: String = "aosp_iradio_indication"
        const val TARGET_CLASS: String = "com.android.internal.telephony.NetworkIndication"
        const val DISCLOSURE_METHOD: String = "cellularIdentifierDisclosed"
        const val ALGORITHMS_METHOD: String = "securityAlgorithmsUpdated"

        /** The device profile item with the indication method names that this build does not send. */
        const val NOT_SENT_ITEM: String = "not_sent"

        const val NOT_SENT_NOTE: String = "the vendor radio HAL of this phone does not send this indication"

        /** The methods of [owner] named [name] with the form `(int, parcelable)`. The order is stable. */
        fun indicationMethods(owner: Class<*>, name: String): List<Method> = owner.declaredMethods
            .filter { method ->
                val types = method.parameterTypes
                method.name == name && types.size == 2 && types[0] == Int::class.javaPrimitiveType
            }
            .sortedBy { it.toGenericString() }
    }
}

/**
 * Reads the public fields of the radio HAL parcelables and the slot of the RIL instance by
 * reflection. A field that cannot be read gives null, and no event is sent.
 */
internal object IndicationReader {
    fun disclosure(payload: Any?): DisclosureFields? {
        payload ?: return null
        val identifier = int(payload, "identifier") ?: return null
        val message = int(payload, "protocolMessage") ?: return null
        // `isEmergency` is not read: an event carries no call state, the call context gives it.
        return DisclosureFields(identifier, message)
    }

    fun algorithms(payload: Any?): AlgorithmFields? {
        payload ?: return null
        val connection = int(payload, "connectionEvent") ?: return null
        val encryption = int(payload, "encryption") ?: return null
        val integrity = int(payload, "integrity") ?: return null
        val emergency = bool(payload, "isUnprotectedEmergency") ?: return null
        return AlgorithmFields(connection, encryption, integrity, emergency)
    }

    /** The SIM slot: `NetworkIndication.mRil.mPhoneId`. Unknown gives [IndicationEvents.UNKNOWN_SIM]. */
    fun slotOf(indication: Any?): Int = try {
        val ril = indication?.let { field(it.javaClass, "mRil")?.get(it) }
        val phoneId = ril?.let { field(it.javaClass, "mPhoneId")?.get(it) } as? Int
        phoneId?.takeIf { it >= 0 } ?: IndicationEvents.UNKNOWN_SIM
    } catch (_: Exception) {
        IndicationEvents.UNKNOWN_SIM
    }

    private fun int(target: Any, name: String): Int? = read(target, name) as? Int

    private fun bool(target: Any, name: String): Boolean? = read(target, name) as? Boolean

    private fun read(target: Any, name: String): Any? = try {
        target.javaClass.getField(name).get(target)
    } catch (_: Exception) {
        null
    }

    /** A declared field of [type] or of one of its superclasses, made accessible. */
    private fun field(type: Class<*>, name: String): java.lang.reflect.Field? {
        var current: Class<*>? = type
        while (current != null) {
            try {
                return current.getDeclaredField(name).apply { isAccessible = true }
            } catch (_: NoSuchFieldException) {
                current = current.superclass
            }
        }
        return null
    }
}
