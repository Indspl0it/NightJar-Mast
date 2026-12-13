package dev.nightjar.mast.hook.plugins.oplus.hans

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.hook.core.Harness
import dev.nightjar.mast.hook.core.HookReport
import org.junit.Test
import java.lang.reflect.Method
import java.util.concurrent.CopyOnWriteArrayList

/** Stands in for the freezer's package object: the same getters as the OEM class. */
class FakeHansPackage(private val name: String, private val uid: Int) {
    fun getPkgName(): String = name

    fun getUid(): Int = uid
}

/** A package object whose getters throw. */
class BrokenHansPackage {
    fun getPkgName(): String = throw StackOverflowError("broken")

    fun getUid(): Int = throw IllegalStateException("broken")
}

/** Stands in for the importance check, with the three overloads of the OEM class. */
class FakeHansImportance {
    fun isImportantPkg(pkg: FakeHansPackage, flags: Int): Boolean = false

    fun isImportantPkg(pkg: FakeHansPackage, flags: Int, checkedTask: Boolean): Boolean = false

    fun isImportantPkg(pkg: FakeHansPackage, flags: Int, checkedTask: Boolean, reason: String): Boolean = false
}

/** Stands in for the freezer's cgroup class. Each call records what the stock code froze. */
@Suppress("FunctionNaming", "UNUSED_PARAMETER")
class FakeHansCGroup {
    val frozen = CopyOnWriteArrayList<String>()

    fun hansFreezeLocked(pkg: FakeHansPackage, from: String): Boolean {
        frozen += "package:${pkg.getPkgName()}"
        return true
    }

    /** The pid overload (a compiler process freeze); it has no package and is never hooked. */
    fun hansFreezeLocked(pid: Int, processName: String, from: String): Boolean = true

    // The fake keeps the OEM method name: the plug-in finds it by that name.
    @Suppress("ktlint:standard:function-naming")
    fun FastFreezeEnter(uid: Int) {
        frozen += "fast:$uid"
    }

    fun freezePackageCgroup(uid: Int, freeze: Boolean): Boolean {
        frozen += "cgroup:$uid:$freeze"
        return true
    }
}

/** The shape of `android.util.Pair`: public fields `first` and `second`. */
class FakePair(@JvmField val first: Any?, @JvmField val second: Any?)

/** Stands in for the network control service. */
@Suppress("UNUSED_PARAMETER")
class FakeNetControl {
    val firewalled = CopyOnWriteArrayList<Int>()

    fun hansUpdateFirewallList(pair: FakePair, a: Int, b: Int) {
        if (pair.second == false) firewalled += pair.first as Int
    }
}

class OplusHansExemptPluginTest {
    private val h = Harness()
    private val importance = FakeHansImportance()
    private val cgroup = FakeHansCGroup()
    private val net = FakeNetControl()
    private val ours = FakeHansPackage(OWN, OWN_UID)
    private val other = FakeHansPackage("com.example.other", OTHER_UID)

    private var lookUps = 0

    private fun targets(scene: String = "com.example.NoSuchSceneManager") = HansTargets(
        packageClass = FakeHansPackage::class.java.name,
        importanceClass = FakeHansImportance::class.java.name,
        importanceMethods = listOf("isImportantPkg"),
        sceneClass = scene,
        sceneImportanceMethods = listOf("isImportantForSceneCombo"),
        cgroupClass = FakeHansCGroup::class.java.name,
        packageFreezeMethods = listOf("hansFreezeLocked", "freezeByCgroupV2"),
        uidFastFreezeMethods = listOf("FastFreezeEnter", "fastFreezeEnter"),
        uidCgroupFreezeMethod = "freezePackageCgroup",
        netControlClass = FakeNetControl::class.java.name,
        firewallMethod = "hansUpdateFirewallList",
        pairClass = FakePair::class.java.name,
    )

    private fun start(lookUp: () -> Int? = { lookUps++; null }, targets: HansTargets = targets()) {
        h.start(OplusHansExemptPlugin(targets, OWN, lookUp, armedFor = { true }), packageName = "android")
    }

    private fun method(type: Class<*>, name: String, vararg params: Class<*>): Method = type.getDeclaredMethod(name, *params)

    private fun important(pkg: FakeHansPackage): Any? {
        val m = method(FakeHansImportance::class.java, "isImportantPkg", FakeHansPackage::class.java, Int::class.javaPrimitiveType!!)
        return h.backend.invoke(m, importance, arrayOf(pkg, 0)) { a -> importance.isImportantPkg(a[0] as FakeHansPackage, a[1] as Int) }
    }

    private fun freeze(pkg: Any): Any? {
        val m = method(FakeHansCGroup::class.java, "hansFreezeLocked", FakeHansPackage::class.java, String::class.java)
        return h.backend.invoke(m, cgroup, arrayOf(pkg, "test")) { a -> cgroup.hansFreezeLocked(a[0] as FakeHansPackage, a[1] as String) }
    }

    private fun fastFreeze(uid: Int) {
        val m = method(FakeHansCGroup::class.java, "FastFreezeEnter", Int::class.javaPrimitiveType!!)
        h.backend.invoke(m, cgroup, arrayOf(uid)) { a -> cgroup.FastFreezeEnter(a[0] as Int) }
    }

    private fun cgroupFreeze(uid: Int, freeze: Boolean): Any? {
        val m = method(FakeHansCGroup::class.java, "freezePackageCgroup", Int::class.javaPrimitiveType!!, Boolean::class.javaPrimitiveType!!)
        return h.backend.invoke(m, cgroup, arrayOf(uid, freeze)) { a -> cgroup.freezePackageCgroup(a[0] as Int, a[1] as Boolean) }
    }

    private fun firewall(uid: Int, allowed: Boolean) {
        val m = method(FakeNetControl::class.java, "hansUpdateFirewallList", FakePair::class.java, Int::class.javaPrimitiveType!!, Int::class.javaPrimitiveType!!)
        h.backend.invoke(m, net, arrayOf(FakePair(uid, allowed), 0, 0)) { a ->
            net.hansUpdateFirewallList(a[0] as FakePair, a[1] as Int, a[2] as Int)
        }
    }

    @Test
    fun hooksEveryOverloadOfTheExpectedShapeAndReportsTheMissingOnes() {
        start()

        val names = h.backend.installed.map { (it.first as Method).let { m -> "${m.name}/${m.parameterCount}" } }
        assertThat(names).containsExactly(
            "isImportantPkg/2",
            "isImportantPkg/3",
            "isImportantPkg/4",
            "hansFreezeLocked/2",
            "FastFreezeEnter/1",
            "freezePackageCgroup/2",
            "hansUpdateFirewallList/3",
        )
        // The scene class is absent here: unresolved, and the rest is hooked.
        assertThat(h.reporter.of<HookReport.Unresolved>().map { it.target }).containsExactly("com.example.NoSuchSceneManager")
    }

    @Test
    fun nightJarIsImportantAndNotFrozenWhileAnotherAppIsUntouched() {
        start()

        assertThat(important(ours)).isEqualTo(true)
        assertThat(important(other)).isEqualTo(false)
        assertThat(freeze(ours)).isEqualTo(false)
        assertThat(freeze(other)).isEqualTo(true)
        assertThat(cgroup.frozen).containsExactly("package:com.example.other")
    }

    @Test
    fun theUidPathsSkipOnlyNightJarsUidInEveryUserAfterTheUidIsLearned() {
        start()
        // Before any package object of NightJar is seen and with no package manager answer, nothing is skipped.
        fastFreeze(OWN_UID)
        assertThat(cgroup.frozen).containsExactly("fast:$OWN_UID")
        cgroup.frozen.clear()

        important(ours)
        fastFreeze(OWN_UID)
        fastFreeze(OWN_UID + 10 * 100_000)
        fastFreeze(OTHER_UID)
        assertThat(cgroupFreeze(OWN_UID, true)).isEqualTo(false)
        assertThat(cgroupFreeze(OWN_UID, false)).isEqualTo(true)
        assertThat(cgroupFreeze(OTHER_UID, true)).isEqualTo(true)
        firewall(OWN_UID, allowed = false)
        firewall(OTHER_UID, allowed = false)

        assertThat(cgroup.frozen).containsExactly("fast:$OTHER_UID", "cgroup:$OWN_UID:false", "cgroup:$OTHER_UID:true").inOrder()
        assertThat(net.firewalled).containsExactly(OTHER_UID)
    }

    @Test
    fun thePackageManagerGivesTheUidWhenNoPackageObjectWasSeen() {
        start(lookUp = { OWN_UID })

        fastFreeze(OWN_UID)
        fastFreeze(OTHER_UID)

        assertThat(cgroup.frozen).containsExactly("fast:$OTHER_UID")
    }

    @Test
    fun aSystemUidIsNeverMatched() {
        start(lookUp = { 1000 })

        fastFreeze(1000)

        assertThat(cgroup.frozen).containsExactly("fast:1000")
    }

    @Test
    fun failuresInTheHookBodyNeverReachTheSystemServer() {
        start(lookUp = { throw IllegalStateException("package manager down") })

        // A package object whose getters throw counts as another app; the stock code runs.
        val broken = method(FakeHansCGroup::class.java, "hansFreezeLocked", FakeHansPackage::class.java, String::class.java)
        val result = h.backend.invoke(broken, cgroup, arrayOf(BrokenHansPackage(), "test")) { true }
        assertThat(result).isEqualTo(true)
        fastFreeze(OWN_UID)
        assertThat(cgroup.frozen).containsExactly("fast:$OWN_UID")
    }

    @Test
    fun aMissingClassMarksItUnresolvedAndHooksNothingElseThere() {
        val missing = targets().copy(importanceClass = "com.example.NoSuchImportance", cgroupClass = "com.example.NoSuchCGroup")
        start(targets = missing)

        assertThat(h.reporter.of<HookReport.Unresolved>().map { it.target })
            .containsAtLeast("com.example.NoSuchImportance", "com.example.NoSuchCGroup")
        assertThat(h.backend.installed.map { (it.first as Method).name }).containsExactly("hansUpdateFirewallList")
    }

    @Test
    fun theKillSwitchTurnsTheExemptionOff() {
        start()
        h.runtime.switches.setOffIds(listOf(OplusHansExemptPlugin.ID))

        assertThat(important(ours)).isEqualTo(false)
        assertThat(freeze(ours)).isEqualTo(true)
    }

    @Test
    fun anotherProcessGetsNoHook() {
        val plugin = OplusHansExemptPlugin(targets(), OWN, { null }, armedFor = { true })
        Harness().also { it.start(plugin) }.let { assertThat(it.backend.installed).isEmpty() }
    }

    private companion object {
        const val OWN = "dev.nightjar.mast"
        const val OWN_UID = 10_170
        const val OTHER_UID = 10_299
    }
}
