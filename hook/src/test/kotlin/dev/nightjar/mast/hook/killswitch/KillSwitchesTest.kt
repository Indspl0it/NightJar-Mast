package dev.nightjar.mast.hook.killswitch

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.hook.core.HookSwitches
import org.junit.Test

class KillSwitchesTest {

    private val switches = HookSwitches()
    private val merger = KillSwitchMerger(switches)
    private val props = HashMap<String, String?>()
    private val watcher = KillSwitchPropertyWatcher(merger, readProperty = { name -> if (name in props) props[name] else "" })

    @Test
    fun disabledOneSwitchesEveryHookOff() {
        props[KillSwitchProperties.DISABLED] = "1"

        watcher.poll()

        assertThat(switches.isOff("oplus_keylog")).isTrue()
        assertThat(switches.isOff("any_hook")).isTrue()
    }

    @Test
    fun anIdInTheOffListSwitchesOnlyThatHookOff() {
        props[KillSwitchProperties.OFF] = "oplus_keylog, ims_gate"

        watcher.poll()

        assertThat(switches.isOff("oplus_keylog")).isTrue()
        assertThat(switches.isOff("ims_gate")).isTrue()
        assertThat(switches.isOff("other_hook")).isFalse()
    }

    @Test
    fun aPerHookPropertySwitchesOnlyThatHookOff() {
        val known = listOf("oplus_keylog", "ims_gate")
        val perHook = KillSwitchPropertyWatcher(merger, { name -> if (name in props) props[name] else "" }, { known })
        props[KillSwitchProperties.propertyOf("oplus_keylog")] = "1"
        props[KillSwitchProperties.propertyOf("ims_gate")] = "0"

        perHook.poll()

        assertThat(switches.isOff("oplus_keylog")).isTrue()
        assertThat(switches.isOff("ims_gate")).isFalse()

        props[KillSwitchProperties.propertyOf("oplus_keylog")] = ""
        perHook.poll()
        assertThat(switches.isOff("oplus_keylog")).isFalse()
    }

    @Test
    fun aHookThatLoadsLaterReadsItsOwnPropertyBeforeItInstalls() {
        props[KillSwitchProperties.propertyOf("late_hook")] = "1"
        props[KillSwitchProperties.propertyOf("other_hook")] = "1"
        val known = mutableListOf<String>()
        val perHook = KillSwitchPropertyWatcher(merger, { name -> if (name in props) props[name] else "" }, { known })
        perHook.poll()

        perHook.checkHook("late_hook")
        perHook.checkHook("other_hook")
        perHook.checkHook("quiet_hook")

        assertThat(switches.isOff("late_hook")).isTrue()
        assertThat(switches.isOff("other_hook")).isTrue()
        assertThat(switches.isOff("quiet_hook")).isFalse()
    }

    @Test
    fun aFailedPerHookReadKeepsTheLastValues() {
        val known = listOf("oplus_keylog")
        val perHook = KillSwitchPropertyWatcher(merger, { name -> if (name in props) props[name] else "" }, { known })
        props[KillSwitchProperties.propertyOf("oplus_keylog")] = "1"
        perHook.poll()

        props[KillSwitchProperties.propertyOf("oplus_keylog")] = null
        perHook.poll()

        assertThat(switches.isOff("oplus_keylog")).isTrue()
    }

    @Test
    fun aPropertyChangeActsAtTheNextPoll() {
        watcher.poll()
        assertThat(switches.isOff("oplus_keylog")).isFalse()

        props[KillSwitchProperties.OFF] = "oplus_keylog"
        watcher.poll()
        assertThat(switches.isOff("oplus_keylog")).isTrue()

        props[KillSwitchProperties.OFF] = ""
        watcher.poll()
        assertThat(switches.isOff("oplus_keylog")).isFalse()
    }

    @Test
    fun aFailedReadKeepsTheLastValues() {
        props[KillSwitchProperties.DISABLED] = "1"
        watcher.poll()

        props[KillSwitchProperties.DISABLED] = null
        val inForce = watcher.poll()

        assertThat(inForce.allOff).isTrue()
        assertThat(switches.isOff("oplus_keylog")).isTrue()
    }

    @Test
    fun aReaderThatThrowsChangesNothing() {
        val throwing = KillSwitchPropertyWatcher(merger, readProperty = { throw IllegalStateException("no SystemProperties") })

        assertThat(throwing.poll()).isEqualTo(KillSwitchSet.NONE)
        assertThat(switches.isOff("oplus_keylog")).isFalse()
    }

    @Test
    fun anAppPushActsAtOnce() {
        merger.onApp(false, listOf("oplus_keylog"))
        assertThat(switches.isOff("oplus_keylog")).isTrue()

        merger.onApp(true, emptyList())
        assertThat(switches.isOff("ims_gate")).isTrue()

        merger.onApp(false, emptyList())
        assertThat(switches.isOff("oplus_keylog")).isFalse()
        assertThat(switches.isOff("ims_gate")).isFalse()
    }

    @Test
    fun anAppPushNeverTurnsOnAHookThatAPropertyTurnedOff() {
        props[KillSwitchProperties.OFF] = "oplus_keylog"
        props[KillSwitchProperties.DISABLED] = "0"
        watcher.poll()

        merger.onApp(false, emptyList())
        assertThat(switches.isOff("oplus_keylog")).isTrue()

        merger.onApp(false, listOf("ims_gate"))
        props[KillSwitchProperties.OFF] = ""
        watcher.poll()
        // The property part ended, the app part stays.
        assertThat(switches.isOff("oplus_keylog")).isFalse()
        assertThat(switches.isOff("ims_gate")).isTrue()
    }

    @Test
    fun propertyValuesAreParsedStrictly() {
        assertThat(KillSwitchProperties.parse("1", "")).isEqualTo(KillSwitchSet(true, emptySet()))
        assertThat(KillSwitchProperties.parse(" TRUE ", null).allOff).isTrue()
        assertThat(KillSwitchProperties.parse("0", null).allOff).isFalse()
        assertThat(KillSwitchProperties.parse("yes", null).allOff).isFalse()
        assertThat(KillSwitchProperties.parse(null, null)).isEqualTo(KillSwitchSet.NONE)
        assertThat(KillSwitchProperties.parse("", "a_hook;b_hook c_hook\tbad-id,,9bad,a_hook").offIds)
            .containsExactly("a_hook", "b_hook", "c_hook")
    }

    @Test
    fun theIdListIsBounded() {
        val many = (1..1_000).joinToString(",") { "hook_$it" }

        assertThat(KillSwitchProperties.parse(null, many).offIds.size).isAtMost(KillSwitchSet.MAX_IDS)
        assertThat(KillSwitchSet.idsOf(listOf(null, " ", "ok_id")).toList()).containsExactly("ok_id")
    }

    @Test
    fun theJoinedSetIsTheUnionOfBothSources() {
        props[KillSwitchProperties.OFF] = "a_hook"
        watcher.poll()
        merger.onApp(false, listOf("b_hook", "a_hook"))

        assertThat(merger.current()).isEqualTo(KillSwitchSet(false, setOf("a_hook", "b_hook")))
    }
}
