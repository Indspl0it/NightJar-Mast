package dev.nightjar.mast.hook.core

import java.lang.reflect.Member
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.Collections
import java.util.WeakHashMap

/**
 * Finds a class loader that the phone process creates for its OEM telephony extension, and tells
 * the plug-in when one appears. Some OEM builds load their telephony classes in a separate class
 * loader, so `Class.forName(name, false, <loader of com.android.phone>)` cannot see them.
 *
 * The device profile names the source, so no class name of an OEM is built into the hook. The value
 * of the profile item [ITEM] is `Class#member`:
 *
 * The item can list several sources, tried in order (the first that gives a loader or installs a
 *   hook wins). A value that is not a loader gives its own class loader, unless that is the loader
 *   of the phone process or of the source class: then this phone has no separate OEM loader.
 *
 * - `Class#field`: a static field that holds the loader, or an object that has the loader. It is
 *   read at once. A field that is empty or not static is reported as unresolved: nothing can say
 *   when it will be filled.
 * - `Class#method`: the method that creates or returns the loader. It is hooked (a late hook), and
 *   the value it returns is the loader. Every method of that name on the class is hooked.
 * - `Class#<init>`: a class whose instances are loaders. Every constructor is hooked, and the new
 *   instance is the loader.
 *
 * The callback only checks the value and hands the loader to [onLoader] on the background thread
 * of the hook. A loader is passed once. At most [MAX_LOADERS] different loaders are passed, so a
 * process that creates loaders without end cannot keep the thread busy. Nothing here changes an
 * argument or a result of the hooked method.
 *
 * @param sink the sink of the plug-in
 * @param onLoader called on the background thread for each new loader
 */
class OemLoaderSource(
    private val sink: HookSink,
    private val onLoader: (ClassLoader) -> Unit,
) {
    private val seen: MutableSet<ClassLoader> = Collections.synchronizedSet(
        Collections.newSetFromMap(WeakHashMap<ClassLoader, Boolean>()),
    )

    @Volatile
    private var passed: Int = 0

    /** How many different loaders the source has given so far. */
    val loaderCount: Int get() = passed

    @Volatile
    private var armedFor: String? = null

    /** Loaders that are no OEM loader: the loader of the phone process and the one of the source class. */
    @Volatile
    private var excluded: List<ClassLoader> = emptyList()

    /** True once [arm] set up a source for [spec] (the same text again does nothing). */
    fun isArmed(spec: String): Boolean = armedFor == spec

    /**
     * Sets up the first usable source of [specs], in order: a static field that already holds the
     * loader wins; when it is empty, the next source (usually the late hook of the method that
     * fills it) is set up. Each source that fails is marked unresolved with its reason. Returns
     * true when one source is set up.
     */
    fun armAll(specs: List<String>, baseLoader: ClassLoader): Boolean {
        for (spec in specs) {
            if (arm(spec, baseLoader)) return true
        }
        return false
    }

    /**
     * Sets up the source named by [spec] (`Class#member`), looking the class up in [baseLoader].
     * Returns true when a field was read or at least one hook was installed. A source that cannot
     * be used is marked unresolved with its reason. Never throws.
     */
    fun arm(spec: String, baseLoader: ClassLoader): Boolean {
        if (armedFor == spec) return true
        val (className, member) = HookTargetData.parseTarget(spec)
        if (member == null) {
            sink.markUnresolved(label(spec), "not a Class#member name")
            return false
        }
        val owner = when (val loaded = MemberResolver.loadClass(baseLoader, className)) {
            is MemberResolver.Resolution.Found -> loaded.value
            is MemberResolver.Resolution.Missing -> {
                sink.markUnresolved(label(spec), loaded.reason)
                return false
            }
        }
        excluded = listOfNotNull(baseLoader, owner.classLoader)
        val armed = try {
            when (member) {
                CONSTRUCTOR -> hookAll(spec, owner.declaredConstructors.asList())
                else -> armNamed(spec, owner, member)
            }
        } catch (t: Throwable) {
            if (t is InterruptedException) Thread.currentThread().interrupt()
            sink.markUnresolved(label(spec), "lookup failed: ${t.javaClass.simpleName}")
            false
        }
        if (armed) armedFor = spec
        return armed
    }

    private fun armNamed(spec: String, owner: Class<*>, member: String): Boolean {
        val methods = methodsNamed(owner, member)
        if (methods.isNotEmpty()) return hookAll(spec, methods)
        val field = fieldNamed(owner, member)
        if (field == null) {
            sink.markUnresolved(label(spec), "no method or field of this name")
            return false
        }
        if (!Modifier.isStatic(field.modifiers)) {
            sink.markUnresolved(label(spec), "field is not static")
            return false
        }
        field.isAccessible = true
        val value = field.get(null)
        if (!accept(value)) {
            sink.markUnresolved(label(spec), "static field holds no OEM class loader")
            return false
        }
        return true
    }

    private fun hookAll(spec: String, members: List<Member>): Boolean {
        if (members.isEmpty()) {
            sink.markUnresolved(label(spec), "no constructor or method to hook")
            return false
        }
        var hooked = 0
        for (target in members) {
            if (sink.safeHook(target, LoaderCallback())) hooked++
        }
        return hooked > 0
    }

    private inner class LoaderCallback : HookCallback {
        override fun after(call: HookCall) {
            if (call.throwable != null) return
            val isConstructor = call.method !is Method
            accept(if (isConstructor) call.thisObject else call.result)
        }
    }

    /**
     * Takes a loader from [value]: a [ClassLoader], or an object whose class has a loader other than
     * the one of this hook. Returns true when [value] gave a loader (new or seen before).
     */
    internal fun accept(value: Any?): Boolean {
        val loader = when (value) {
            null -> return false
            is ClassLoader -> value
            else -> value.javaClass.classLoader ?: return false
        }
        // The loader of the phone process, or of the class that holds the source, is no OEM loader:
        // an object of the factory itself means this phone has none.
        if (excluded.any { it === loader }) return false
        if (!seen.add(loader)) return true
        val count = synchronized(this) {
            passed += 1
            passed
        }
        if (count > MAX_LOADERS) return true
        sink.background { onLoader(loader) }
        return true
    }

    private fun label(spec: String): String = "${sink.hookId}.$ITEM:$spec"

    companion object {
        /** The device profile item that names the loader source. */
        const val ITEM: String = "loader_source"

        /** The member name that stands for the constructors of a class. */
        const val CONSTRUCTOR: String = "<init>"

        /** Most loaders passed to the plug-in. */
        const val MAX_LOADERS: Int = 8

        private fun methodsNamed(owner: Class<*>, name: String): List<Method> {
            val found = ArrayList<Method>()
            var current: Class<*>? = owner
            while (current != null && current != Any::class.java) {
                for (method in current.declaredMethods) {
                    if (method.name == name && !Modifier.isAbstract(method.modifiers)) found += method
                }
                if (found.isNotEmpty()) break
                current = current.superclass
            }
            return found
        }

        private fun fieldNamed(owner: Class<*>, name: String): java.lang.reflect.Field? {
            var current: Class<*>? = owner
            while (current != null && current != Any::class.java) {
                try {
                    return current.getDeclaredField(name)
                } catch (_: NoSuchFieldException) {
                    current = current.superclass
                }
            }
            return null
        }
    }
}
