package dev.nightjar.mast.store.export.bundle

import com.google.common.truth.Truth.assertThat
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.time.ZoneOffset

class ExportFilesTest {
    @get:Rule
    val temp = TemporaryFolder()

    private val now = 1_795_000_000_000L // 2026-11-18 11:06:40 UTC
    private val hour = 60L * 60L * 1000L

    private fun files() = ExportFiles(File(temp.root, "exports"))

    private fun ExportFiles.put(name: String, modifiedMs: Long): File {
        dir.mkdirs()
        return File(dir, name).apply {
            writeText("x")
            setLastModified(modifiedMs)
        }
    }

    @Test
    fun `a new file is named by the minute and gets a number in the same minute`() {
        val files = files()
        val first = files.newFile(now, ZoneOffset.UTC)
        assertThat(first.name).matches("nightjar-evidence-\\d{8}-\\d{4}\\.zip")
        first.writeText("done")
        val second = files.newFile(now, ZoneOffset.UTC)
        assertThat(second.name).isEqualTo(first.name.removeSuffix(".zip") + "-2.zip")
        assertThat(files.dir.isDirectory).isTrue()
    }

    @Test
    fun `a name in use by a temporary file is not given again`() {
        val files = files()
        val first = files.newFile(now, ZoneOffset.UTC)
        files.partFor(first).apply { parentFile?.mkdirs() }.writeText("writing")
        assertThat(files.newFile(now, ZoneOffset.UTC)).isNotEqualTo(first)
    }

    @Test
    fun `an unsafe prefix is refused`() {
        val failure = runCatching { files().newFile(now, ZoneOffset.UTC, prefix = "../x") }.exceptionOrNull()
        assertThat(failure).isInstanceOf(IllegalArgumentException::class.java)
    }

    @Test
    fun `exports older than 24 hours and temporary files older than one hour are deleted`() {
        val files = files()
        val old = files.put("old.zip", now - 24 * hour)
        val fresh = files.put("fresh.zip", now - 23 * hour)
        val oldPart = files.put("a.zip.part", now - 2 * hour)
        val freshPart = files.put("b.zip.part", now - 10 * 60 * 1000L)

        assertThat(files.deleteExpired(now)).isEqualTo(2)
        assertThat(old.exists()).isFalse()
        assertThat(oldPart.exists()).isFalse()
        assertThat(fresh.exists()).isTrue()
        assertThat(freshPart.exists()).isTrue()
    }

    @Test
    fun `a file dated far in the future is deleted, so a clock change never keeps it for ever`() {
        val files = files()
        val future = files.put("future.zip", now + 25 * hour)
        val nearFuture = files.put("near.zip", now + hour)
        files.deleteExpired(now)
        assertThat(future.exists()).isFalse()
        assertThat(nearFuture.exists()).isTrue()
    }

    @Test
    fun `the next expiry is 24 hours after the oldest export`() {
        val files = files()
        assertThat(files.nextExpiryMs()).isNull()
        files.put("a.zip", now - 5 * hour)
        files.put("b.zip", now - hour)
        files.put("c.zip.part", now - 20 * hour)
        assertThat(files.nextExpiryMs()).isEqualTo(now - 5 * hour + 24 * hour)
    }

    @Test
    fun `a wipe deletes every file`() {
        val files = files()
        files.put("a.zip", now)
        files.put("b.zip.part", now)
        assertThat(files.deleteAll()).isEqualTo(2)
        assertThat(files.dir.listFiles()).isEmpty()
    }

    @Test
    fun `only direct children of the folder count as export files`() {
        val files = files()
        val inside = files.put("a.zip", now)
        assertThat(files.contains(inside)).isTrue()
        assertThat(files.contains(File(temp.root, "a.zip"))).isFalse()
        assertThat(files.contains(File(files.dir, "../a.zip"))).isFalse()
        assertThat(files.contains(File(File(files.dir, "sub"), "a.zip"))).isFalse()
    }

    @Test
    fun `a missing folder deletes nothing`() {
        assertThat(files().deleteExpired(now)).isEqualTo(0)
        assertThat(files().deleteAll()).isEqualTo(0)
    }
}
