package dev.nightjar.mast.detection.runtime.checkpoint

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import dev.nightjar.mast.detection.runtime.compile.SequenceState
import dev.nightjar.mast.detection.runtime.exec.AnalyzerState
import dev.nightjar.mast.detection.runtime.exec.EvidenceRef
import nightjar.contract.v1.Confidence
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import kotlin.test.assertFailsWith

class CheckpointCodecTest {

    private val evidence = listOf(
        EvidenceRef(11, Confidence.CONFIDENCE_HIGH),
        EvidenceRef(12, Confidence.CONFIDENCE_MEDIUM),
    )
    private val sequence = AnalyzerState.Sequence(
        SequenceState(state = 1, enteredAtNs = 42_000L, eventsInState = 3),
        evidence,
    )
    private val kotlinState = AnalyzerState.Kotlin(byteArrayOf(1, 2, 3), evidence)

    @Test
    fun `a sequence state survives a round trip with its evidence and save time`() {
        val decoded = CheckpointCodec.decode(CheckpointCodec.encode(sequence, 99L))
        assertThat(decoded?.state).isEqualTo(sequence)
        assertThat(decoded?.savedElapsedNs).isEqualTo(99L)
    }

    @Test
    fun `a Kotlin state survives a round trip, also when it is empty`() {
        assertThat(CheckpointCodec.decode(CheckpointCodec.encode(kotlinState, 1L))?.state).isEqualTo(kotlinState)
        val empty = AnalyzerState.Kotlin(ByteArray(0), emptyList())
        assertThat(CheckpointCodec.decode(CheckpointCodec.encode(empty, 0L))?.state).isEqualTo(empty)
    }

    @Test
    fun `the same state gives the same bytes`() {
        assertThat(CheckpointCodec.encode(sequence, 5L)).isEqualTo(CheckpointCodec.encode(sequence.copy(), 5L))
    }

    @Test
    fun `the format is fixed`() {
        val bytes = CheckpointCodec.encode(AnalyzerState.Sequence(SequenceState(2, 7L, 1), emptyList()), 3L)
        val expected = blob {
            write("NJCP".toByteArray())
            writeByte(1)
            writeLong(3L)
            writeByte(1)
            writeInt(2)
            writeLong(7L)
            writeInt(1)
            writeInt(0)
        }
        assertThat(bytes).isEqualTo(expected)
    }

    @Test
    fun `a confidence this build does not know reads as unknown`() {
        val bytes = blob {
            header()
            writeByte(2)
            writeInt(0)
            writeInt(1)
            writeLong(5L)
            writeInt(9_999)
        }
        val state = CheckpointCodec.decode(bytes)?.state
        assertThat(state?.evidence).containsExactly(EvidenceRef(5L, Confidence.CONFIDENCE_UNSPECIFIED))
    }

    @Test
    fun `bytes that are not a valid checkpoint give null and never throw`() {
        val good = CheckpointCodec.encode(sequence, 1L)
        val cases = mapOf(
            "empty" to ByteArray(0),
            "wrong magic" to good.copyOf().also { it[0] = 'X'.code.toByte() },
            "other format version" to good.copyOf().also { it[4] = 2 },
            "truncated" to good.copyOf(good.size - 1),
            "trailing byte" to good + byteArrayOf(0),
            "unknown kind" to good.copyOf().also { it[13] = 7 },
            "negative save time" to blob {
                write("NJCP".toByteArray())
                writeByte(1)
                writeLong(-1L)
            },
            "negative state index" to blob {
                header()
                writeByte(1)
                writeInt(-1)
                writeLong(0L)
                writeInt(0)
                writeInt(0)
            },
            "negative events in state" to blob {
                header()
                writeByte(1)
                writeInt(0)
                writeLong(0L)
                writeInt(-5)
                writeInt(0)
            },
            "Kotlin length past the limit" to blob {
                header()
                writeByte(2)
                writeInt(Int.MAX_VALUE)
            },
            "Kotlin length longer than the bytes" to blob {
                header()
                writeByte(2)
                writeInt(10)
                write(byteArrayOf(1, 2))
            },
            "evidence count past the limit" to blob {
                header()
                writeByte(2)
                writeInt(0)
                writeInt(CheckpointCodec.MAX_EVIDENCE + 1)
            },
            "negative evidence count" to blob {
                header()
                writeByte(2)
                writeInt(0)
                writeInt(-1)
            },
            "blob larger than any checkpoint" to ByteArray(CheckpointCodec.MAX_KOTLIN_STATE_BYTES * 2),
        )
        for ((name, bytes) in cases) {
            assertWithMessage(name).that(CheckpointCodec.decode(bytes)).isNull()
        }
    }

    @Test
    fun `a state larger than the format allows is refused at encoding`() {
        val big = AnalyzerState.Kotlin(ByteArray(CheckpointCodec.MAX_KOTLIN_STATE_BYTES + 1), emptyList())
        assertFailsWith<IllegalArgumentException> { CheckpointCodec.encode(big, 0L) }
        val manyRefs = (0..CheckpointCodec.MAX_EVIDENCE).map { EvidenceRef(it.toLong(), Confidence.CONFIDENCE_LOW) }
        assertFailsWith<IllegalArgumentException> {
            CheckpointCodec.encode(AnalyzerState.Kotlin(ByteArray(0), manyRefs), 0L)
        }
    }

    @Test
    fun `the largest allowed state still decodes`() {
        val refs = (1..CheckpointCodec.MAX_EVIDENCE).map { EvidenceRef(it.toLong(), Confidence.CONFIDENCE_HIGH) }
        val largest = AnalyzerState.Kotlin(ByteArray(CheckpointCodec.MAX_KOTLIN_STATE_BYTES) { 1 }, refs)
        assertThat(CheckpointCodec.decode(CheckpointCodec.encode(largest, Long.MAX_VALUE))?.state).isEqualTo(largest)
    }

    private fun DataOutputStream.header() {
        write("NJCP".toByteArray())
        writeByte(1)
        writeLong(0L)
    }

    private fun blob(block: DataOutputStream.() -> Unit): ByteArray {
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { it.block() }
        return bytes.toByteArray()
    }
}
