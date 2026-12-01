package dev.nightjar.mast.hook.core

import java.lang.reflect.Constructor
import java.lang.reflect.Member
import java.lang.reflect.Method

/**
 * Plug-in code for one hooked method. Both methods run on the hooked thread: copy the fields you
 * need, then hand the rest to [HookSink.background].
 */
interface HookCallback {
    /** Runs before the original method. */
    fun before(call: HookCall) {}

    /** Runs after the original method (also when the original threw). */
    fun after(call: HookCall) {}
}

/** Which side of the original method a callback runs on. */
enum class HookPhase { BEFORE, AFTER }

/**
 * One hooked call as the hook framework sees it. The Xposed adapter implements it in
 * production. Tests implement it with fakes.
 */
interface HookFrame {
    val method: Member
    val thisObject: Any?

    /** The live argument array. The wrapper never hands it to plug-in code. */
    val args: Array<Any?>
    val result: Any?
    val throwable: Throwable?

    /** In [HookPhase.BEFORE] this skips the original method and returns [value]. */
    fun setResult(value: Any?)
    fun setArg(index: Int, value: Any?)
}

/**
 * The view of a call that a [HookCallback] gets. Changes are staged: the wrapper applies them only
 * when the callback returns normally. A callback that
 * throws therefore leaves the original call unmodified.
 */
class HookCall internal constructor(
    private val frame: HookFrame,
    val phase: HookPhase,
    /**
     * In [HookPhase.AFTER]: true when the wrapper committed the changes that the callback staged in
     * [HookPhase.BEFORE] of this call (for example a skip of the original method). A callback uses
     * this, never its own fresh read of the kill switch, because that state can
     * change between the two phases. Always false in [HookPhase.BEFORE].
     */
    val beforeCommitted: Boolean = false,
) {
    private var stagedArgs: Array<Any?>? = null
    private var stagedResult: Any? = null
    private var resultStaged = false

    val method: Member get() = frame.method
    val thisObject: Any? get() = frame.thisObject
    val argCount: Int get() = frame.args.size

    /** The argument at [index], with any staged replacement. Throws when [index] is out of range. */
    fun arg(index: Int): Any? {
        val staged = stagedArgs
        return if (staged != null) staged[index] else frame.args[index]
    }

    /** The result of the original method, or the staged replacement. Null in [HookPhase.BEFORE]. */
    val result: Any? get() = if (resultStaged) stagedResult else frame.result

    /** What the original method threw, if anything. Null in [HookPhase.BEFORE]. */
    val throwable: Throwable? get() = if (resultStaged) null else frame.throwable

    /** Stages a new argument value. Only valid in [HookPhase.BEFORE]. */
    fun replaceArg(index: Int, value: Any?) {
        check(phase == HookPhase.BEFORE) { "arguments can change only before the call" }
        if (index < 0 || index >= frame.args.size) throw IndexOutOfBoundsException("argument $index")
        val staged = stagedArgs ?: frame.args.copyOf().also { stagedArgs = it }
        staged[index] = value
    }

    /** Stages a result. In [HookPhase.BEFORE] the original method is then skipped. */
    fun replaceResult(value: Any?) {
        stagedResult = value
        resultStaged = true
    }

    /**
     * Stages a skip of the original method that holds the operation until later (for example the
     * end of a call). The hook runs the original call later itself.
     */
    fun holdOperation() {
        replaceResult(null)
        holdsOperation = true
    }

    /** True when [holdOperation] staged the skip. */
    internal var holdsOperation: Boolean = false
        private set

    internal val hasChanges: Boolean get() = stagedArgs != null || resultStaged

    /**
     * Checks every staged value against the hooked member's declared types. Returns null when all
     * values fit, or the first mismatch. A wrong type would make the hooked process throw or
     * misbehave, so the wrapper drops all staged changes on any mismatch.
     *
     * Rules: a primitive type takes only its boxed class, never null. A `void` method and a
     * constructor take only a null result. A reference type takes null or any instance of it.
     */
    internal fun typeMismatch(): String? {
        val member = frame.method
        val parameterTypes: Array<Class<*>> = when (member) {
            is Method -> member.parameterTypes
            is Constructor<*> -> member.parameterTypes
            else -> return "not a method or constructor"
        }
        stagedArgs?.let { staged ->
            if (staged.size != parameterTypes.size) return "argument count"
            for (i in staged.indices) {
                if (staged[i] !== frame.args[i] && !fits(parameterTypes[i], staged[i])) return "argument $i type"
            }
        }
        if (resultStaged) {
            val resultType = if (member is Method) member.returnType else java.lang.Void.TYPE
            if (!fits(resultType, stagedResult)) return "result type"
        }
        return null
    }

    internal fun commit() {
        stagedArgs?.let { staged ->
            for (i in staged.indices) {
                if (staged[i] !== frame.args[i]) frame.setArg(i, staged[i])
            }
        }
        if (resultStaged) frame.setResult(stagedResult)
    }

    private companion object {
        val BOXED: Map<Class<*>, Class<*>> = mapOf(
            Boolean::class.javaPrimitiveType!! to Boolean::class.javaObjectType,
            Byte::class.javaPrimitiveType!! to Byte::class.javaObjectType,
            Char::class.javaPrimitiveType!! to Char::class.javaObjectType,
            Short::class.javaPrimitiveType!! to Short::class.javaObjectType,
            Int::class.javaPrimitiveType!! to Int::class.javaObjectType,
            Long::class.javaPrimitiveType!! to Long::class.javaObjectType,
            Float::class.javaPrimitiveType!! to Float::class.javaObjectType,
            Double::class.javaPrimitiveType!! to Double::class.javaObjectType,
        )

        fun fits(type: Class<*>, value: Any?): Boolean = when {
            type == java.lang.Void.TYPE -> value == null
            type.isPrimitive -> value != null && BOXED[type]?.isInstance(value) == true
            else -> value == null || type.isInstance(value)
        }
    }
}
