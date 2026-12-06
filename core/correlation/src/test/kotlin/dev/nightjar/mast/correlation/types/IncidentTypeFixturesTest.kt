package dev.nightjar.mast.correlation.types

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.model.detection.IncidentCategory
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.SignalClass.CORROBORATION
import dev.nightjar.mast.core.api.model.detection.SignalClass.MEDIUM
import dev.nightjar.mast.core.api.model.detection.SignalClass.STRONG
import dev.nightjar.mast.core.api.model.detection.SignalClass.WEAK
import dev.nightjar.mast.core.api.model.detection.Verdict
import dev.nightjar.mast.correlation.verdict.VerdictEngine
import dev.nightjar.mast.correlation.verdict.VerdictSignal
import org.junit.Test

/** Type selection, and for each card one fixture that reaches Threat and one that stays below. */
class IncidentTypeFixturesTest {
    private val conditions = SpecialConditions(selector)

    private fun typed(
        signals: List<VerdictSignal>,
        nearby: List<NearbySignal> = emptyList(),
        nowMin: Long = 0L,
    ): TypedVerdict = conditions.apply(VerdictEngine.evaluate(signals), nearby, epochMs(nowMin))

    private fun restart(atMin: Long, tags: List<String> = emptyList()): VerdictSignal =
        sig("modem_restart", MEDIUM, IncidentType.MODEM_CRASHED, tags, atMin)

    private fun assertCase(expectedCard: String, expected: Verdict, result: TypedVerdict) {
        assertThat(result.card?.id).isEqualTo(expectedCard)
        assertThat(result.verdict).isEqualTo(expected)
    }

    // Selection.

    @Test
    fun signalsThatFeedNoCardTakeTheTypeOfTheirHighestSignal() {
        val result = typed(listOf(sig("cb_logged", WEAK, IncidentType.SIM_COMMAND)))
        assertThat(result.card).isNull()
        assertThat(result.incidentType).isEqualTo(IncidentType.SIM_COMMAND)
        assertThat(selector.select(emptyList())).isNull()
    }

    @Test
    fun theFallbackTypeOfSeveralSignalsIsTheTypeOfTheHighestClassAndTheFirstOnATie() {
        val signals = listOf(
            sig("first_weak", WEAK, IncidentType.SIM_COMMAND),
            sig("second_weak", WEAK, IncidentType.FORWARDING_CHANGED),
        )
        assertThat(typed(signals).incidentType).isEqualTo(IncidentType.SIM_COMMAND)
    }

    @Test
    fun anIncidentWithNoCountedSignalTakesTheTypeOfItsHighestSignal() {
        val signals = listOf(sig("restart_self", CORROBORATION, IncidentType.MODEM_CRASHED))
        val result = conditions.apply(VerdictEngine.evaluate(signals), emptyList(), epochMs(0L), signals)

        assertThat(result.card).isNull()
        assertThat(result.verdict).isEqualTo(Verdict.INFO)
        assertThat(result.incidentType).isEqualTo(IncidentType.MODEM_CRASHED)
    }

    @Test
    fun anIncidentWithNoSignalAtAllTakesTheIntegrityType() {
        val result = conditions.apply(VerdictEngine.evaluate(emptyList()), emptyList(), epochMs(0L), emptyList())

        assertThat(result.incidentType).isEqualTo(IncidentType.DEVICE_INTEGRITY)
        assertThat(selector.typeOf(emptyList())).isEqualTo(IncidentType.DEVICE_INTEGRITY)
    }

    @Test
    fun noIncidentTypeIsAnInformationOnlyPlaceholder() {
        assertThat(IncidentType.entries.map { it.key }).doesNotContain(IncidentType.RETIRED_INFO_KEY)
        assertThat(IncidentType.entries.map { it.category }.toSet()).containsExactlyElementsIn(IncidentCategory.entries)
    }

    @Test
    fun theHighestClassSignalChoosesTheCard() {
        val signals = listOf(
            sig("supl_init", MEDIUM, IncidentType.LOCATION_REQUESTED),
            sig("cloned_cell", STRONG, IncidentType.UNTRUSTED_TOWER),
        )
        assertThat(typed(signals).card?.id).isEqualTo("untrusted-tower")
    }

    @Test
    fun onATieTheCardThatFeedsMoreSignalsWins() {
        // The identity request feeds three cards. The redirect also feeds the 2G card.
        val signals = listOf(
            sig("identity_request", STRONG, IncidentType.SIM_ID_REQUESTED),
            sig("redirect", MEDIUM, IncidentType.FORCED_2G),
        )
        assertThat(typed(signals).card?.id).isEqualTo("forced-onto-2g")
    }

    @Test
    fun onAFurtherTieTheCardOfTheAnalyzerTypeWins() {
        // A null cipher feeds three cards, one signal each. Its own type decides.
        assertThat(typed(listOf(sig("null_cipher", STRONG, IncidentType.ENCRYPTION_OFF))).card?.id)
            .isEqualTo("encryption-switched-off")
    }

    @Test
    fun onAFinalTieTheTableOrderWins() {
        // Both cards feed both signals and both types are top types: the earlier card wins.
        val signals = listOf(
            sig("identity_request", STRONG, IncidentType.SIM_ID_REQUESTED),
            sig("reject", STRONG, IncidentType.LOCKED_OUT),
        )
        assertThat(typed(signals).card?.id).isEqualTo("asked-for-sim-id")
    }

    @Test
    fun aTagCanFeedACard() {
        val signals = listOf(sig("move", MEDIUM, IncidentType.NETWORK_DOWNGRADED, tags = listOf(VerdictEngine.DOWNGRADE_TAG)))
        assertThat(typed(signals).card?.id).isEqualTo("forced-onto-2g")
    }

    // One fixture above and one below for each card.

    @Test
    fun forcedOnto2g() {
        val redirect = sig("redirect", MEDIUM, IncidentType.FORCED_2G)
        val nullCipher = sig("null_cipher", STRONG, IncidentType.ENCRYPTION_OFF)
        assertCase("forced-onto-2g", Verdict.LIKELY_ATTACK, typed(listOf(redirect, nullCipher)))
        assertCase("forced-onto-2g", Verdict.INFO, typed(listOf(redirect)))
    }

    @Test
    fun encryptionSwitchedOff() {
        val nullCipher = sig("null_cipher", STRONG, IncidentType.ENCRYPTION_OFF)
        val weaker = sig("weaker_cipher", MEDIUM, IncidentType.ENCRYPTION_OFF)
        assertCase("encryption-switched-off", Verdict.LIKELY_ATTACK, typed(listOf(nullCipher, weaker)))
        assertCase("encryption-switched-off", Verdict.WORTH_A_LOOK, typed(listOf(nullCipher)))
    }

    @Test
    fun askedForSimId() {
        val request = sig("identity_request", STRONG, IncidentType.SIM_ID_REQUESTED)
        val reject = sig("reject", STRONG, IncidentType.LOCKED_OUT)
        assertCase("asked-for-sim-id", Verdict.LIKELY_ATTACK, typed(listOf(request, reject)))
        assertCase("asked-for-sim-id", Verdict.WORTH_A_LOOK, typed(listOf(request)))
    }

    @Test
    fun untrustedTower() {
        val cell = "lte:001-01:1:25601"
        val cloned = sig("cloned_cell", STRONG, IncidentType.UNTRUSTED_TOWER, cell = cell)
        val weak = listOf(
            sig("new_tower", WEAK, IncidentType.UNTRUSTED_TOWER, cell = cell),
            sig("no_neighbours", WEAK, IncidentType.UNTRUSTED_TOWER, cell = cell),
        )
        assertCase("untrusted-tower", Verdict.LIKELY_ATTACK, typed(listOf(cloned) + weak))
        assertCase("untrusted-tower", Verdict.WORTH_A_LOOK, typed(listOf(cloned)))
    }

    @Test
    fun lockedOut() {
        val reject = sig("reject", STRONG, IncidentType.LOCKED_OUT)
        val limited = sig("limited_service", MEDIUM, IncidentType.LOCKED_OUT)
        assertCase("locked-out", Verdict.LIKELY_ATTACK, typed(listOf(reject, limited)))
        assertCase("locked-out", Verdict.INFO, typed(listOf(limited)))
    }

    // No shipped card asks for a linked strong signal now. The condition stays in the card format, so
    // these two checks run it on a copy of the location card.
    private val linkedConditions = SpecialConditions(
        IncidentTypeSelector(
            SHIPPED.cards.map { card ->
                if (card.id == "network-asked-location") card.copy(requires = CardCondition.LINKED_STRONG) else card
            },
        ),
    )

    private fun linkedTyped(
        signals: List<VerdictSignal>,
        nearby: List<NearbySignal> = emptyList(),
        nowMin: Long = 0L,
    ): TypedVerdict = linkedConditions.apply(VerdictEngine.evaluate(signals), nearby, epochMs(nowMin))

    @Test
    fun aLinkedStrongConditionNeedsAStrongSignalOfAnotherIncidentWithin30Minutes() {
        val location = listOf(
            sig("location_pre_security", MEDIUM, IncidentType.LOCATION_REQUESTED, atMin = 40),
            sig("supl_init", MEDIUM, IncidentType.LOCATION_REQUESTED, atMin = 40),
        )
        val strong = counted(sig("null_cipher", STRONG, IncidentType.ENCRYPTION_OFF, atMin = 15))
        val linked = linkedTyped(location, listOf(NearbySignal(7L, strong, epochMs(15))), nowMin = 40)
        assertCase("network-asked-location", Verdict.LIKELY_ATTACK, linked)
        assertThat(linked.linked.map { it.incidentId }).containsExactly(7L)

        assertCase("network-asked-location", Verdict.WORTH_A_LOOK, linkedTyped(location, nowMin = 40))
        val tooOld = linkedTyped(location, listOf(NearbySignal(7L, strong, epochMs(9))), nowMin = 40)
        assertCase("network-asked-location", Verdict.WORTH_A_LOOK, tooOld)
        assertThat(tooOld.linked).isEmpty()
    }

    @Test
    fun aLinkedSignalCountsOnce() {
        val location = listOf(sig("location_pre_security", MEDIUM, IncidentType.LOCATION_REQUESTED))
        val strong = counted(sig("null_cipher", STRONG, IncidentType.ENCRYPTION_OFF))
        val nearby = listOf(NearbySignal(7L, strong, epochMs(0)), NearbySignal(8L, strong, epochMs(0)))
        val result = linkedTyped(location, nearby)
        assertThat(result.linked).hasSize(1)
        assertThat(result.verdict).isEqualTo(Verdict.LIKELY_ATTACK)
    }

    @Test
    fun networkAskedLocation() {
        val preSecurity = sig("location_pre_security", STRONG, IncidentType.LOCATION_REQUESTED)
        val supl = sig("supl_init", MEDIUM, IncidentType.LOCATION_REQUESTED)
        assertCase("network-asked-location", Verdict.LIKELY_ATTACK, typed(listOf(preSecurity, supl)))
        assertCase("network-asked-location", Verdict.INFO, typed(listOf(supl)))
    }

    @Test
    fun simCommandAlert() {
        val pattern = sig("simjacker_pattern", STRONG, IncidentType.SIM_COMMAND)
        val ota = sig("ota_sms", MEDIUM, IncidentType.SIM_COMMAND)
        assertCase("sim-command-alert", Verdict.LIKELY_ATTACK, typed(listOf(pattern, ota)))
        assertCase("sim-command-alert", Verdict.WORTH_A_LOOK, typed(listOf(pattern)))
    }

    @Test
    fun callForwardingChanged() {
        val change = sig("forwarding_changed", STRONG, IncidentType.FORWARDING_CHANGED)
        val code = sig("forward_code_after_unknown_call", STRONG, IncidentType.FORWARDING_CHANGED)
        assertCase("call-forwarding-changed", Verdict.LIKELY_ATTACK, typed(listOf(change, code)))
        assertCase("call-forwarding-changed", Verdict.WORTH_A_LOOK, typed(listOf(change)))
    }

    @Test
    fun modemCrashedIsStrongOnlyWhenItRepeatsOnTheClusterWithin24Hours() {
        val history = ModemCrashHistory()
        val appCrash = sig("telephony_app_crash", MEDIUM, IncidentType.MODEM_CRASHED, atMin = 0)
        val first = history.reclassify(listOf(restart(atMin = 0), appCrash), "x")
        assertCase("modem-crashed", Verdict.WORTH_A_LOOK, typed(first))
        // The same restart evaluated again is not a repeat.
        assertThat(history.reclassify(first, "x").map { it.signal.signalClass }).containsExactly(MEDIUM, MEDIUM)

        val repeat = history.reclassify(listOf(restart(atMin = 600), appCrash), "x")
        assertThat(repeat.first().signal.signalClass).isEqualTo(STRONG)
        assertThat(repeat.first().signal.decidingStep.ref).isEqualTo(ModemCrashHistory.REPEAT_RULE_ID)
        assertCase("modem-crashed", Verdict.LIKELY_ATTACK, typed(repeat))
    }

    @Test
    fun modemCrashedOnAnotherClusterOrAfter24HoursStaysMedium() {
        val history = ModemCrashHistory()
        history.reclassify(listOf(restart(atMin = 0)), "x")
        val otherCluster = history.reclassify(listOf(restart(atMin = 5)), "y")
        assertThat(otherCluster.single().signal.signalClass).isEqualTo(MEDIUM)
        val late = history.reclassify(listOf(restart(atMin = 24 * 60 + 1)), "x")
        assertThat(late.single().signal.signalClass).isEqualTo(MEDIUM)
        val noCluster = history.reclassify(listOf(restart(atMin = 10)), null)
        assertThat(noCluster.single().signal.signalClass).isEqualTo(MEDIUM)
    }

    @Test
    fun twoRestartsWithOneCrashIdAreNotARepeat() {
        val history = ModemCrashHistory()
        val crash = listOf("crash_id:9")
        history.reclassify(listOf(restart(atMin = 0, tags = crash)), "x")
        val crashOnCell = sig("crash_on_cell", MEDIUM, IncidentType.MODEM_CRASHED, crash, atMin = 3)
        val again = history.reclassify(listOf(crashOnCell), "x")
        assertThat(again.single().signal.signalClass).isEqualTo(MEDIUM)
    }

    @Test
    fun serviceDroppedNeedsAStrongDowngrade() {
        val noService = sig("no_service_good_signal", MEDIUM, IncidentType.SERVICE_DROPPED)
        val rlf = sig("rlf_burst", MEDIUM, IncidentType.SERVICE_DROPPED)
        val downgrade = counted(sig("release_to_2g", STRONG, IncidentType.FORCED_2G))
        val withDowngrade = typed(listOf(noService), listOf(NearbySignal(3L, downgrade, epochMs(0))))
        assertCase("service-dropped", Verdict.LIKELY_ATTACK, withDowngrade)

        // A service loss alone, for example in the radio start-up after a reboot, is Info only.
        val alone = typed(listOf(noService, rlf))
        assertCase("service-dropped", Verdict.INFO, alone)
        assertThat(alone.capped).isTrue()
        assertThat(typed(listOf(noService)).verdict).isEqualTo(Verdict.INFO)
        // A strong signal that is not a downgrade is not linked.
        val other = counted(sig("null_cipher", STRONG, IncidentType.ENCRYPTION_OFF))
        val notDowngrade = typed(listOf(noService), listOf(NearbySignal(3L, other, epochMs(0))))
        assertCase("service-dropped", Verdict.INFO, notDowngrade)
        assertThat(notDowngrade.linked).isEmpty()
    }

    @Test
    fun deviceIntegrity() {
        val strongSignal = sig("modem_client_unknown", STRONG, IncidentType.DEVICE_INTEGRITY)
        val mediumSignal = sig("modem_client_extra", MEDIUM, IncidentType.DEVICE_INTEGRITY)
        assertCase("device-integrity", Verdict.LIKELY_ATTACK, typed(listOf(strongSignal, mediumSignal)))
        assertCase("device-integrity", Verdict.WORTH_A_LOOK, typed(listOf(strongSignal)))
    }

    @Test
    fun theCapHoldsWhenTheConditionIsNotMet() {
        // A strong signal of its own type reaches Threat by the general rule, but the linked
        // condition needs a strong signal from another incident.
        val signals = listOf(
            sig("location_pre_security", STRONG, IncidentType.LOCATION_REQUESTED),
            sig("supl_init", MEDIUM, IncidentType.LOCATION_REQUESTED),
        )
        val result = linkedTyped(signals)
        assertThat(result.card?.id).isEqualTo("network-asked-location")
        assertThat(result.verdict).isEqualTo(Verdict.WORTH_A_LOOK)
        assertThat(result.capped).isTrue()
    }
}
