package dev.nightjar.mast.enforcement.mechanisms.nettype

import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class NetworkTypeStateTest {
    @get:Rule
    val folder: TemporaryFolder = TemporaryFolder()

    private val sample = NetworkTypeState(
        mapOf(
            0 to SlotState(
                NetworkTypeBits.REFERENCE_BASELINE,
                mapOf("block_2g" to NetworkTypeBits.TWO_G, "block_3g" to NetworkTypeBits.THREE_G),
            ),
            1 to SlotState(NetworkTypeBits.REFERENCE_BASELINE and NetworkTypeBits.NR.inv()),
        ),
    )

    // ---------------------------------------------------------------------------------------------
    // Mask text

    @Test
    fun `the reference mask reads and writes as the binary text of cmd phone`() {
        assertThat(NetworkTypeBits.fromBinary("11011111101111111111")).isEqualTo(NetworkTypeBits.REFERENCE_BASELINE)
        assertThat(NetworkTypeBits.toBinary(NetworkTypeBits.REFERENCE_BASELINE)).isEqualTo("11011111101111111111")
        assertThat(NetworkTypeBits.fromBinary(" 101\n")).isEqualTo(5L)
    }

    @Test
    fun `binary text with other characters is not a mask`() {
        assertThat(NetworkTypeBits.fromBinary("")).isNull()
        assertThat(NetworkTypeBits.fromBinary("10201")).isNull()
        assertThat(NetworkTypeBits.fromBinary("-101")).isNull()
        assertThat(NetworkTypeBits.fromBinary("1".repeat(64))).isNull()
    }

    @Test
    fun `the journal form is 16 lower-case hex digits`() {
        assertThat(NetworkTypeBits.toHex(NetworkTypeBits.TWO_G)).isEqualTo("000000000000844b")
        assertThat(NetworkTypeBits.fromHex("000000000000844b")).isEqualTo(NetworkTypeBits.TWO_G)
        assertThat(NetworkTypeBits.fromHex("000000000000844B")).isNull()
        assertThat(NetworkTypeBits.fromHex("844b")).isNull()
        assertThat(NetworkTypeBits.fromHex("8000000000000000")).isNull()
        assertThat(NetworkTypeBits.fromHex(null)).isNull()
        assertThrows(IllegalArgumentException::class.java) { NetworkTypeBits.toHex(-1L) }
        assertThrows(IllegalArgumentException::class.java) { NetworkTypeBits.toBinary(0L) }
    }

    @Test
    fun `the 2G and 3G sets are the bits of the network types`() {
        assertThat(NetworkTypeBits.TWO_G).isEqualTo(0b1000010001001011L)
        assertThat(NetworkTypeBits.THREE_G).isEqualTo(0b10110101110110100L)
        assertThat(NetworkTypeBits.TWO_G and NetworkTypeBits.THREE_G).isEqualTo(0L)
        assertThat(NetworkTypeBits.TWO_G and NetworkTypeBits.SERVICE_KEEPERS).isEqualTo(0L)
        assertThat(NetworkTypeBits.THREE_G and NetworkTypeBits.SERVICE_KEEPERS).isEqualTo(0L)
    }

    // ---------------------------------------------------------------------------------------------
    // Codec

    @Test
    fun `the text form reads back to the same state`() {
        val text = NetworkTypeStateCodec.encode(sample)

        assertThat(text).isEqualTo(
            "nightjar-network-type 1\n" +
                "baseline 0 00000000000dfbff\n" +
                "contribution 0 block_2g 000000000000844b\n" +
                "contribution 0 block_3g 0000000000016bb4\n" +
                "baseline 1 000000000005fbff\n",
        )
        assertThat(NetworkTypeStateCodec.decode(text)).isEqualTo(sample)
    }

    @Test
    fun `an empty state is the header only`() {
        val text = NetworkTypeStateCodec.encode(NetworkTypeState())

        assertThat(text).isEqualTo("nightjar-network-type 1\n")
        assertThat(NetworkTypeStateCodec.decode(text)).isEqualTo(NetworkTypeState())
    }

    @Test
    fun `invalid text is refused as a whole`() {
        val header = "nightjar-network-type 1\n"
        val bad = listOf(
            "",
            "nightjar-network-type 2\n",
            header + "baseline 0 00000000000dfbff extra\n",
            header + "baseline 9 00000000000dfbff\n",
            header + "baseline 0 0000000000000000\n",
            header + "baseline 0 00000000000DFBFF\n",
            header + "baseline 0 00000000000dfbff\nbaseline 0 00000000000dfbff\n",
            header + "contribution 0 block_2g 000000000000844b\n",
            header + "baseline 0 00000000000dfbff\ncontribution 0 Block-2G 000000000000844b\n",
            header + "baseline 0 00000000000dfbff\ncontribution 0 block_2g 0000000000000000\n",
            header + "baseline 0 00000000000dfbff\ncontribution 0 block_2g 1\n",
            header + "other 0\n",
            header + "baseline  0 00000000000dfbff\n",
        )
        for (text in bad) {
            assertThat(NetworkTypeStateCodec.decode(text)).isNull()
        }
    }

    @Test
    fun `the state model refuses impossible values`() {
        assertThrows(IllegalArgumentException::class.java) { SlotState(baseline = 0L) }
        assertThrows(IllegalArgumentException::class.java) { SlotState(contributions = mapOf("block_2g" to 0L)) }
        assertThrows(IllegalArgumentException::class.java) { SlotState(contributions = mapOf("Bad ID" to 1L)) }
        assertThrows(IllegalArgumentException::class.java) { NetworkTypeState(mapOf(4 to SlotState())) }
        assertThrows(IllegalArgumentException::class.java) { NetworkTypeFeature("block_2g", 0L) }
        assertThrows(IllegalArgumentException::class.java) { NetworkTypeFeature("block_2g", 1L shl 20) }
    }

    @Test
    fun `removing the last value of a slot removes the slot`() {
        val slot = SlotState(NetworkTypeBits.REFERENCE_BASELINE, mapOf("block_2g" to NetworkTypeBits.TWO_G))
        val state = NetworkTypeState().withSlot(0, slot)

        val emptied = state.withSlot(0, slot.withContribution("block_2g", 0L).copy(baseline = null))

        assertThat(emptied.slots).isEmpty()
        assertThat(emptied.slot(0)).isEqualTo(SlotState())
    }

    // ---------------------------------------------------------------------------------------------
    // File store

    @Test
    fun `the file store saves, replaces and loads the state`() = runTest {
        val file = File(folder.root, "state/network.txt")
        val store = FileNetworkTypeStore(file, StandardTestDispatcher(testScheduler))

        assertThat(store.load()).isEqualTo(StoreReading.Loaded(NetworkTypeState()))
        assertThat(store.save(sample)).isTrue()
        assertThat(store.load()).isEqualTo(StoreReading.Loaded(sample))
        assertThat(store.save(NetworkTypeState())).isTrue()
        assertThat(store.load()).isEqualTo(StoreReading.Loaded(NetworkTypeState()))
        assertThat(File(file.parentFile, file.name + ".new").exists()).isFalse()
    }

    @Test
    fun `a damaged file is invalid, never an empty state`() = runTest {
        val file = folder.newFile("network.txt")
        file.writeText("nightjar-network-type 1\ncontribution 0 block_2g 000000000000844b\n")
        val store = FileNetworkTypeStore(file, StandardTestDispatcher(testScheduler))

        assertThat(store.load()).isInstanceOf(StoreReading.Invalid::class.java)
    }

    @Test
    fun `a left-over temporary file does not change the stored state`() = runTest {
        val file = File(folder.root, "network.txt")
        val store = FileNetworkTypeStore(file, StandardTestDispatcher(testScheduler))
        store.save(sample)
        File(folder.root, "network.txt.new").writeText("half writ")

        assertThat(store.load()).isEqualTo(StoreReading.Loaded(sample))
    }
}
