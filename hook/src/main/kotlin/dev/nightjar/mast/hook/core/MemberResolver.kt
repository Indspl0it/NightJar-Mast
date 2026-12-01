package dev.nightjar.mast.hook.core

import java.lang.reflect.Constructor
import java.lang.reflect.Method

/**
 * Plain-reflection lookups for hook targets. It uses no Xposed classes, so JVM tests run it on
 * fake classes. Every lookup returns a [Resolution]; nothing throws.
 */
internal object MemberResolver {

    sealed interface Resolution<out T> {
        data class Found<T>(val value: T) : Resolution<T>
        data class Missing(val reason: String) : Resolution<Nothing>
    }

    fun findMethod(
        classLoader: ClassLoader,
        className: String,
        methodName: String,
        parameterTypes: Array<out Any>,
    ): Resolution<Method> {
        if (methodName.isBlank()) return Resolution.Missing("blank method name")
        val owner = when (val c = loadClass(classLoader, className)) {
            is Resolution.Found -> c.value
            is Resolution.Missing -> return c
        }
        val types = when (val t = resolveTypes(classLoader, parameterTypes)) {
            is Resolution.Found -> t.value
            is Resolution.Missing -> return t
        }
        var current: Class<*>? = owner
        while (current != null) {
            try {
                return Resolution.Found(current.getDeclaredMethod(methodName, *types))
            } catch (_: NoSuchMethodException) {
                current = current.superclass
            } catch (e: SecurityException) {
                return Resolution.Missing(e.javaClass.simpleName)
            } catch (e: LinkageError) {
                // A parameter or return type of some method on the class failed to load.
                return Resolution.Missing(e.javaClass.simpleName)
            }
        }
        return Resolution.Missing("NoSuchMethodException")
    }

    fun findConstructor(
        classLoader: ClassLoader,
        className: String,
        parameterTypes: Array<out Any>,
    ): Resolution<Constructor<*>> {
        val owner = when (val c = loadClass(classLoader, className)) {
            is Resolution.Found -> c.value
            is Resolution.Missing -> return c
        }
        val types = when (val t = resolveTypes(classLoader, parameterTypes)) {
            is Resolution.Found -> t.value
            is Resolution.Missing -> return t
        }
        return try {
            Resolution.Found(owner.getDeclaredConstructor(*types))
        } catch (e: NoSuchMethodException) {
            Resolution.Missing(e.javaClass.simpleName)
        } catch (e: SecurityException) {
            Resolution.Missing(e.javaClass.simpleName)
        } catch (e: LinkageError) {
            Resolution.Missing(e.javaClass.simpleName)
        }
    }

    /** Loads a class without running its static initializer. */
    fun loadClass(classLoader: ClassLoader, name: String): Resolution<Class<*>> {
        val trimmed = name.trim()
        if (trimmed.isEmpty()) return Resolution.Missing("blank class name")
        if (trimmed.endsWith("[]")) {
            return when (val component = loadClass(classLoader, trimmed.removeSuffix("[]"))) {
                is Resolution.Found ->
                    try {
                        // Throws IllegalArgumentException for void and for more than 255 dimensions.
                        Resolution.Found(java.lang.reflect.Array.newInstance(component.value, 0).javaClass)
                    } catch (e: IllegalArgumentException) {
                        Resolution.Missing(e.javaClass.simpleName)
                    }
                is Resolution.Missing -> component
            }
        }
        PRIMITIVES[trimmed]?.let { return Resolution.Found(it) }
        return try {
            Resolution.Found(Class.forName(trimmed, false, classLoader))
        } catch (e: ClassNotFoundException) {
            Resolution.Missing(e.javaClass.simpleName)
        } catch (e: LinkageError) {
            Resolution.Missing(e.javaClass.simpleName)
        } catch (e: SecurityException) {
            Resolution.Missing(e.javaClass.simpleName)
        }
    }

    private fun resolveTypes(classLoader: ClassLoader, types: Array<out Any>): Resolution<Array<Class<*>>> {
        val out = arrayOfNulls<Class<*>>(types.size)
        for (i in types.indices) {
            out[i] = when (val type = types[i]) {
                is Class<*> -> type
                is String -> when (val c = loadClass(classLoader, type)) {
                    is Resolution.Found -> c.value
                    is Resolution.Missing -> return Resolution.Missing("parameter $i: ${c.reason}")
                }
                else -> return Resolution.Missing("parameter $i: not a Class or a class name")
            }
        }
        @Suppress("UNCHECKED_CAST")
        return Resolution.Found(out as Array<Class<*>>)
    }

    private val PRIMITIVES: Map<String, Class<*>> = mapOf(
        "boolean" to Boolean::class.javaPrimitiveType!!,
        "byte" to Byte::class.javaPrimitiveType!!,
        "char" to Char::class.javaPrimitiveType!!,
        "short" to Short::class.javaPrimitiveType!!,
        "int" to Int::class.javaPrimitiveType!!,
        "long" to Long::class.javaPrimitiveType!!,
        "float" to Float::class.javaPrimitiveType!!,
        "double" to Double::class.javaPrimitiveType!!,
        "void" to java.lang.Void.TYPE,
    )
}
