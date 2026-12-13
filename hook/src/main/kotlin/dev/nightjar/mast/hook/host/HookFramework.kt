package dev.nightjar.mast.hook.host

/**
 * Tells the app whether a hook framework loaded this module into the app's own process.
 *
 * The framework loads the module into the module's own package too, before the Application of the
 * app is made. The module entry then sets [loaded] in the app's copy of this class, through the
 * class loader of the app ([markIn]). The module classes of the framework are a second copy in
 * another class loader, so a plain write from the module would not reach the app.
 *
 * So at app start, before any hooked process linked, the app knows at once that the framework runs
 * and the module is enabled. Without a framework nothing sets the flag and it stays false. No
 * event is needed: the write happens before the first app code runs.
 */
object HookFramework {
    /** Name of this class, for the write through the app's class loader. */
    internal const val CLASS_NAME: String = "dev.nightjar.mast.hook.host.HookFramework"

    /** Name of the static field that the module entry sets. The R8 rules keep it and its name. */
    internal const val FIELD_NAME: String = "loaded"

    // Written only through reflection by the module entry, before the Application exists.
    @Volatile
    private var loaded: Boolean = false

    /** True when a hook framework loaded this module into the process of the app. */
    fun loadedInThisProcess(): Boolean = loaded

    /**
     * Sets the flag in the copy of this class that [appClassLoader] loads (the app's own copy).
     * Returns true when the flag is set. Never throws.
     */
    fun markIn(appClassLoader: ClassLoader): Boolean = try {
        val field = appClassLoader.loadClass(CLASS_NAME).getDeclaredField(FIELD_NAME)
        field.isAccessible = true
        field.setBoolean(null, true)
        true
    } catch (_: Throwable) {
        false
    }

    /** Sets or clears the flag of this copy. For tests. */
    internal fun setForTest(value: Boolean) {
        loaded = value
    }
}
