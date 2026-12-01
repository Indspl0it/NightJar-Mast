package dev.nightjar.mast.hook.entry

import dev.nightjar.mast.hook.core.DeviceInfo
import dev.nightjar.mast.hook.core.HookPlugin

/**
 * The scope facts that come from the device profiles. The build generates the asset
 * [ASSET_PATH] from the device profile files in `profiles` (the Xposed load runs before the app can send a
 * policy snapshot, so the hook cannot wait for the profile of the phone). It holds:
 *
 * - `oem_service_packages`: the packages of the OEM radio services, from the profile item `process`
 *   of a hook. [HookScope.OEM_SERVICE] loads in them.
 * - `hook_makers`: for each hook id, the makers whose profile sends parameters for that hook. A
 *   plug-in loads on a phone only when the maker or brand of the phone is in its list. A new brand
 *   of an OEM group needs only a profile file with its maker and the same hook items.
 *
 * Text that is missing or broken gives [EMPTY]: no OEM scope and no OEM plug-in. The module still
 * loads in the required scope and never throws.
 */
internal class HookScopeData private constructor(
    /** The packages of the OEM radio services, in profile order, without duplicates. */
    val oemServicePackages: List<String>,
    private val makersByHook: Map<String, Set<String>>,
) {
    /** The normalized makers whose profile arms [hookId]. */
    fun makersOf(hookId: String): Set<String> = makersByHook[hookId].orEmpty()

    /** True when the maker or the brand of [device] has a profile that sends parameters for [hookId]. */
    fun armsHook(hookId: String, device: DeviceInfo): Boolean {
        val makers = makersByHook[hookId] ?: return false
        return normalize(device.manufacturer) in makers || normalize(device.brand) in makers
    }

    companion object {
        /** The path of the generated asset inside the module APK. */
        const val ASSET_PATH: String = "assets/hook-scopes.json"

        /** The only format version that this code reads. */
        const val FORMAT: Int = 1

        /** The largest asset that is read. The generated file is far smaller. */
        const val MAX_BYTES: Int = 64 * 1024

        private const val MAX_PACKAGES = 8
        private const val MAX_HOOKS = 64
        private const val MAX_MAKERS = 16
        private const val MAX_MAKER_CHARS = 64
        private val PACKAGE = Regex("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+")

        /** No OEM scope and no OEM plug-in. */
        val EMPTY: HookScopeData = HookScopeData(emptyList(), emptyMap())

        @Volatile
        private var replacement: HookScopeData? = null

        private val loaded: HookScopeData by lazy { load(HookScopeData::class.java.classLoader) }

        /** The data of this process: read once from the module APK. */
        val current: HookScopeData get() = replacement ?: loaded

        /** Replaces the data for a test. Pass null to read the module APK again. */
        internal fun replaceForTest(data: HookScopeData?) {
            replacement = data
        }

        /** Maker and brand names compare in lower case without spaces. */
        fun normalize(name: String): String = name.trim().lowercase().replace(" ", "")

        /** Reads the asset from the module APK through [loader]. [EMPTY] when it is missing or broken. */
        fun load(loader: ClassLoader?): HookScopeData = try {
            val text = loader?.getResourceAsStream(ASSET_PATH)?.use { input ->
                val bytes = input.readNBytes(MAX_BYTES + 1)
                if (bytes.size > MAX_BYTES) null else String(bytes, Charsets.UTF_8)
            }
            if (text == null) EMPTY else parse(text)
        } catch (_: Exception) {
            EMPTY
        }

        /** The data in [text]. [EMPTY] when the text has another format or a wrong shape. */
        fun parse(text: String): HookScopeData {
            val root = ScopeJson.parse(text) as? Map<*, *> ?: return EMPTY
            if ((root["format"] as? Double)?.toInt() != FORMAT) return EMPTY
            val packages = (root["oem_service_packages"] as? List<*>).orEmpty()
                .filterIsInstance<String>()
                .filter { PACKAGE.matches(it) }
                .distinct()
                .take(MAX_PACKAGES)
            val makers = LinkedHashMap<String, Set<String>>()
            val byHook = root["hook_makers"] as? Map<*, *> ?: emptyMap<Any, Any>()
            for ((hookId, list) in byHook) {
                if (makers.size >= MAX_HOOKS) break
                if (hookId !is String || !HookPlugin.ID_PATTERN.matches(hookId)) continue
                val names = (list as? List<*>).orEmpty()
                    .filterIsInstance<String>()
                    .filter { it.length <= MAX_MAKER_CHARS }
                    .map { normalize(it) }
                    .filter { it.isNotEmpty() }
                    .toCollection(LinkedHashSet())
                    .take(MAX_MAKERS)
                    .toSet()
                if (names.isNotEmpty()) makers[hookId] = names
            }
            return HookScopeData(packages, makers)
        }
    }
}
