package dev.nightjar.mast.enforcement.readmodel

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.read.ChangeSource
import org.junit.Test

class ChangeAttributionTest {
    private fun of(text: String) = ChangeAttribution.of(text)

    @Test
    fun `the user triggers read as you`() {
        listOf("user", "restore_all", "research").forEach {
            assertThat(of(it)).isEqualTo(ChangeAttribution(ChangeSource.YOU))
        }
    }

    @Test
    fun `a level names its level`() {
        assertThat(of("level")).isEqualTo(ChangeAttribution(ChangeSource.LEVEL))
        assertThat(of("level:Prevent")).isEqualTo(ChangeAttribution(ChangeSource.LEVEL, "Prevent"))
    }

    @Test
    fun `a rule, a place and a schedule name themselves`() {
        assertThat(of("rule:Night mode")).isEqualTo(ChangeAttribution(ChangeSource.RULE, "Night mode"))
        assertThat(of("place:Office")).isEqualTo(ChangeAttribution(ChangeSource.RULE, "Office"))
        assertThat(of("schedule")).isEqualTo(ChangeAttribution(ChangeSource.RULE))
        assertThat(of("schedule:Weekdays")).isEqualTo(ChangeAttribution(ChangeSource.RULE, "Weekdays"))
        assertThat(of("wifi_calling")).isEqualTo(ChangeAttribution(ChangeSource.RULE))
    }

    @Test
    fun `an incident and an attack overlay read as attack`() {
        assertThat(of("incident").source).isEqualTo(ChangeSource.ATTACK)
        assertThat(of("incident:12").source).isEqualTo(ChangeSource.ATTACK)
        assertThat(of("attack").source).isEqualTo(ChangeSource.ATTACK)
        assertThat(of("overlay:attack-1").source).isEqualTo(ChangeSource.ATTACK)
    }

    @Test
    fun `an overlay of another trigger reads as a rule`() {
        assertThat(of("overlay:place-7").source).isEqualTo(ChangeSource.RULE)
        assertThat(of("overlay").source).isEqualTo(ChangeSource.RULE)
    }

    @Test
    fun `the policy engine reads as a rule only when a policy trigger started or ended`() {
        assertThat(of("reconcile:trigger").source).isEqualTo(ChangeSource.RULE)
        assertThat(of("reconcile:boot+trigger").source).isEqualTo(ChangeSource.RULE)
        assertThat(of("reconcile:boot").source).isEqualTo(ChangeSource.LEVEL)
        assertThat(of("reconcile:manual").source).isEqualTo(ChangeSource.LEVEL)
    }

    @Test
    fun `the exact source of the policy engine gives the exact source`() {
        assertThat(of("source:preset")).isEqualTo(ChangeAttribution(ChangeSource.LEVEL))
        assertThat(of("source:lockdown")).isEqualTo(ChangeAttribution(ChangeSource.LEVEL))
        assertThat(of("source:safety")).isEqualTo(ChangeAttribution(ChangeSource.LEVEL))
        assertThat(of("source:override")).isEqualTo(ChangeAttribution(ChangeSource.YOU))
        assertThat(of("source:overlay:place")).isEqualTo(ChangeAttribution(ChangeSource.RULE, "place"))
        assertThat(of("source:overlay:schedule")).isEqualTo(ChangeAttribution(ChangeSource.RULE, "schedule"))
        assertThat(of("source:overlay:incident:12:block_2g:all")).isEqualTo(ChangeAttribution(ChangeSource.ATTACK))
        assertThat(of("source:overlay:")).isEqualTo(ChangeAttribution(ChangeSource.RULE))
        assertThat(of("source:")).isEqualTo(ChangeAttribution(ChangeSource.LEVEL))
        assertThat(of("source")).isEqualTo(ChangeAttribution(ChangeSource.LEVEL))
    }

    @Test
    fun `a code is never a detail`() {
        assertThat(of("reconcile:trigger").detail).isNull()
        assertThat(of("voice_guard").detail).isNull()
    }

    @Test
    fun `unknown and blank text reads as the level`() {
        assertThat(of("")).isEqualTo(ChangeAttribution(ChangeSource.LEVEL))
        assertThat(of("   ")).isEqualTo(ChangeAttribution(ChangeSource.LEVEL))
        assertThat(of("legacy_voice_memory")).isEqualTo(ChangeAttribution(ChangeSource.LEVEL))
        assertThat(of(":")).isEqualTo(ChangeAttribution(ChangeSource.LEVEL))
    }

    @Test
    fun `a blank name is no detail and control characters are dropped`() {
        assertThat(of("rule:   ").detail).isNull()
        assertThat(of("rule:Of\u0007fice\n").detail).isEqualTo("Office")
    }

    @Test
    fun `a long name is cut and never splits a surrogate pair`() {
        val long = "a".repeat(59) + "😀" + "tail"

        val detail = of("place:$long").detail

        assertThat(detail).isEqualTo("a".repeat(59))
        assertThat(of("place:" + "b".repeat(200)).detail).hasLength(ChangeAttribution.MAX_DETAIL)
    }

    @Test
    fun `the head is not case sensitive`() {
        assertThat(of("USER").source).isEqualTo(ChangeSource.YOU)
        assertThat(of("Rule:Home").detail).isEqualTo("Home")
    }
}
