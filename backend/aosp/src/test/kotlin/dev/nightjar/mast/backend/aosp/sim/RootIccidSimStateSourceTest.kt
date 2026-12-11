package dev.nightjar.mast.backend.aosp.sim

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.dal.api.model.SimInfo
import dev.nightjar.mast.dal.api.plugin.SimSlot
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class RootIccidSimStateSourceTest {

    /** A root reader with a fixed answer that counts its calls. */
    private class FakeRoot(var answer: String?, var failure: RuntimeException? = null) : SimInfoRootReader {
        val projections = mutableListOf<String>()

        override fun read(projection: String): String? {
            projections += projection
            failure?.let { throw it }
            return answer
        }
    }

    private fun table(vararg rows: Pair<Int, String>): String =
        rows.mapIndexed { i, (id, iccid) -> "Row: $i _id=$id, icc_id=$iccid" }.joinToString("\n", postfix = "\n")

    private fun slotsOf(read: SimRead): List<SimSlotReading> = (read as SimRead.Slots).slots

    @Test
    fun aHiddenFrameworkIccidComesFromTheSubscriptionTable() {
        val framework = FakeSimStateSource(
            slots(present(0, iccid = "", subscriptionId = 1), present(1, iccid = "", subscriptionId = 4)),
        )
        val root = FakeRoot(table(1 to TestIccids.FIRST, 2 to TestIccids.THIRD, 4 to TestIccids.SECOND))

        val read = slotsOf(RootIccidSimStateSource(framework, root).read())

        assertThat(read.map { it.iccid }).containsExactly(TestIccids.FIRST, TestIccids.SECOND).inOrder()
        assertThat(root.projections).containsExactly(RootIccidSimStateSource.PROJECTION)
    }

    @Test
    fun aUsableFrameworkIccidWinsAndNoRootReadIsMade() {
        val framework = FakeSimStateSource(slots(present(0, iccid = TestIccids.FIRST, subscriptionId = 1), absent(1)))
        val root = FakeRoot(table(1 to TestIccids.SECOND))

        val read = slotsOf(RootIccidSimStateSource(framework, root).read())

        assertThat(read.first().iccid).isEqualTo(TestIccids.FIRST)
        assertThat(root.projections).isEmpty()
    }

    @Test
    fun placeholderFrameworkIccidsAreFilled() {
        val framework = FakeSimStateSource(slots(present(0, iccid = "00000000000000000000", subscriptionId = 3)))
        val root = FakeRoot(table(3 to TestIccids.THIRD))

        assertThat(slotsOf(RootIccidSimStateSource(framework, root).read()).single().iccid).isEqualTo(TestIccids.THIRD)
    }

    @Test
    fun aFailedOrEmptyRootReadLeavesTheFrameworkReading() {
        val reading = present(0, iccid = "", subscriptionId = 1)
        val framework = FakeSimStateSource(slots(reading))

        assertThat(slotsOf(RootIccidSimStateSource(framework, FakeRoot(null)).read())).containsExactly(reading)
        assertThat(slotsOf(RootIccidSimStateSource(framework, FakeRoot("Error: permission denied")).read()))
            .containsExactly(reading)
        assertThat(slotsOf(RootIccidSimStateSource(framework, FakeRoot("", IllegalStateException("no su"))).read()))
            .containsExactly(reading)
    }

    @Test
    fun aSubscriptionThatIsNotInTheTableIsNotGuessed() {
        val reading = present(0, iccid = "", subscriptionId = 7)
        val framework = FakeSimStateSource(slots(reading))
        val root = FakeRoot(table(1 to TestIccids.FIRST))

        assertThat(slotsOf(RootIccidSimStateSource(framework, root).read())).containsExactly(reading)
    }

    @Test
    fun absentAndUnknownSlotsAndFailedReadsPassThrough() {
        val root = FakeRoot(table(1 to TestIccids.FIRST))
        val noSubscription = present(0, iccid = "", subscriptionId = null)
        val framework = FakeSimStateSource(slots(noSubscription, absent(1)))

        assertThat(slotsOf(RootIccidSimStateSource(framework, root).read()))
            .containsExactly(noSubscription, absent(1))
            .inOrder()
        framework.next = SimRead.PermissionDenied
        assertThat(RootIccidSimStateSource(framework, root).read()).isEqualTo(SimRead.PermissionDenied)
        assertThat(root.projections).isEmpty()
    }

    @Test
    fun parseKeepsOnlyRowsWithAnIdAndAPlausibleIccid() {
        val output = "Row: 0 _id=1, icc_id=${TestIccids.FIRST}\r\n" +
            "Row: 1 _id=2, icc_id=NULL\n" +
            "Row: 2 _id=x, icc_id=${TestIccids.SECOND}\n" +
            "Row: 3 _id=4, icc_id=${TestIccids.THIRD}\n"

        assertThat(RootIccidSimStateSource.parse(output)).containsExactly(1, TestIccids.FIRST, 4, TestIccids.THIRD)
        assertThat(RootIccidSimStateSource.parse("No result found.")).isNull()
    }

    @Test
    fun theProviderHashesTheFilledIccidSoTheSimGetsARow() = runTest {
        val hasher = TestIccidHasher()
        val framework = FakeSimStateSource(slots(present(0, iccid = "", subscriptionId = 1)))
        val source = RootIccidSimStateSource(framework, FakeRoot(table(1 to TestIccids.FIRST)))
        val provider = AospSimProvider(source, hasher, UnconfinedTestDispatcher(testScheduler))

        provider.start(backgroundScope)
        framework.awaitReads(1)

        assertThat(provider.slots.value).containsExactly(
            SimInfo(SimSlot(0), present = true, iccidHash = hasher.idHashOf(TestIccids.FIRST), imsiHash = null, esim = false),
        )
        assertThat(provider.slots.value.toString()).doesNotContain(TestIccids.FIRST)
    }
}
