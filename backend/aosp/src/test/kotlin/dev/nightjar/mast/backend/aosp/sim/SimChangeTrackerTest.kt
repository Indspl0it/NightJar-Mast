package dev.nightjar.mast.backend.aosp.sim

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.dal.api.model.Plmn
import dev.nightjar.mast.dal.api.model.SimInfo
import dev.nightjar.mast.dal.api.plugin.SimSlot
import nightjar.contract.v1.IdHash
import nightjar.contract.v1.SimChanged.Change
import okio.ByteString.Companion.decodeHex
import org.junit.Test

class SimChangeTrackerTest {

    private val tracker = SimChangeTracker()
    private val hashA = hash("0a")
    private val hashB = hash("0b")
    private val hashC = hash("0c")

    private fun hash(fill: String): IdHash = IdHash(value_ = fill.repeat(16).decodeHex())

    private fun presentId(
        slot: Int,
        hash: IdHash? = hashA,
        subscriptionId: Int? = slot + 1,
        esim: Boolean = false,
        plmn: Plmn? = TEST_PLMN,
    ) = SlotIdentity(slot, CardPresence.PRESENT, subscriptionId, hash, esim, plmn)

    private fun absentId(slot: Int) = SlotIdentity(slot, CardPresence.ABSENT, null, null, false, null)

    private fun unknownId(slot: Int) = SlotIdentity(slot, CardPresence.UNKNOWN, null, null, false, null)

    @Test
    fun firstReadingIsTheBaselineAndGivesNoChange() {
        assertThat(tracker.update(listOf(presentId(0), absentId(1)))).isEmpty()
    }

    @Test
    fun physicalSimInsertedGivesInsertedWithTheNewHash() {
        tracker.update(listOf(absentId(0)))

        assertThat(tracker.update(listOf(presentId(0, hashB))))
            .containsExactly(SimChange(0, Change.CHANGE_INSERTED, hashB, esim = false))
    }

    @Test
    fun physicalSimRemovedGivesRemovedWithTheOldHash() {
        tracker.update(listOf(presentId(0, hashA)))

        assertThat(tracker.update(listOf(absentId(0))))
            .containsExactly(SimChange(0, Change.CHANGE_REMOVED, hashA, esim = false))
    }

    @Test
    fun hotSwapToAnotherCardGivesIccidChanged() {
        tracker.update(listOf(presentId(0, hashA, subscriptionId = 1)))

        assertThat(tracker.update(listOf(presentId(0, hashB, subscriptionId = 2))))
            .containsExactly(SimChange(0, Change.CHANGE_ICCID_CHANGED, hashB, esim = false))
    }

    @Test
    fun hotSwapThroughTransitionalStatesGivesRemovedThenInserted() {
        tracker.update(listOf(presentId(0, hashA)))

        assertThat(tracker.update(listOf(unknownId(0)))).isEmpty()
        assertThat(tracker.update(listOf(absentId(0))))
            .containsExactly(SimChange(0, Change.CHANGE_REMOVED, hashA, esim = false))
        assertThat(tracker.update(listOf(unknownId(0)))).isEmpty()
        assertThat(tracker.update(listOf(presentId(0, hashB, subscriptionId = 9))))
            .containsExactly(SimChange(0, Change.CHANGE_INSERTED, hashB, esim = false))
    }

    @Test
    fun sameCardBackAfterAnUnknownStateGivesNoChange() {
        tracker.update(listOf(presentId(0, hashA)))
        tracker.update(listOf(unknownId(0)))

        assertThat(tracker.update(listOf(presentId(0, hashA)))).isEmpty()
    }

    @Test
    fun unknownFirstReadingIsNotABaseline() {
        assertThat(tracker.update(listOf(unknownId(0)))).isEmpty()
        assertThat(tracker.snapshot()).isEmpty()
        // The first definite reading is the baseline.
        assertThat(tracker.update(listOf(presentId(0)))).isEmpty()
    }

    @Test
    fun repeatedIdenticalReadingsGiveOneChangeOnly() {
        tracker.update(listOf(absentId(0)))

        assertThat(tracker.update(listOf(presentId(0, hashB)))).hasSize(1)
        repeat(5) { assertThat(tracker.update(listOf(presentId(0, hashB)))).isEmpty() }
    }

    @Test
    fun esimProfileSwitchGivesDisabledForTheOldAndEnabledForTheNewProfile() {
        tracker.update(listOf(presentId(1, hashA, subscriptionId = 4, esim = true)))

        assertThat(tracker.update(listOf(presentId(1, hashB, subscriptionId = 5, esim = true))))
            .containsExactly(
                SimChange(1, Change.CHANGE_ESIM_PROFILE_DISABLED, hashA, esim = true),
                SimChange(1, Change.CHANGE_ESIM_PROFILE_ENABLED, hashB, esim = true),
            )
            .inOrder()
    }

    @Test
    fun esimProfileEnabledAndDisabledInAnEmptySlot() {
        tracker.update(listOf(absentId(1)))

        assertThat(tracker.update(listOf(presentId(1, hashC, esim = true))))
            .containsExactly(SimChange(1, Change.CHANGE_ESIM_PROFILE_ENABLED, hashC, esim = true))
        assertThat(tracker.update(listOf(absentId(1))))
            .containsExactly(SimChange(1, Change.CHANGE_ESIM_PROFILE_DISABLED, hashC, esim = true))
    }

    @Test
    fun swapBetweenPhysicalCardAndEsimGivesIccidChanged() {
        tracker.update(listOf(presentId(0, hashA, subscriptionId = 1, esim = false)))

        assertThat(tracker.update(listOf(presentId(0, hashB, subscriptionId = 2, esim = true))))
            .containsExactly(SimChange(0, Change.CHANGE_ICCID_CHANGED, hashB, esim = true))
    }

    @Test
    fun withoutHashesANewSubscriptionIdInTheSlotIsANewCard() {
        tracker.update(listOf(presentId(0, hash = null, subscriptionId = 1)))

        assertThat(tracker.update(listOf(presentId(0, hash = null, subscriptionId = 2))))
            .containsExactly(SimChange(0, Change.CHANGE_ICCID_CHANGED, null, esim = false))
    }

    @Test
    fun withoutHashesOrSubscriptionIdsANewHomeNetworkIsANewCard() {
        tracker.update(listOf(presentId(0, hash = null, subscriptionId = null, plmn = TEST_PLMN)))

        assertThat(tracker.update(listOf(presentId(0, hash = null, subscriptionId = null, plmn = OTHER_TEST_PLMN))))
            .containsExactly(SimChange(0, Change.CHANGE_ICCID_CHANGED, null, esim = false))
    }

    @Test
    fun equalHashesWinOverDifferentSubscriptionIds() {
        tracker.update(listOf(presentId(0, hashA, subscriptionId = 1)))

        assertThat(tracker.update(listOf(presentId(0, hashA, subscriptionId = 7)))).isEmpty()
    }

    @Test
    fun identityThatArrivesLaterIsNotAChange() {
        // A locked card: present without any identity.
        tracker.update(listOf(presentId(0, hash = null, subscriptionId = null, plmn = null)))

        assertThat(tracker.update(listOf(presentId(0, hashA, subscriptionId = 3)))).isEmpty()
        assertThat(tracker.snapshot().single().iccidHash).isEqualTo(hashA)
    }

    @Test
    fun aHashThatIsMissingOnceDoesNotHideALaterSwap() {
        tracker.update(listOf(presentId(0, hashA, subscriptionId = 1)))
        // The hasher failed once: same card by subscription id, the known hash is kept.
        assertThat(tracker.update(listOf(presentId(0, hash = null, subscriptionId = 1)))).isEmpty()
        assertThat(tracker.snapshot().single().iccidHash).isEqualTo(hashA)

        assertThat(tracker.update(listOf(presentId(0, hashB, subscriptionId = 1))))
            .containsExactly(SimChange(0, Change.CHANGE_ICCID_CHANGED, hashB, esim = false))
    }

    @Test
    fun dualSimSlotsChangeIndependentlyAndChangesAreOrderedBySlot() {
        tracker.update(listOf(presentId(0, hashA), presentId(1, hashB)))

        val changes = tracker.update(listOf(absentId(1), presentId(0, hashC, subscriptionId = 8)))

        assertThat(changes)
            .containsExactly(
                SimChange(0, Change.CHANGE_ICCID_CHANGED, hashC, esim = false),
                SimChange(1, Change.CHANGE_REMOVED, hashB, esim = false),
            )
            .inOrder()
    }

    @Test
    fun changeInOneSlotLeavesTheOtherSlotUntouched() {
        tracker.update(listOf(presentId(0, hashA), presentId(1, hashB)))

        assertThat(tracker.update(listOf(presentId(0, hashA), absentId(1)))).hasSize(1)
        assertThat(tracker.snapshot().first { it.slot == SimSlot(0) }.iccidHash).isEqualTo(hashA)
    }

    @Test
    fun slotMissingFromOneReadingKeepsItsStateAndASwapIsStillFound() {
        tracker.update(listOf(presentId(0, hashA), presentId(1, hashB, subscriptionId = 2)))

        assertThat(tracker.update(listOf(presentId(0, hashA)))).isEmpty()
        assertThat(tracker.snapshot().map { it.slot }).containsExactly(SimSlot(0), SimSlot(1)).inOrder()
        assertThat(tracker.update(listOf(presentId(0, hashA), presentId(1, hashC, subscriptionId = 3))))
            .containsExactly(SimChange(1, Change.CHANGE_ICCID_CHANGED, hashC, esim = false))
    }

    @Test
    fun emptyReadingWithoutConfirmedCountKeepsAllSlots() {
        tracker.update(listOf(presentId(0)))

        assertThat(tracker.update(emptyList())).isEmpty()
        assertThat(tracker.snapshot()).hasSize(1)
    }

    @Test
    fun confirmedSlotCountForgetsMissingSlotsAndTheyComeBackAsABaseline() {
        tracker.update(listOf(presentId(0, hashA), presentId(1, hashB)))

        assertThat(tracker.update(listOf(presentId(0, hashA)), confirmedSlotCount = 1)).isEmpty()
        assertThat(tracker.snapshot().map { it.slot }).containsExactly(SimSlot(0))
        assertThat(tracker.update(listOf(presentId(0, hashA), presentId(1, hashC)), confirmedSlotCount = 2))
            .isEmpty()
    }

    @Test
    fun confirmedSlotCountNeverForgetsListedSlotsOrSlotsBelowTheCount() {
        tracker.update(listOf(presentId(0, hashA), presentId(1, hashB)))

        // Slot 0 is missing, but the confirmed count of 2 still holds it.
        assertThat(tracker.update(listOf(presentId(1, hashB)), confirmedSlotCount = 2)).isEmpty()
        assertThat(tracker.snapshot()).hasSize(2)
        // Slot 1 is listed, so a stale count of 1 does not drop it.
        assertThat(tracker.update(listOf(presentId(0, hashA), presentId(1, hashB)), confirmedSlotCount = 1))
            .isEmpty()
        assertThat(tracker.snapshot()).hasSize(2)
    }

    @Test
    fun seededIdentitiesAreComparedOnTheFirstReading() {
        tracker.seed(
            mapOf(
                0 to storedId(present = true, hash = hashA, subscriptionId = 1),
                1 to storedId(present = true, hash = hashB, subscriptionId = 2),
                2 to storedId(present = false, hash = null, subscriptionId = null),
            ),
        )

        assertThat(tracker.update(listOf(presentId(0, hashC, subscriptionId = 5), absentId(1), presentId(2, hashA))))
            .containsExactly(
                SimChange(0, Change.CHANGE_ICCID_CHANGED, hashC, esim = false),
                SimChange(1, Change.CHANGE_REMOVED, hashB, esim = false),
                SimChange(2, Change.CHANGE_INSERTED, hashA, esim = false),
            )
            .inOrder()
    }

    @Test
    fun seedIgnoresNegativeSlotsAndDropsMalformedHashes() {
        tracker.seed(
            mapOf(
                -1 to storedId(present = true, hash = hashA, subscriptionId = 1),
                0 to storedId(present = true, hash = IdHash(value_ = "0a0b".decodeHex()), subscriptionId = 1),
            ),
        )

        assertThat(tracker.snapshot().map { it.slot }).containsExactly(SimSlot(0))
        assertThat(tracker.snapshot().single().iccidHash).isNull()
        // The malformed hash is not compared: same subscription id, so the same card.
        assertThat(tracker.update(listOf(presentId(0, hashA, subscriptionId = 1)))).isEmpty()
    }

    @Test
    fun storedHoldsHashedIdentitiesOnly() {
        tracker.update(listOf(presentId(0, hashA, subscriptionId = 3, esim = true), absentId(1)))

        assertThat(tracker.stored()).containsExactly(
            0,
            StoredIdentity(present = true, iccidHash = hashA, subscriptionId = 3, esim = true, homePlmn = TEST_PLMN),
            1,
            storedId(present = false, hash = null, subscriptionId = null),
        )
    }

    private fun storedId(present: Boolean, hash: IdHash?, subscriptionId: Int?) = StoredIdentity(
        present = present,
        iccidHash = hash,
        subscriptionId = subscriptionId,
        esim = false,
        homePlmn = null,
    )

    @Test
    fun negativeSlotsAreIgnoredAndTheFirstDuplicateCounts() {
        tracker.update(listOf(presentId(-1, hashA), absentId(0), presentId(0, hashB)))

        assertThat(tracker.snapshot()).containsExactly(SimInfo(SimSlot(0), false, null, null, false))
        assertThat(tracker.update(listOf(presentId(0, hashB), absentId(0))))
            .containsExactly(SimChange(0, Change.CHANGE_INSERTED, hashB, esim = false))
    }

    @Test
    fun snapshotHoldsHashedIdentityPerSlot() {
        tracker.update(listOf(presentId(1, hashB, esim = true), absentId(0)))

        assertThat(tracker.snapshot())
            .containsExactly(
                SimInfo(SimSlot(0), present = false, iccidHash = null, imsiHash = null, esim = false),
                SimInfo(SimSlot(1), present = true, iccidHash = hashB, imsiHash = null, esim = true),
            )
            .inOrder()
    }
}
