package dev.nightjar.mast.hook.core

import dev.nightjar.mast.hook.entry.HookScope

/**
 * Marks a [HookPlugin] for the generated plug-in index. The annotation processor in `:hook:ksp`
 * lists every marked class in [GENERATED_INDEX_CLASS], so no hand-edited list exists.
 *
 * The class must be a non-abstract class with a public no-argument constructor, or an object.
 */
@Target(AnnotationTarget.CLASS)
@Retention(AnnotationRetention.BINARY)
annotation class NjHook

/** Name of the class the annotation processor generates. The module entry loads it by this name. */
const val GENERATED_INDEX_CLASS: String = "dev.nightjar.mast.hook.core.GeneratedHookIndex"

/**
 * One hook plug-in. The runtime creates it in each scoped process, asks [matches], and calls
 * [install] once per process when it matches.
 *
 * A plug-in never touches Xposed directly. It resolves and hooks methods through the [HookSink],
 * which wraps every callback in the isolation wrapper.
 */
interface HookPlugin {
    /**
     * Stable descriptive id, for example `oplus_keylog`. Kill switches and reports use it.
     * It must match [HookPlugin.ID_PATTERN].
     */
    val id: String

    /** The process the plug-in runs in. Plug-ins of other scopes stay out of this process. */
    val scope: HookScope

    /**
     * True for a plug-in that serves commands or runs its own observer and needs no method hook
     * (a kill switch, the health reporter, a command handler). Every other plug-in that ends its
     * install with no hook and no unresolved target is reported as unresolved, never as healthy.
     */
    val needsNoHook: Boolean get() = false

    /** True when the plug-in supports this device and API level. It must be cheap and side-effect free. */
    fun matches(device: DeviceInfo, apiLevel: Int): Boolean

    /** Resolves and hooks the target methods. A missing method is marked unresolved, not thrown. */
    fun install(classLoader: ClassLoader, sink: HookSink)

    companion object {
        /** Lower-case letters, digits and underscores, 1 to 64 characters, starting with a letter. */
        val ID_PATTERN: Regex = Regex("[a-z][a-z0-9_]{0,63}")
    }
}

/** Device facts a plug-in may match on. Values are empty strings when unknown, never null. */
data class DeviceInfo(
    val manufacturer: String,
    val brand: String,
    val model: String,
    val device: String,
)

/**
 * One generated index entry: the plug-in class name (for reports when creation fails) and a
 * factory that creates the plug-in.
 */
class HookPluginEntry(val className: String, val create: () -> HookPlugin)
