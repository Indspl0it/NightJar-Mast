package dev.nightjar.mast.enforcement.mechanisms.rootbinder

import android.os.Binder
import android.os.IBinder
import android.os.Parcel
import android.os.PersistableBundle
import androidx.annotation.Keep
import java.io.FileDescriptor
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.system.exitProcess

/**
 * The entry point of the uid-0 helper. The root shell starts it with
 * `CLASSPATH=<apk> app_process / <this class>` ([RootHelperCommand]).
 *
 * There are two modes:
 * - Stream mode (no arguments): the helper reads request frames on its standard input and writes
 *   response frames on its standard output ([RootBinderWire]). It ends when the input ends (the
 *   app closed the pipe or died) or after a broken frame. It has no idle exit: it lives as long as
 *   the pipe to the app.
 * - One-shot mode (`--once <hex>`): the helper answers the one request in the argument, writes one
 *   line `NJRB1 <hex>` with the response and ends ([RootHelperCommand.onceScript]).
 *
 * The helper writes nothing else to standard output, and no root process stays behind.
 * [Keep] stops a release build from removing [main], which only the root shell calls.
 */
@Keep
object RootBinderMain {
    private const val MAX_CAUSE_DEPTH = 8

    @Keep
    @JvmStatic
    fun main(args: Array<String>) {
        // The app side can close the pipe at any time (a timeout, or the app was killed). A write
        // then fails with EPIPE. That is a normal end: exit quietly, never crash, and leave no
        // root process behind. The app starts a new helper only for its next call.
        Thread.setDefaultUncaughtExceptionHandler { _, error -> exitProcess(exitCodeOf(error)) }
        try {
            run(args)
        } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
            exitProcess(exitCodeOf(e))
        }
    }

    /**
     * The exit code for [error]: 0 when the app side closed the pipe (an [IOException] anywhere in
     * the cause chain, for example EPIPE), 1 for any other error.
     */
    internal fun exitCodeOf(error: Throwable): Int {
        var cause: Throwable? = error
        var depth = 0
        while (cause != null && depth < MAX_CAUSE_DEPTH) {
            if (cause is IOException) return 0
            cause = cause.cause
            depth++
        }
        return 1
    }

    private fun run(args: Array<String>) {
        val server = RootBinderServer(ReflectionTelephonyCalls(), isRoot = { android.os.Process.myUid() == 0 })
        if (args.isNotEmpty()) exitProcess(once(server, args))
        val code = server.serve(FileInputStream(FileDescriptor.`in`), FileOutputStream(FileDescriptor.out))
        exitProcess(code)
    }

    /** One-shot mode. Returns the exit code: 0 with an answer line, 1 for any other argument. */
    private fun once(server: RootBinderServer, args: Array<String>): Int {
        if (args.size != 2 || args[0] != RootHelperCommand.ONCE_FLAG) return 1
        val answer = server.answerOnce(args[1]) ?: return 1
        val out = FileOutputStream(FileDescriptor.out)
        return try {
            out.write((RootHelperCommand.onceLine(answer) + "\n").toByteArray(Charsets.US_ASCII))
            out.flush()
            0
        } catch (e: IOException) {
            // The app side closed the pipe before the answer: nothing to report to.
            0
        }
    }
}

/**
 * [TelephonyCalls] through the binder interfaces of the phone service (`ITelephony`) and the
 * subscription service (`ISub`). The methods are found by reflection, because they are not in the
 * public SDK; only the names in [RootToggle] and the fixed names below are ever looked up.
 */
internal class ReflectionTelephonyCalls : TelephonyCalls {
    // The helper serves many requests, and the phone process can restart in between (a crash, a
    // restart from the app). Each use checks that the binder of the service is still alive and
    // looks the service up again when it is not, so a restarted phone service is used at once and
    // a dead one is never called again.
    private val telephonyService = LiveService(PHONE_SERVICE, TELEPHONY_INTERFACE)
    private val subscriptionService = LiveService(SUB_SERVICE, SUB_INTERFACE)
    private val carrierConfigService = LiveService(CARRIER_CONFIG_SERVICE, CARRIER_CONFIG_INTERFACE)
    private val telecomService = LiveService(TELECOM_SERVICE, TELECOM_INTERFACE)
    private val telephony: Any get() = telephonyService.get()
    private val subscriptions: Any get() = subscriptionService.get()
    private val carrierConfig: Any get() = carrierConfigService.get()
    private val telecom: Any get() = telecomService.get()

    override fun isInEmergencyCall(): Boolean {
        val result = invoke(telecom, listOf(RootBinderRequest.EMERGENCY_CALL_GETTER), emptyArray())
        return result as? Boolean ?: throw ApiThrewException("UnexpectedResult")
    }

    override fun subscriptionOf(slot: Int): Int? {
        val result = invoke(subscriptions, listOf("getSubId", "getSubIds"), arrayOf(Int::class.java), slot)
        val subId = when (result) {
            is Int -> result
            is IntArray -> result.firstOrNull()
            else -> null
        }
        // Valid subscription IDs start at 1. Negative values mean "no subscription".
        return subId?.takeIf { it > 0 }
    }

    override fun getAllowedNetworkTypes(subId: Int, reason: NetworkTypeReason): Long {
        val result = invoke(
            telephony,
            listOf("getAllowedNetworkTypesForReason"),
            arrayOf(Int::class.java, Int::class.java),
            subId,
            reason.code,
        )
        return result as? Long ?: throw ApiThrewException("UnexpectedResult")
    }

    override fun setAllowedNetworkTypes(subId: Int, reason: NetworkTypeReason, mask: Long): Boolean {
        val result = invoke(
            telephony,
            listOf("setAllowedNetworkTypesForReason"),
            arrayOf(Int::class.java, Int::class.java, Long::class.java),
            subId,
            reason.code,
            mask,
        )
        return result as? Boolean ?: throw ApiThrewException("UnexpectedResult")
    }

    /**
     * Reads the column `allowed_network_types_for_reasons` of the subscription database, a list such
     * as `user=...,enable_2g=...`, and returns the value of [reason].
     */
    override fun savedAllowedNetworkTypes(subId: Int, reason: NetworkTypeReason): Long? {
        val name = DB_REASON_NAMES[reason] ?: return null
        val text = invoke(
            subscriptions,
            listOf("getSubscriptionProperty"),
            arrayOf(Int::class.java, String::class.java, String::class.java, String::class.java),
            subId,
            ALLOWED_TYPES_COLUMN,
            ROOT_CALLING_PACKAGE,
            null,
        ) as? String ?: return null
        return SavedAllowedTypes.maskOf(text, name)
    }

    override fun getToggle(toggle: RootToggle, subId: Int?): Boolean {
        val result = if (subId == null) {
            invoke(telephony, toggle.getters, emptyArray())
        } else {
            invoke(telephony, toggle.getters, arrayOf(Int::class.java), subId)
        }
        return result as? Boolean ?: throw ApiThrewException("UnexpectedResult")
    }

    override fun setToggle(toggle: RootToggle, subId: Int?, enabled: Boolean): Boolean? {
        val bool = Boolean::class.java
        val result = if (subId == null) {
            invoke(telephony, toggle.setters, arrayOf(bool), enabled)
        } else {
            invoke(telephony, toggle.setters, arrayOf(Int::class.java, bool), subId, enabled)
        }
        return result as? Boolean
    }

    override fun isRadioOn(subId: Int): Boolean {
        val string = String::class.java
        // The method with the feature ID is newer. The caller package only names the caller for app
        // ops: the helper runs as uid 0, which holds the privileged phone state permission.
        val result = try {
            invoke(
                telephony,
                listOf("isRadioOnForSubscriberWithFeature"),
                arrayOf(Int::class.java, string, string),
                subId,
                CALLER_PACKAGE,
                null,
            )
        } catch (e: ApiMissingException) {
            invoke(telephony, listOf("isRadioOnForSubscriber"), arrayOf(Int::class.java, string), subId, CALLER_PACKAGE)
        }
        return result as? Boolean ?: throw ApiThrewException("UnexpectedResult")
    }

    override fun setRadio(subId: Int, on: Boolean): Boolean? {
        val result = invoke(
            telephony,
            listOf("setRadioForSubscriber"),
            arrayOf(Int::class.java, Boolean::class.java),
            subId,
            on,
        )
        return result as? Boolean
    }

    override fun handleMmi(subId: Int, dialString: String): Boolean {
        val result = invoke(
            telephony,
            listOf("handlePinMmiForSubscriber"),
            arrayOf(Int::class.java, String::class.java),
            subId,
            dialString,
        )
        return result as? Boolean ?: throw ApiThrewException("UnexpectedResult")
    }

    override fun iccId(subId: Int): String? {
        // Needs a device check: the signature of getActiveSubscriptionInfo differs by Android version.
        val info = invoke(
            subscriptions,
            listOf(RootBinderRequest.SUBSCRIPTION_INFO_GETTER),
            arrayOf(Int::class.java, String::class.java, String::class.java),
            subId,
            ROOT_CALLING_PACKAGE,
            null,
        ) ?: return null
        val iccid = try {
            info.javaClass.getMethod("getIccId").invoke(info) as? String
        } catch (e: ReflectiveOperationException) {
            throw ApiMissingException("getIccId")
        }
        return iccid?.takeIf { it.isNotEmpty() }
    }

    override fun carrierPrivilegeStatus(subId: Int, packageName: String): Int {
        val result = invoke(
            telephony,
            listOf(RootBinderRequest.CARRIER_PRIVILEGE_CHECK),
            arrayOf(Int::class.java, String::class.java),
            subId,
            packageName,
        )
        return result as? Int ?: throw ApiThrewException("UnexpectedResult")
    }

    override fun gpsLock(subId: Int): Int? {
        val string = String::class.java
        val config = try {
            invoke(
                carrierConfig,
                listOf(RootBinderRequest.CARRIER_CONFIG_GETTER),
                arrayOf(Int::class.java, string, string),
                subId,
                CALLER_PACKAGE,
                null,
            )
        } catch (e: ApiMissingException) {
            invoke(carrierConfig, listOf("getConfigForSubId"), arrayOf(Int::class.java, string), subId, CALLER_PACKAGE)
        }
        val bundle = config as? PersistableBundle ?: throw ApiThrewException("UnexpectedResult")
        val text = bundle.getString(RootBinderRequest.GPS_LOCK_KEY) ?: return null
        return try {
            Integer.decode(text.trim())
        } catch (e: NumberFormatException) {
            throw ApiThrewException("BadGpsLock")
        }
    }

    override fun overrideGpsLock(subId: Int, value: Int) {
        val bundle = PersistableBundle().apply { putString(RootBinderRequest.GPS_LOCK_KEY, value.toString()) }
        invoke(
            carrierConfig,
            listOf(RootBinderRequest.CARRIER_CONFIG_OVERRIDE),
            arrayOf(Int::class.java, PersistableBundle::class.java, Boolean::class.java),
            subId,
            bundle,
            false,
        )
    }

    /** Calls the first of [names] that exists with [types]. */
    override fun selectionChannels(subId: Int): List<SelectionSpec> {
        val result = invoke(
            telephony,
            listOf(RootBinderRequest.SELECTION_GETTER),
            arrayOf(Int::class.java),
            subId,
        )
        val list = result as? List<*> ?: throw ApiThrewException("UnexpectedResult")
        return list.map { item ->
            val spec = item ?: throw ApiThrewException("UnexpectedResult")
            val ran = callGetter(spec, "getRadioAccessNetwork") as? Int ?: throw ApiThrewException("UnexpectedResult")
            val bands = callGetter(spec, "getBands") as? IntArray ?: IntArray(0)
            val channels = callGetter(spec, "getChannels") as? IntArray ?: IntArray(0)
            try {
                SelectionSpec(ran, bands.toSet(), channels.toList())
            } catch (e: IllegalArgumentException) {
                // A band or channel list that the wire form cannot carry: it could not be put back.
                throw ApiThrewException("UnsupportedSelection")
            }
        }
    }

    override fun setSelectionChannels(subId: Int, specs: List<SelectionSpec>): Boolean {
        val specifierClass = try {
            Class.forName(SPECIFIER_CLASS)
        } catch (e: ClassNotFoundException) {
            throw ApiMissingException(SPECIFIER_CLASS)
        }
        val constructor = try {
            specifierClass.getConstructor(Int::class.java, IntArray::class.java, IntArray::class.java)
        } catch (e: NoSuchMethodException) {
            throw ApiMissingException("$SPECIFIER_CLASS.<init>")
        }
        val list = ArrayList<Any>(specs.size)
        for (spec in specs) {
            val bands = spec.bands.sorted().toIntArray()
            val channels = spec.channels.toIntArray()
            list += try {
                constructor.newInstance(spec.ran, bands, channels)
            } catch (e: InvocationTargetException) {
                throw ApiThrewException(e.targetException?.javaClass?.name ?: "UnknownException")
            } catch (e: ReflectiveOperationException) {
                throw ApiMissingException("$SPECIFIER_CLASS.<init>")
            }
        }
        val answer = BooleanCallback()
        val consumer = answer.proxy()
        val method = methodOf(
            telephony.javaClass,
            RootBinderRequest.SELECTION_SETTER,
            arrayOf(List::class.java, Int::class.java, consumer.interfaceType),
        ) ?: throw ApiMissingException(RootBinderRequest.SELECTION_SETTER)
        try {
            method.invoke(telephony, list, subId, consumer.instance)
        } catch (e: InvocationTargetException) {
            throw ApiThrewException(e.targetException?.javaClass?.name ?: "UnknownException")
        } catch (e: IllegalAccessException) {
            throw ApiMissingException(method.name)
        }
        return answer.await() ?: throw ApiThrewException("CallbackTimeout")
    }

    /**
     * A one-way boolean callback for the framework (`IBooleanConsumer`). The class is hidden, so the
     * callback is a dynamic proxy of the interface, and its binder is a plain [Binder] that reads
     * the one transaction of the interface: the interface token, then one int.
     */
    private class BooleanCallback {
        private val latch = CountDownLatch(1)
        private val value = AtomicReference<Boolean?>(null)

        class Proxied(val interfaceType: Class<*>, val instance: Any)

        private val binder = object : Binder() {
            override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
                if (code != IBinder.FIRST_CALL_TRANSACTION) return super.onTransact(code, data, reply, flags)
                data.enforceInterface(CONSUMER_DESCRIPTOR)
                accept(data.readInt() != 0)
                return true
            }
        }

        fun accept(answer: Boolean) {
            value.set(answer)
            latch.countDown()
        }

        fun proxy(): Proxied {
            val type = try {
                Class.forName(CONSUMER_CLASS)
            } catch (e: ClassNotFoundException) {
                throw ApiMissingException(CONSUMER_CLASS)
            }
            val instance = Proxy.newProxyInstance(type.classLoader, arrayOf(type)) { proxy, method, args ->
                when (method.name) {
                    "asBinder" -> binder
                    "accept" -> {
                        accept(args?.firstOrNull() as? Boolean ?: false)
                        null
                    }
                    "hashCode" -> System.identityHashCode(proxy)
                    "equals" -> proxy === args?.firstOrNull()
                    else -> "BooleanCallback"
                }
            }
            return Proxied(type, instance)
        }

        /** The answer, or null when the phone service did not call back in [CALLBACK_WAIT_MS]. */
        fun await(): Boolean? {
            latch.await(CALLBACK_WAIT_MS, TimeUnit.MILLISECONDS)
            return value.get()
        }
    }

    private fun callGetter(target: Any, name: String): Any? = try {
        target.javaClass.getMethod(name).invoke(target)
    } catch (e: ReflectiveOperationException) {
        throw ApiMissingException(name)
    }

    private fun invoke(target: Any, names: List<String>, types: Array<Class<*>>, vararg args: Any?): Any? {
        val method = names.firstNotNullOfOrNull { methodOf(target.javaClass, it, types) }
            ?: throw ApiMissingException(names.first())
        return try {
            method.invoke(target, *args)
        } catch (e: InvocationTargetException) {
            throw ApiThrewException(e.targetException?.javaClass?.name ?: "UnknownException")
        } catch (e: IllegalAccessException) {
            throw ApiMissingException(method.name)
        }
    }

    private fun methodOf(type: Class<*>, name: String, types: Array<Class<*>>): Method? = try {
        type.getMethod(name, *types)
    } catch (e: NoSuchMethodException) {
        null
    }

    /**
     * One system service, looked up when first used and again whenever its binder died. A service
     * that is not registered now (its process is starting again) gives
     * [RootBinderWire.DETAIL_SERVICE_NOT_READY], a state that passes, never "missing".
     */
    private class LiveService(private val name: String, private val interfaceName: String) {
        private var binder: IBinder? = null
        private var proxy: Any? = null

        @Synchronized
        fun get(): Any {
            val known = proxy
            if (known != null && binder?.isBinderAlive == true) return known
            proxy = null
            binder = null
            val fresh = lookUp()
            val stub = try {
                Class.forName(interfaceName + STUB_SUFFIX)
                    .getMethod("asInterface", IBinder::class.java)
                    .invoke(null, fresh)
            } catch (e: ReflectiveOperationException) {
                throw ApiMissingException("$interfaceName.asInterface")
            } ?: throw ApiMissingException("$interfaceName.asInterface")
            binder = fresh
            proxy = stub
            return stub
        }

        private fun lookUp(): IBinder = try {
            val manager = Class.forName(SERVICE_MANAGER)
            manager.getMethod("getService", String::class.java).invoke(null, name) as? IBinder
        } catch (e: ReflectiveOperationException) {
            throw ApiMissingException("$SERVICE_MANAGER.getService")
        } ?: throw ApiThrewException(RootBinderWire.DETAIL_SERVICE_NOT_READY)
    }

    private companion object {
        const val SERVICE_MANAGER: String = "android.os.ServiceManager"

        /** The calling package for calls of the uid-0 helper. */
        const val ROOT_CALLING_PACKAGE: String = "android"

        /** `SubscriptionManager.ALLOWED_NETWORK_TYPES`: the database column of the saved masks. */
        private const val ALLOWED_TYPES_COLUMN: String = "allowed_network_types_for_reasons"

        /** The names of the reasons in that column (Android's `Phone` writes them). */
        private val DB_REASON_NAMES: Map<NetworkTypeReason, String> = mapOf(
            NetworkTypeReason.USER to "user",
            NetworkTypeReason.ENABLE_2G to "enable_2g",
        )

        const val PHONE_SERVICE: String = "phone"
        const val SUB_SERVICE: String = "isub"
        const val TELEPHONY_INTERFACE: String = "com.android.internal.telephony.ITelephony"
        const val SUB_INTERFACE: String = "com.android.internal.telephony.ISub"
        const val TELECOM_SERVICE: String = "telecom"
        const val TELECOM_INTERFACE: String = "com.android.internal.telecom.ITelecomService"
        const val CARRIER_CONFIG_SERVICE: String = "carrier_config"
        const val CARRIER_CONFIG_INTERFACE: String = "com.android.internal.telephony.ICarrierConfigLoader"
        const val CALLER_PACKAGE: String = "com.android.shell"
        const val SPECIFIER_CLASS: String = "android.telephony.RadioAccessSpecifier"
        const val CONSUMER_CLASS: String = "com.android.internal.telephony.IBooleanConsumer"
        const val CONSUMER_DESCRIPTOR: String = CONSUMER_CLASS

        /** The longest wait for the callback of the phone service. The invoker waits 3 s for the answer. */
        const val CALLBACK_WAIT_MS: Long = 2_000L
        val STUB_SUFFIX: String = "${'$'}Stub"
    }
}

/** Reads the saved allowed network types list of the subscription database. */
internal object SavedAllowedTypes {
    private const val MAX_TEXT = 512

    /**
     * The value of [name] in the saved list [text] (`name=value` pairs split by commas), or null
     * when the list has no such pair, its value is not a mask, or the text is too long.
     */
    fun maskOf(text: String, name: String): Long? {
        if (text.length > MAX_TEXT) return null
        for (pair in text.split(',')) {
            val at = pair.indexOf('=')
            if (at <= 0 || pair.substring(0, at).trim() != name) continue
            return pair.substring(at + 1).trim().toLongOrNull()?.takeIf { it >= 0L }
        }
        return null
    }
}
