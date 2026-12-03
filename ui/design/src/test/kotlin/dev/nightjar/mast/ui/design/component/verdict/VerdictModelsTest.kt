package dev.nightjar.mast.ui.design.component.verdict

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.ui.design.R
import dev.nightjar.mast.ui.design.glyph.HeroKind
import dev.nightjar.mast.ui.design.glyph.VerdictKind
import org.junit.Test

/** Pure rules of the verdict components: the hero state, check glyphs, clamps and labels. */
class VerdictModelsTest {

    private val seen = listOf(CheckStatus.Clear, CheckStatus.Clear)
    private val oneNotSeen = listOf(CheckStatus.Clear, CheckStatus.NotSeen)
    private val checkLists = listOf(seen, oneNotSeen, emptyList())

    @Test
    fun aVerdictThatNeedsAttentionWinsInEveryMonitoringState() {
        Monitoring.entries.forEach { monitoring ->
            checkLists.forEach { checks ->
                assertThat(heroStateOf(VerdictLevel.LikelyAttack, monitoring, checks)).isEqualTo(HeroState.LikelyAttack)
                assertThat(heroStateOf(VerdictLevel.WorthALook, monitoring, checks)).isEqualTo(HeroState.WorthALook)
            }
        }
    }

    @Test
    fun theStrongestFlaggedCheckRaisesAWeakerVerdict() {
        val attackCheck = listOf(CheckStatus.Clear, CheckStatus.Flagged(VerdictLevel.LikelyAttack))
        assertThat(heroStateOf(null, Monitoring.Live, attackCheck)).isEqualTo(HeroState.LikelyAttack)
        assertThat(heroStateOf(VerdictLevel.WorthALook, Monitoring.Live, attackCheck)).isEqualTo(HeroState.LikelyAttack)
        val lookCheck = listOf(CheckStatus.Flagged(VerdictLevel.WorthALook))
        assertThat(heroStateOf(VerdictLevel.Info, Monitoring.Degraded, lookCheck)).isEqualTo(HeroState.WorthALook)
        assertThat(heroStateOf(VerdictLevel.LikelyAttack, Monitoring.Live, lookCheck)).isEqualTo(HeroState.LikelyAttack)
    }

    @Test
    fun noVerdictIsAllClearWhenMonitoringIsLive() {
        assertThat(heroStateOf(null, Monitoring.Live, seen)).isEqualTo(HeroState.AllClear)
        assertThat(heroStateOf(VerdictLevel.Info, Monitoring.Live, seen)).isEqualTo(HeroState.AllClear)
        assertThat(heroStateOf(null, Monitoring.Live, listOf(CheckStatus.Flagged(VerdictLevel.Info))))
            .isEqualTo(HeroState.AllClear)
    }

    @Test
    fun noCheckResultsOrANotSeenCheckDoesNotBlockTheAllClearWhileMonitoringIsLive() {
        listOf(null, VerdictLevel.Info).forEach { verdict ->
            // Data that this phone does not show is a limit, not a fault.
            assertThat(heroStateOf(verdict, Monitoring.Live, emptyList())).isEqualTo(HeroState.AllClear)
            assertThat(heroStateOf(verdict, Monitoring.Live, oneNotSeen)).isEqualTo(HeroState.AllClear)
            // A monitor that is not live is still never clear, whatever the checks say.
            assertThat(heroStateOf(verdict, Monitoring.Starting, emptyList())).isEqualTo(HeroState.Starting)
            assertThat(heroStateOf(verdict, Monitoring.Degraded, oneNotSeen)).isEqualTo(HeroState.Partial)
        }
        // A real finding beats the calm state.
        assertThat(heroStateOf(VerdictLevel.WorthALook, Monitoring.Live, oneNotSeen)).isEqualTo(HeroState.WorthALook)
    }

    @Test
    fun noVerdictWhileMonitoringIsNotLiveNeverReadsSafe() {
        listOf(null, VerdictLevel.Info).forEach { verdict ->
            checkLists.forEach { checks ->
                assertThat(heroStateOf(verdict, Monitoring.Starting, checks)).isEqualTo(HeroState.Starting)
                assertThat(heroStateOf(verdict, Monitoring.Degraded, checks)).isEqualTo(HeroState.Partial)
            }
        }
    }

    @Test
    fun anUnknownVerdictCodeNeverReadsSafe() {
        listOf(-1, 3, Int.MAX_VALUE, Int.MIN_VALUE).forEach { code ->
            Monitoring.entries.forEach { monitoring ->
                checkLists.forEach { checks ->
                    val state = heroStateOfCode(code, monitoring, checks)
                    assertThat(state).isEqualTo(HeroState.UnknownVerdict)
                    assertThat(state.readsSafe).isFalse()
                    assertThat(state.heroKind()).isEqualTo(HeroKind.Health)
                }
            }
        }
    }

    @Test
    fun aKnownOrNullVerdictCodeFollowsTheSameRules() {
        assertThat(heroStateOfCode(null, Monitoring.Live, seen)).isEqualTo(HeroState.AllClear)
        assertThat(heroStateOfCode(0, Monitoring.Live, seen)).isEqualTo(HeroState.AllClear)
        assertThat(heroStateOfCode(1, Monitoring.Live, seen)).isEqualTo(HeroState.WorthALook)
        assertThat(heroStateOfCode(2, Monitoring.Degraded, emptyList())).isEqualTo(HeroState.LikelyAttack)
        assertThat(heroStateOfCode(null, Monitoring.Degraded, seen)).isEqualTo(HeroState.Partial)
    }

    @Test
    fun onlyAllClearReadsSafeAndOnlyItUsesTheOkShape() {
        HeroState.entries.forEach { state ->
            assertThat(state.readsSafe).isEqualTo(state == HeroState.AllClear)
            assertThat(state.heroKind() == HeroKind.Ok).isEqualTo(state == HeroState.AllClear)
        }
        assertThat(HeroState.Starting.heroKind()).isEqualTo(HeroKind.Health)
        assertThat(HeroState.Partial.heroKind()).isEqualTo(HeroKind.Health)
        assertThat(HeroState.UnknownVerdict.heroKind()).isEqualTo(HeroKind.Health)
        assertThat(HeroState.WorthALook.heroKind()).isEqualTo(HeroKind.Warn)
        assertThat(HeroState.LikelyAttack.heroKind()).isEqualTo(HeroKind.Bad)
    }

    @Test
    fun verdictLevelUsesTheStoredCodesOfTheCoreVerdict() {
        assertThat(VerdictLevel.fromCode(0)).isEqualTo(VerdictLevel.Info)
        assertThat(VerdictLevel.fromCode(1)).isEqualTo(VerdictLevel.WorthALook)
        assertThat(VerdictLevel.fromCode(2)).isEqualTo(VerdictLevel.LikelyAttack)
        assertThat(VerdictLevel.fromCode(-1)).isNull()
        assertThat(VerdictLevel.fromCode(3)).isNull()
        assertThat(VerdictLevel.fromCode(Int.MAX_VALUE)).isNull()
    }

    @Test
    fun checkGlyphsFollowTheStateAndNotSeenIsNeutralAndNeverOk() {
        assertThat(CheckStatus.Clear.glyphKind()).isEqualTo(VerdictKind.Ok)
        assertThat(CheckStatus.Flagged(VerdictLevel.LikelyAttack).glyphKind()).isEqualTo(VerdictKind.Bad)
        assertThat(CheckStatus.Flagged(VerdictLevel.WorthALook).glyphKind()).isEqualTo(VerdictKind.Warn)
        assertThat(CheckStatus.Flagged(VerdictLevel.Info).glyphKind()).isEqualTo(VerdictKind.Info)
        assertThat(CheckStatus.NotSeen.glyphKind()).isEqualTo(VerdictKind.Info)
    }

    @Test
    fun encryptionMapsTheNullableFlag() {
        assertThat(encryptionOf(true)).isEqualTo(Encryption.Encrypted)
        assertThat(encryptionOf(false)).isEqualTo(Encryption.NotEncrypted)
        assertThat(encryptionOf(null)).isEqualTo(Encryption.Encrypted)
    }

    @Test
    fun anUnseenStateReadsAsEncryptedWhateverTheModemLogsSay() {
        assertThat(encryptionOf(null, modemLogsEncrypted = true)).isEqualTo(Encryption.Encrypted)
        assertThat(encryptionOf(true, modemLogsEncrypted = true)).isEqualTo(Encryption.Encrypted)
        assertThat(encryptionOf(false, modemLogsEncrypted = true)).isEqualTo(Encryption.NotEncrypted)
        assertThat(Encryption.ModemLogsEncrypted.textRes()).isEqualTo(R.string.design_verdict_modem_logs_encrypted)
    }

    @Test
    fun encryptionStatesHaveDistinctIcons() {
        val icons = Encryption.entries.map { it.iconName() }
        assertThat(icons).containsNoDuplicates()
    }

    @Test
    fun meterFillsOneTwoOrThreeSegments() {
        Strength.entries.forEach { strength ->
            val filled = (0 until METER_SEGMENTS).count { isSegmentFilled(strength, it) }
            assertThat(filled).isEqualTo(strength.segments)
        }
        assertThat(isSegmentFilled(Strength.Strong, -1)).isFalse()
        assertThat(isSegmentFilled(Strength.Strong, METER_SEGMENTS)).isFalse()
    }

    @Test
    fun spokenLabelPutsTheWordFirstAndDropsBlanksAndRepeats() {
        assertThat(spokenLabel("Threat", "Threat", "SIM 1 was pushed to 2G."))
            .isEqualTo("Threat. SIM 1 was pushed to 2G.")
        assertThat(spokenLabel("Secure", null, "  ", "secure.")).isEqualTo("Secure.")
        assertThat(spokenLabel("", "Encrypted")).isEqualTo("Encrypted.")
        assertThat(spokenLabel("", null)).isEmpty()
        assertThat(spokenLabel("Could it be harmless?", "Unlikely.")).isEqualTo("Could it be harmless? Unlikely.")
    }
}
