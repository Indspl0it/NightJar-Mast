package dev.nightjar.mast.hook.core

import dev.nightjar.mast.hook.entry.HookScope
import java.lang.reflect.Member
import java.util.concurrent.CopyOnWriteArrayList

/** Fake telephony class the tests hook. It stands in for framework code; no Android types. */
open class FakeTelephonyBase {
    open fun inherited(value: Int): Int = value + 1
}

class FakeTelephony : FakeTelephonyBase() {
    val dialled = CopyOnWriteArrayList<String>()

    fun dial(number: String): Int {
        dialled += number
        return number.length
    }

    fun dial(number: String, slot: Int): Int = number.length + slot

    fun fill(data: ByteArray, names: Array<String>): Int = data.size + names.size

    fun fail(): Int = throw IllegalStateException("original failure")

    @Volatile
    var resets = 0

    fun reset() {
        resets++
    }
}

abstract class FakeAbstractService {
    abstract fun abstractCall(): Int
}

object StaticInitFlag {
    @Volatile
    var ran: Boolean = false
}

/** Sets a flag when its static initializer runs. Loading it without init must leave the flag false. */
class FakeInitProbe {
    fun touch(): Int = 1

    companion object {
        init {
            StaticInitFlag.ran = true
        }
    }
}

/** A hook frame that behaves like an Xposed method parameter. */
class FakeFrame(
    override val method: Member,
    override val thisObject: Any?,
    override val args: Array<Any?>,
) : HookFrame {
    var resultValue: Any? = null
    var throwableValue: Throwable? = null
    var returnEarly = false

    override val result: Any? get() = resultValue
    override val throwable: Throwable? get() = throwableValue

    override fun setResult(value: Any?) {
        resultValue = value
        throwableValue = null
        returnEarly = true
    }

    override fun setArg(index: Int, value: Any?) {
        args[index] = value
    }
}

/** Records installs and replays calls the way Xposed does: before hooks, original, after hooks. */
class FakeBackend : HookBackend {
    val installed = CopyOnWriteArrayList<Pair<Member, SafeHook>>()
    var failInstall: Throwable? = null

    override fun install(target: Member, hook: SafeHook) {
        failInstall?.let { throw it }
        installed += target to hook
    }

    fun invoke(target: Member, thisObject: Any?, args: Array<Any?>, original: (Array<Any?>) -> Any?): Any? {
        val hooks = installed.filter { it.first == target }.map { it.second }
        val frame = FakeFrame(target, thisObject, args)
        hooks.forEach { it.before(frame) }
        if (!frame.returnEarly) {
            try {
                frame.resultValue = original(frame.args)
            } catch (t: Throwable) {
                frame.throwableValue = t
            }
        }
        hooks.asReversed().forEach { it.after(frame) }
        frame.throwableValue?.let { throw it }
        return frame.resultValue
    }
}

class RecordingReporter : HookReporter {
    val reports = CopyOnWriteArrayList<HookReport>()
    private val lock = java.util.concurrent.locks.ReentrantLock()
    private val arrived = lock.newCondition()

    override fun report(report: HookReport) {
        lock.lock()
        try {
            reports += report
            arrived.signalAll()
        } finally {
            lock.unlock()
        }
    }

    /**
     * Waits until a report that [matches] has arrived, for at most [timeoutMs]. It wakes on each
     * report, so it does not poll. Returns false on timeout.
     */
    fun awaitReport(timeoutMs: Long = 2_000L, matches: (HookReport) -> Boolean): Boolean {
        var left = java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        lock.lock()
        try {
            while (reports.none(matches)) {
                if (left <= 0L) return false
                left = arrived.awaitNanos(left)
            }
            return true
        } finally {
            lock.unlock()
        }
    }

    inline fun <reified T : HookReport> of(): List<T> = reports.filterIsInstance<T>()
}

class FakeClock(var nanos: Long = 0L) {
    fun advanceMinutes(minutes: Long) {
        nanos += minutes * NANOS_PER_MINUTE
    }

    fun read(): Long = nanos

    private companion object {
        const val NANOS_PER_MINUTE: Long = 60_000_000_000L
    }
}

/** A configurable plug-in for tests. */
class TestPlugin(
    override val id: String,
    override val scope: HookScope = HookScope.PHONE,
    private val match: (DeviceInfo, Int) -> Boolean = { _, _ -> true },
    private val onInstall: (ClassLoader, HookSink) -> Unit = { _, _ -> },
    override val needsNoHook: Boolean = true,
) : HookPlugin {
    @Volatile
    var installCount = 0

    override fun matches(device: DeviceInfo, apiLevel: Int): Boolean = match(device, apiLevel)

    override fun install(classLoader: ClassLoader, sink: HookSink) {
        installCount++
        onInstall(classLoader, sink)
    }
}

val TEST_DEVICE = DeviceInfo(manufacturer = "OnePlus", brand = "OnePlus", model = "TestModel", device = "testdevice")
const val TEST_API = 35
const val PHONE = "com.android.phone"

fun entry(plugin: HookPlugin): HookPluginEntry = HookPluginEntry(plugin.javaClass.name) { plugin }

val DIAL: Member = FakeTelephony::class.java.getDeclaredMethod("dial", String::class.java)
val FAIL: Member = FakeTelephony::class.java.getDeclaredMethod("fail")

fun callback(
    onBefore: (HookCall) -> Unit = {},
    onAfter: (HookCall) -> Unit = {},
): HookCallback = object : HookCallback {
    override fun before(call: HookCall) = onBefore(call)
    override fun after(call: HookCall) = onAfter(call)
}

/** Builds a runtime with fakes, starts [plugins] in the phone process, and returns the parts. */
class Harness(
    val clock: FakeClock = FakeClock(),
) {
    val backend = FakeBackend()
    val reporter = RecordingReporter()
    val runtime = HookRuntime(
        backend = backend,
        reporter = reporter,
        device = TEST_DEVICE,
        apiLevel = TEST_API,
        nanoClock = clock::read,
    )

    val telephony = FakeTelephony()

    fun start(vararg plugins: HookPlugin, packageName: String = PHONE) {
        runtime.start(packageName, javaClass.classLoader!!, plugins.map(::entry))
    }

    /** Calls the real `dial(String)` through the installed hooks. */
    fun dial(number: String): Any? =
        backend.invoke(DIAL, telephony, arrayOf(number)) { args -> telephony.dial(args[0] as String) }

    /** Installs [cb] on `dial(String)` under plug-in [id] and starts it. */
    fun hookDial(id: String, cb: HookCallback): TestPlugin {
        val plugin = TestPlugin(id, onInstall = { _, sink -> sink.safeHook(DIAL, cb) })
        start(plugin)
        return plugin
    }
}
