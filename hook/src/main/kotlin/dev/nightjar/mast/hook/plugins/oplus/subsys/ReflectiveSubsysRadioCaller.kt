package dev.nightjar.mast.hook.plugins.oplus.subsys

import android.os.Handler
import android.os.HandlerThread
import android.os.Message
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Calls the `RadioService` of `com.oplus.subsys` in its own process, the way the service's own
 * callers do: `RadioFactory.getRadio(slot)` gives the service of the SIM slot, the method is found
 * by name and exact parameter types, and the last argument is a `Message` whose callback gets
 * the `AsyncResult` of the answer. The service sends the request to the subsys HAL with its own
 * serial, so the answer comes back to this message and never to another caller.
 *
 * Only the methods of [SubsysMethod] are ever looked up. No binder transaction code is used.
 *
 * Results:
 * - No `RadioFactory`, no service for the slot, the service not ready, no method with the exact
 *   types, or an argument the reflection refuses: [SubsysCallResult.NotSent]. Nothing was sent.
 * - The method threw, or no answer came within [timeoutMs]: [SubsysCallResult.Failed]. The call
 *   may have reached the modem.
 * - An answer without an exception: result code 0. An answer with an exception: the error code
 *   of the exception when it has one, else [SERVICE_ERROR].
 *
 * @param classLoader The class loader of `com.oplus.subsys`.
 * @param timeoutMs The longest wait for the answer. It must stay below the app's command timeout.
 */
internal class ReflectiveSubsysRadioCaller(
    private val classLoader: ClassLoader,
    /** The class that gives the radio of a slot. Its name comes from the device profile. */
    private val factoryClass: String,
    /** The static method of [factoryClass] that takes the slot. Its name comes from the device profile. */
    private val factoryMethod: String,
    private val timeoutMs: Long = DEFAULT_TIMEOUT_MS,
) : SubsysRadioCaller {
    // The answers arrive on this thread, so the command thread can wait for them.
    private val handler: Handler by lazy {
        val thread = HandlerThread(THREAD_NAME).apply { start() }
        Handler(thread.looper)
    }

    override fun call(command: SubsysRadioCommand): SubsysCallResult {
        val radio = when (val found = radioOf(command.slot)) {
            is Found -> found.radio
            is Missing -> return SubsysCallResult.NotSent(found.reason)
        }
        val method = try {
            radio.javaClass.getMethod(command.method.methodName, *parameterTypes(command.method))
        } catch (e: NoSuchMethodException) {
            return SubsysCallResult.NotSent("method_missing")
        } catch (e: SecurityException) {
            return SubsysCallResult.NotSent("method_missing")
        }
        val reply = AtomicReference<Any?>()
        val answered = CountDownLatch(1)
        val message = try {
            obtain { obj ->
                reply.set(obj)
                answered.countDown()
            }
        } catch (e: RuntimeException) {
            return SubsysCallResult.NotSent("no_reply_thread")
        }
        val values = arrayOf(*argumentValues(command), message)
        try {
            method.invoke(radio, *values)
        } catch (e: IllegalAccessException) {
            return SubsysCallResult.NotSent("invoke_refused")
        } catch (e: IllegalArgumentException) {
            return SubsysCallResult.NotSent("invoke_refused")
        } catch (e: InvocationTargetException) {
            return SubsysCallResult.Failed("service_threw")
        }
        val inTime = try {
            answered.await(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
        if (!inTime) return SubsysCallResult.Failed("timeout")
        val answer = reply.get()
        return if (command.method.isRead) readResultOf(answer, command.args.first().toInt()) else resultOf(answer)
    }

    private sealed interface RadioLookup
    private class Found(val radio: Any) : RadioLookup
    private class Missing(val reason: String) : RadioLookup

    private fun radioOf(slot: Int): RadioLookup = try {
        val factory = Class.forName(factoryClass, false, classLoader)
        val radio = factory.getMethod(factoryMethod, Int::class.javaPrimitiveType).invoke(null, slot)
        if (radio == null) Missing("no_radio") else Found(radio)
    } catch (e: ClassNotFoundException) {
        Missing("no_radio_factory")
    } catch (e: NoSuchMethodException) {
        Missing("no_radio_factory")
    } catch (e: LinkageError) {
        Missing("no_radio_factory")
    } catch (e: InvocationTargetException) {
        // The factory throws until it made its default radios at the service start.
        Missing("radio_not_ready")
    } catch (e: ReflectiveOperationException) {
        Missing("no_radio_factory")
    } catch (e: RuntimeException) {
        Missing("no_radio_factory")
    }

    private fun obtain(onAnswer: (Any?) -> Unit): Message {
        val holder = AtomicReference<Message>()
        // The callback runs on the handler thread when the service sends the message back. It reads
        // the result before the platform recycles the message.
        val message = Message.obtain(handler) { onAnswer(holder.get()?.obj) }
        holder.set(message)
        return message
    }

    companion object {
        /** The longest wait for the service answer. The app waits longer for the command answer. */
        const val DEFAULT_TIMEOUT_MS: Long = 6_000L

        /** The result code of an answer with an exception that has no error code. */
        const val SERVICE_ERROR: Int = -1

        private const val THREAD_NAME = "nj-subsys-reply"
        private val ERROR_CODE_METHODS = listOf("getErrorCode", "getError", "getCode")

        /** The service parameter types of [method]: its arguments, then the result `Message`. */
        fun parameterTypes(method: SubsysMethod): Array<Class<*>> = parameterKinds(method.args) + Message::class.java

        /** The parameter types of [args], without the result `Message`. */
        fun parameterKinds(args: List<SubsysArg>): Array<Class<*>> = args.map { kind ->
            when (kind) {
                SubsysArg.INT -> Int::class.javaPrimitiveType!!
                SubsysArg.DURATION_MS -> Long::class.javaPrimitiveType!!
                SubsysArg.BOOL -> Boolean::class.javaPrimitiveType!!
                SubsysArg.INT_LIST_OF_ONE -> IntArray::class.java
            }
        }.toTypedArray()

        /** The boxed argument values of [command], in order, of the parameter types. */
        fun argumentValues(command: SubsysRadioCommand): Array<Any> =
            command.method.args.zip(command.args).map { (kind, value) ->
                when (kind) {
                    SubsysArg.INT -> value.toInt()
                    SubsysArg.DURATION_MS -> value
                    SubsysArg.BOOL -> value == 1L
                    SubsysArg.INT_LIST_OF_ONE -> intArrayOf(value.toInt())
                }
            }.toTypedArray()

        /**
         * The result of the `AsyncResult` [obj] of a scene read for [sceneId]: the answer of
         * [resultOf], with the state of the scene as the value when the answer is a success and
         * its `result` lists the scene. The list holds `RadioSceneMode` objects; their scene ID and
         * state are read by getter or field name, so a renamed class part gives no value, not a
         * wrong one.
         */
        fun readResultOf(obj: Any?, sceneId: Int): SubsysCallResult {
            val base = resultOf(obj)
            if (base !is SubsysCallResult.Answered || base.resultCode != 0 || obj == null) return base
            val list = try {
                obj.javaClass.getField(RESULT_FIELD).get(obj)
            } catch (e: ReflectiveOperationException) {
                return base
            } catch (e: RuntimeException) {
                return base
            }
            val entries = (list as? Array<*>)?.take(MAX_SCENES).orEmpty()
            for (entry in entries) {
                if (entry == null) continue
                val id = intPart(entry, SCENE_ID_NAMES) ?: continue
                if (id != sceneId) continue
                return SubsysCallResult.Answered(0, intPart(entry, SCENE_STATE_NAMES))
            }
            return base
        }

        /** The first of [names] that [entry] has as an int getter or an int field, or null. */
        private fun intPart(entry: Any, names: List<String>): Int? {
            for (name in names) {
                val getter = "get" + name.replaceFirstChar { it.uppercaseChar() }
                val viaGetter = try {
                    val method = entry.javaClass.getMethod(getter)
                    if (method.returnType == Int::class.javaPrimitiveType) method.invoke(entry) as? Int else null
                } catch (e: ReflectiveOperationException) {
                    null
                } catch (e: RuntimeException) {
                    null
                }
                if (viaGetter != null) return viaGetter
                val viaField = try {
                    val field = entry.javaClass.getDeclaredField(name)
                    field.isAccessible = true
                    if (field.type == Int::class.javaPrimitiveType) field.getInt(entry) else null
                } catch (e: ReflectiveOperationException) {
                    null
                } catch (e: RuntimeException) {
                    null
                }
                if (viaField != null) return viaField
            }
            return null
        }

        private const val RESULT_FIELD = "result"
        private const val MAX_SCENES = 64
        private val SCENE_ID_NAMES = listOf("sceneId", "mSceneId")
        private val SCENE_STATE_NAMES = listOf("sceneState", "mSceneState")

        /** The result of the `AsyncResult` [obj] of an answer. */
        fun resultOf(obj: Any?): SubsysCallResult {
            if (obj == null) return SubsysCallResult.Failed("no_result")
            val exception = try {
                obj.javaClass.getField(EXCEPTION_FIELD).get(obj)
            } catch (e: ReflectiveOperationException) {
                return SubsysCallResult.Failed("unknown_result")
            } catch (e: RuntimeException) {
                return SubsysCallResult.Failed("unknown_result")
            }
            if (exception == null) return SubsysCallResult.Answered(0)
            return SubsysCallResult.Answered(errorCode(exception) ?: SERVICE_ERROR)
        }

        private const val EXCEPTION_FIELD = "exception"

        // A code of 0 would read as success, so an exception never gives 0.
        private fun errorCode(exception: Any): Int? {
            for (name in ERROR_CODE_METHODS) {
                val method: Method = try {
                    exception.javaClass.getMethod(name)
                } catch (e: ReflectiveOperationException) {
                    continue
                } catch (e: RuntimeException) {
                    continue
                }
                if (method.returnType != Int::class.javaPrimitiveType) continue
                val code = try {
                    method.invoke(exception) as? Int
                } catch (e: ReflectiveOperationException) {
                    null
                } catch (e: RuntimeException) {
                    null
                }
                if (code != null && code != 0) return code
            }
            return null
        }
    }
}
