package dev.nightjar.mast.app.wiring.export

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.store.api.ExportRow
import dev.nightjar.mast.ui.incident.export.RecentExport
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class StoreRecentExportsTest {

    @get:Rule
    val temp = TemporaryFolder()

    private fun file(name: String, text: String): File = File(temp.root, name).apply { writeText(text) }

    private fun row(
        id: Long,
        file: File?,
        kind: String = "evidence",
        sha: String? = null,
        size: Long? = null,
    ) = ExportRow(
        id = id,
        tsMs = 1_000L * id,
        kind = kind,
        redaction = "default",
        fileSha256 = sha ?: file?.let { StoreRecentExports.sha256Hex(it) } ?: "00",
        sizeBytes = size ?: file?.length() ?: 7L,
    )

    private fun source(rows: List<ExportRow>) = StoreRecentExports(
        rows = { rows },
        dir = { temp.root },
        locationOf = { "content://dev.nightjar.mast.exports/${it.name}" },
    )

    @Test
    fun aKeptFileCanBeSharedAndARemovedFileSaysSo() = runTest {
        val pdf = file("nightjar-evidence-20261124-1000.pdf", "pdf bytes")
        val gone = row(1, null, sha = "ab".repeat(32), size = 4)

        val recent = source(listOf(row(2, pdf), gone)).recent(5)

        assertThat(recent).containsExactly(
            RecentExport(2, 2_000L, pdf.length(), "pdf", "content://dev.nightjar.mast.exports/${pdf.name}"),
            RecentExport(1, 1_000L, 4, null, null),
        ).inOrder()
        assertThat(recent[0].available).isTrue()
        assertThat(recent[1].available).isFalse()
    }

    @Test
    fun aFileWithTheSameSizeButOtherContentDoesNotMatch() = runTest {
        val kept = file("a.txt", "aaaa")
        val other = row(1, null, sha = StoreRecentExports.sha256Hex(kept)!!.reversed(), size = kept.length())

        assertThat(source(listOf(other)).recent(5).single().available).isFalse()
    }

    @Test
    fun aPartFileAndDeveloperExportsAreLeftOut() = runTest {
        val part = file("x.pcap.part", "half")
        val developer = file("dev.zip", "dev")

        val recent = source(listOf(row(1, part), row(2, developer, kind = "developer"))).recent(5)

        assertThat(recent.map { it.id }).containsExactly(1L)
        assertThat(recent.single().available).isFalse()
    }

    @Test
    fun theLimitKeepsTheNewest() = runTest {
        val rows = (5L downTo 1L).map { row(it, null) }

        assertThat(source(rows).recent(2).map { it.id }).containsExactly(5L, 4L).inOrder()
        assertThat(source(rows).recent(0)).isEmpty()
    }

    @Test
    fun aLocationThatThrowsCountsAsRemoved() = runTest {
        val pdf = file("r.pdf", "x")
        val throwing = StoreRecentExports(
            rows = { listOf(row(1, pdf)) },
            dir = { temp.root },
            locationOf = { error("outside") },
        )

        assertThat(throwing.recent(5).single().location).isNull()
    }
}
