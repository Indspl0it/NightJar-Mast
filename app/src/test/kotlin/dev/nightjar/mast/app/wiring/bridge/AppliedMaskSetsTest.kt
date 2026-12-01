package dev.nightjar.mast.app.wiring.bridge

import com.google.common.truth.Truth.assertThat
import nightjar.contract.v1.MaskSet
import org.junit.Assert.assertThrows
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class AppliedMaskSetsTest {

    /** A store in memory. [persisted] stands for the disk, so a new [AppliedMaskSets] over it is a restart. */
    private class MemoryStore(var persisted: MaskSet? = null) : AppliedMaskSetStore {
        var reads = 0
        var writes = 0

        override fun read(): MaskSet? {
            reads++
            return persisted
        }

        override fun write(set: MaskSet?) {
            writes++
            persisted = set
        }
    }

    @Test
    fun `without an applied set the default set goes to the bridge`() {
        val sets = AppliedMaskSets(MemoryStore())

        assertThat(sets.current().maskSet).isEqualTo(BridgeMaskSelection.DEFAULT.maskSet)
        assertThat(sets.current().customMask).isEmpty()
    }

    @Test
    fun `an applied set reaches the next session and survives a restart`() {
        val store = MemoryStore()
        val sets = AppliedMaskSets(store)

        sets.apply(MaskSet.MASK_SET_RESEARCH)

        assertThat(sets.current().maskSet).isEqualTo(MaskSet.MASK_SET_RESEARCH)
        assertThat(store.persisted).isEqualTo(MaskSet.MASK_SET_RESEARCH)
        val afterRestart = AppliedMaskSets(store)
        assertThat(afterRestart.current().maskSet).isEqualTo(MaskSet.MASK_SET_RESEARCH)
    }

    @Test
    fun `clearing returns to the default set, also after a restart`() {
        val store = MemoryStore(persisted = MaskSet.MASK_SET_MINIMAL)
        val sets = AppliedMaskSets(store)
        assertThat(sets.current().maskSet).isEqualTo(MaskSet.MASK_SET_MINIMAL)

        sets.clear()

        assertThat(sets.current().maskSet).isEqualTo(BridgeMaskSelection.DEFAULT.maskSet)
        assertThat(store.persisted).isNull()
        assertThat(AppliedMaskSets(store).current().maskSet).isEqualTo(BridgeMaskSelection.DEFAULT.maskSet)
    }

    @Test
    fun `the store is read once`() {
        val store = MemoryStore(persisted = MaskSet.MASK_SET_RESEARCH)
        val sets = AppliedMaskSets(store)

        repeat(5) { sets.current() }

        assertThat(store.reads).isEqualTo(1)
    }

    @Test
    fun `a failing store falls back to the default set`() {
        val failing = object : AppliedMaskSetStore {
            override fun read(): MaskSet? = throw IllegalStateException("disk")
            override fun write(set: MaskSet?) = Unit
        }

        assertThat(AppliedMaskSets(failing).current().maskSet).isEqualTo(BridgeMaskSelection.DEFAULT.maskSet)
    }

    @Test
    fun `a custom or unknown set is refused and nothing is stored`() {
        val store = MemoryStore()
        val sets = AppliedMaskSets(store)

        assertThrows(IllegalArgumentException::class.java) { sets.apply(MaskSet.MASK_SET_CUSTOM) }
        assertThrows(IllegalArgumentException::class.java) { sets.apply(MaskSet.MASK_SET_UNSPECIFIED) }

        assertThat(store.writes).isEqualTo(0)
        assertThat(sets.current().maskSet).isEqualTo(BridgeMaskSelection.DEFAULT.maskSet)
    }

    @Test
    fun `an apply during the first read is not overwritten by the older stored value`() {
        val readStarted = CountDownLatch(1)
        val releaseRead = CountDownLatch(1)
        val store = object : AppliedMaskSetStore {
            override fun read(): MaskSet? {
                readStarted.countDown()
                check(releaseRead.await(WAIT_S, TimeUnit.SECONDS)) { "The test did not release the read." }
                return MaskSet.MASK_SET_MINIMAL
            }

            override fun write(set: MaskSet?) = Unit
        }
        val sets = AppliedMaskSets(store)
        val seenByReader = AtomicReference<MaskSet?>(null)
        val reader = Thread { seenByReader.set(sets.current().maskSet) }

        reader.start()
        assertThat(readStarted.await(WAIT_S, TimeUnit.SECONDS)).isTrue()
        sets.apply(MaskSet.MASK_SET_RESEARCH)
        releaseRead.countDown()
        reader.join(WAIT_S * 1000)

        assertThat(seenByReader.get()).isEqualTo(MaskSet.MASK_SET_RESEARCH)
        assertThat(sets.current().maskSet).isEqualTo(MaskSet.MASK_SET_RESEARCH)
    }

    @Test
    fun `the session values source takes the applied set`() {
        val sets = AppliedMaskSets(MemoryStore())
        val source: BridgeMaskSetSource = sets

        sets.apply(MaskSet.MASK_SET_MINIMAL)

        assertThat(source.current().maskSet).isEqualTo(MaskSet.MASK_SET_MINIMAL)
    }

    private companion object {
        const val WAIT_S = 10L
    }
}
