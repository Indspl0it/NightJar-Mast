package dev.nightjar.mast.hook.entry

/**
 * Starts plug-ins through the generated plug-in index. The index class does not exist at compile
 * time: the annotation processor generates it, so this launcher finds it by name with reflection.
 *
 * Index contract: a class named [INDEX_CLASS] with a no-argument constructor and a public method
 * `start(String, ClassLoader)`. The arguments are the scoped package name and its class loader.
 * The index applies the device, API level and process checks itself.
 *
 * A missing index is not an error: the launcher logs once and returns.
 */
class IndexLauncher(
    private val log: (String) -> Unit,
    private val indexClassName: String = INDEX_CLASS,
    private val loader: ClassLoader = IndexLauncher::class.java.classLoader ?: ClassLoader.getSystemClassLoader(),
) : ScopedProcessLauncher {

    override fun launch(scope: HookScope, packageName: String, classLoader: ClassLoader) {
        val indexClass = try {
            Class.forName(indexClassName, true, loader)
        } catch (_: ClassNotFoundException) {
            log("NightJar Mast: no plug-ins in $packageName")
            return
        }
        val index = indexClass.getDeclaredConstructor().newInstance()
        indexClass.getMethod("start", String::class.java, ClassLoader::class.java)
            .invoke(index, packageName, classLoader)
    }

    companion object {
        /** Fixed name of the generated index. The plug-in API module generates a class with this name. */
        const val INDEX_CLASS: String = "dev.nightjar.mast.hook.core.GeneratedHookIndex"
    }
}
