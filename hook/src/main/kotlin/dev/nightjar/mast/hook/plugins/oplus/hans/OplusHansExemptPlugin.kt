package dev.nightjar.mast.hook.plugins.oplus.hans

import dev.nightjar.mast.hook.core.DeviceInfo
import dev.nightjar.mast.hook.core.HookCall
import dev.nightjar.mast.hook.core.HookCallback
import dev.nightjar.mast.hook.core.HookPlugin
import dev.nightjar.mast.hook.core.HookSink
import dev.nightjar.mast.hook.core.NjHook
import dev.nightjar.mast.hook.entry.HookScope
import dev.nightjar.mast.hook.entry.HookScopeData
import dev.nightjar.mast.hook.payload.ipc.AndroidPackageIdentity
import dev.nightjar.mast.hook.payload.ipc.HookIpc
import dev.nightjar.mast.hook.payload.ipc.HostContext
import java.lang.reflect.Method
import java.lang.reflect.Modifier

/**
 * Keeps the OPLUS app freezer ("Hans") from freezing NightJar in the system server. OxygenOS and
 * ColorOS freeze background apps with the screen off; a foreground service and the Android Doze
 * exemption (battery use "Unrestricted", the deviceidle allow list) do not stop it, so the app reads
 * nothing from the bridge while the phone is locked. The row of the OEM battery app ("Allow
 * background activity", written at app start by the background exemption) keeps the freezer away
 * after a fresh write of the row, and then goes stale: on the reference phone a row that already
 * held the values did not stop a later freeze. This hook does not depend on that row.
 * The plug-in exempts only NightJar's own package: every callback first checks the
 * package name, or the app ID of the uid, against NightJar's own, and leaves every other app to the
 * stock code.
 *
 * Hook points (all in the system server, all optional):
 * - The importance check ([HansTargets.importanceMethods]): true for NightJar, so Hans treats the
 *   app as important and does not plan a freeze.
 * - The freeze entry points ([HansTargets.cgroupClass]): the signal freeze of a package and the
 *   cgroup freeze answer "not frozen" for NightJar, and the lock-screen fast freezer skips the uid
 *   of NightJar. These catch a freeze path that does not ask the importance check.
 * - The network cut that goes with a freeze ([HansTargets.netControlClass]): NightJar's uid is
 *   not added to the background firewall list.
 *
 * Every class and method is looked up by reflection, with all overloads of the expected shape. A
 * name that the system server lacks is reported as unresolved and changes nothing; the stock
 * freezer then runs for NightJar as before. No callback can throw into the system server: the
 * hook wrapper drops the staged change of a callback that throws.
 *
 * The plug-in changes no stored phone setting and needs no journal: it lasts as long as the hook
 * is loaded. The system server loads hooks at boot, so a new or changed hook takes effect after a
 * phone restart. It is armed on a phone whose device profile has items for [ID] ([HookScopeData]);
 * the kill switch of [ID] turns every callback off at once.
 */
@NjHook
class OplusHansExemptPlugin internal constructor(
    private val targets: HansTargets,
    private val ownPackage: String,
    /** NightJar's uid from the package manager of the system server, or null while it is not known. */
    private val lookUpUid: () -> Int?,
    private val armedFor: (DeviceInfo) -> Boolean,
) : HookPlugin {
    constructor() : this(
        targets = HansTargets.VERIFIED,
        ownPackage = HookIpc.APP_PACKAGE,
        lookUpUid = { AndroidPackageIdentity({ HostContext.find() }, { null }).appUid() },
        armedFor = { device -> HookScopeData.current.armsHook(ID, device) },
    )

    override val id: String = ID
    override val scope: HookScope = HookScope.SYSTEM

    private val own = OwnApp(ownPackage, lookUpUid)

    override fun matches(device: DeviceInfo, apiLevel: Int): Boolean = armedFor(device)

    override fun install(classLoader: ClassLoader, sink: HookSink) {
        val classes = ClassCache(classLoader, sink)
        val packageShape = Shape(first = targets.packageClass, returns = java.lang.Boolean.TYPE)
        hookAll(sink, classes, targets.importanceClass, targets.importanceMethods, packageShape, ImportantCallback(own))
        hookAll(sink, classes, targets.sceneClass, targets.sceneImportanceMethods, packageShape, ImportantCallback(own))
        hookAll(sink, classes, targets.cgroupClass, targets.packageFreezeMethods, packageShape, PackageFreezeCallback(own))
        hookAll(
            sink,
            classes,
            targets.cgroupClass,
            targets.uidFastFreezeMethods,
            Shape(first = Integer.TYPE.name, returns = Void.TYPE),
            UidSkipCallback(own),
        )
        hookAll(
            sink,
            classes,
            targets.cgroupClass,
            listOf(targets.uidCgroupFreezeMethod),
            Shape(first = Integer.TYPE.name, second = java.lang.Boolean.TYPE.name, returns = java.lang.Boolean.TYPE),
            UidCgroupFreezeCallback(own),
        )
        hookAll(
            sink,
            classes,
            targets.netControlClass,
            listOf(targets.firewallMethod),
            Shape(first = targets.pairClass, returns = Void.TYPE),
            FirewallCallback(own),
        )
    }

    /**
     * Hooks every method of [className] named in [names] that has [shape]. A missing class, or a
     * name with no method of that shape, is reported as unresolved and the rest go on. One of
     * several names that resolves is enough: renamed methods between builds share one list.
     */
    private fun hookAll(
        sink: HookSink,
        classes: ClassCache,
        className: String,
        names: List<String>,
        shape: Shape,
        callback: HookCallback,
    ) {
        val methods = classes.methodsOf(className) ?: return
        var hooked = 0
        for (name in names) {
            val matching = methods.filter { it.name == name && shape.matches(it) }
            if (matching.isEmpty()) continue
            for (method in matching) {
                if (sink.safeHook(method, callback)) hooked++
            }
        }
        if (hooked == 0) sink.markUnresolved("$className#${names.joinToString("|")}", "no method of the expected shape")
    }

    /** The declared methods of each class, looked up once; a missing class is reported once. */
    private class ClassCache(private val classLoader: ClassLoader, private val sink: HookSink) {
        private val methods = HashMap<String, List<Method>?>()

        fun methodsOf(className: String): List<Method>? {
            if (methods.containsKey(className)) return methods[className]
            val found = try {
                Class.forName(className, false, classLoader).declaredMethods.toList()
            } catch (e: Throwable) {
                sink.markUnresolved(className, "class not found or not readable (${e.javaClass.simpleName})")
                null
            }
            methods[className] = found
            return found
        }
    }

    /** The parameter and return types that a hooked method must have. */
    private class Shape(val first: String, val second: String? = null, val returns: Class<*>) {
        fun matches(method: Method): Boolean {
            if (Modifier.isAbstract(method.modifiers) || method.returnType != returns) return false
            val params = method.parameterTypes
            if (params.isEmpty() || params[0].name != first) return false
            return second == null || (params.size >= 2 && params[1].name == second)
        }
    }

    /** The importance check: true for NightJar's package, so it is not frozen. */
    private class ImportantCallback(private val own: OwnApp) : HookCallback {
        override fun before(call: HookCall) {
            if (call.argCount < 1 || !own.isOwnPackage(call.arg(0))) return
            call.replaceResult(true)
        }
    }

    /** The freeze of a package object: "not frozen" for NightJar, and the freeze does not run. */
    private class PackageFreezeCallback(private val own: OwnApp) : HookCallback {
        override fun before(call: HookCall) {
            if (call.argCount < 1 || !own.isOwnPackage(call.arg(0))) return
            call.replaceResult(false)
        }
    }

    /** The lock-screen fast freezer of one uid: skipped for NightJar's uid. */
    private class UidSkipCallback(private val own: OwnApp) : HookCallback {
        override fun before(call: HookCall) {
            if (call.argCount < 1) return
            val uid = call.arg(0) as? Int ?: return
            if (own.isOwnUid(uid)) call.replaceResult(null)
        }
    }

    /** The cgroup freeze of one uid: refused for NightJar's uid. A thaw runs unchanged. */
    private class UidCgroupFreezeCallback(private val own: OwnApp) : HookCallback {
        override fun before(call: HookCall) {
            if (call.argCount < 2) return
            val uid = call.arg(0) as? Int ?: return
            if (call.arg(1) != true) return
            if (own.isOwnUid(uid)) call.replaceResult(false)
        }
    }

    /**
     * The background firewall update of a freeze: the pair holds the uid and "may use the network".
     * Adding NightJar's uid to the firewall (false) is skipped; removing it runs unchanged.
     */
    private class FirewallCallback(private val own: OwnApp) : HookCallback {
        override fun before(call: HookCall) {
            if (call.argCount < 1) return
            val pair = call.arg(0) ?: return
            val uid = fieldOf(pair, "first") as? Int ?: return
            if (fieldOf(pair, "second") != false) return
            if (own.isOwnUid(uid)) call.replaceResult(null)
        }

        private fun fieldOf(target: Any, name: String): Any? = try {
            target.javaClass.getField(name).get(target)
        } catch (_: ReflectiveOperationException) {
            null
        }
    }

    internal companion object {
        const val ID: String = "oplus_hans_exempt"
    }
}

/**
 * NightJar's own package and app ID as the system server knows them. The app ID (the uid without
 * the user part) is learned from a Hans package object whose name is NightJar's, or else looked up
 * once in the package manager. Nothing else is ever matched.
 */
internal class OwnApp(private val ownPackage: String, private val lookUpUid: () -> Int?) {
    @Volatile
    private var appId: Int = UNKNOWN

    /** True when [hansPackage] is NightJar's package. Learns NightJar's app ID from it. */
    fun isOwnPackage(hansPackage: Any?): Boolean {
        val target = hansPackage ?: return false
        if (call(target, PKG_NAME_GETTER) != ownPackage) return false
        (call(target, UID_GETTER) as? Int)?.let { uid -> if (uid >= 0) appId = appIdOf(uid) }
        return true
    }

    /** True when [uid] (in any user) is NightJar's. False while NightJar's uid is not known. */
    fun isOwnUid(uid: Int): Boolean {
        if (uid < FIRST_APP_ID) return false
        val known = appId.takeIf { it != UNKNOWN } ?: lookUp() ?: return false
        return appIdOf(uid) == known
    }

    private fun lookUp(): Int? {
        val uid = try {
            lookUpUid()
        } catch (_: Throwable) {
            null
        } ?: return null
        if (uid < FIRST_APP_ID) return null
        return appIdOf(uid).also { appId = it }
    }

    private fun call(target: Any, name: String): Any? = try {
        target.javaClass.getMethod(name).invoke(target)
    } catch (_: ReflectiveOperationException) {
        null
    } catch (_: RuntimeException) {
        null
    }

    private companion object {
        const val UNKNOWN = -1

        /** `Process.FIRST_APPLICATION_UID`: system uids are never NightJar's. */
        const val FIRST_APP_ID = 10_000

        /** `UserHandle.PER_USER_RANGE`. */
        const val PER_USER_RANGE = 100_000

        const val PKG_NAME_GETTER = "getPkgName"
        const val UID_GETTER = "getUid"

        fun appIdOf(uid: Int): Int = uid % PER_USER_RANGE
    }
}

/**
 * The names of the OPLUS freezer classes and methods. They change between OEM builds, so each
 * method list holds every known name; the plug-in hooks the ones this system server has.
 */
internal data class HansTargets(
    val packageClass: String,
    val importanceClass: String,
    val importanceMethods: List<String>,
    val sceneClass: String,
    val sceneImportanceMethods: List<String>,
    val cgroupClass: String,
    val packageFreezeMethods: List<String>,
    val uidFastFreezeMethods: List<String>,
    val uidCgroupFreezeMethod: String,
    val netControlClass: String,
    val firewallMethod: String,
    val pairClass: String,
) {
    companion object {
        /**
         * Read from `oplus-services.jar` of the OnePlus 13 (CPH2649), OxygenOS 16.0.10.501
         * (Android 16): `isImportantPkg(OplusHansPackage, int[, boolean[, String]])`,
         * `isImportantForSceneCombo(OplusHansPackage, boolean[, String])`,
         * `hansFreezeLocked(OplusHansPackage, String)`, `freezeByCgroupV2(OplusHansPackage)`,
         * `FastFreezeEnter(int)`, `freezePackageCgroup(int, boolean)` and
         * `hansUpdateFirewallList(Pair, int, int)`. `fastFreezeEnter(int, String)` is the name on
         * ColorOS 17 builds (public notes); it is unverified here.
         */
        val VERIFIED: HansTargets = HansTargets(
            packageClass = "com.android.server.hans.OplusHansPackage",
            importanceClass = "com.android.server.hans.OplusHansImportance",
            importanceMethods = listOf("isImportantPkg"),
            sceneClass = "com.android.server.hans.scene.HansSceneManager",
            sceneImportanceMethods = listOf("isImportantForSceneCombo"),
            cgroupClass = "com.android.server.hans.freeze.HansCGroup",
            packageFreezeMethods = listOf("hansFreezeLocked", "freezeByCgroupV2"),
            uidFastFreezeMethods = listOf("FastFreezeEnter", "fastFreezeEnter"),
            uidCgroupFreezeMethod = "freezePackageCgroup",
            netControlClass = "com.android.server.nwpower.OAppNetControlService",
            firewallMethod = "hansUpdateFirewallList",
            pairClass = "android.util.Pair",
        )
    }
}
