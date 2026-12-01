package dev.nightjar.mast.quality.ota

import java.io.File
import java.nio.file.Files
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BuildOverrideTest {
    private val dir: File = Files.createTempDirectory("build-override").toFile()
    private val file = File(dir, BuildOverride.FILE_NAME)
    private val override = BuildOverride(file)

    @After
    fun removeDir() {
        dir.deleteRecursively()
    }

    @Test
    fun withoutAnOverrideTheRealValuesApply() {
        assertNull(override.current())
        assertEquals("real-fp", override.fingerprint("real-fp"))
        assertNull(override.extBuildId(null))
    }

    @Test
    fun aSetValueReplacesOnlyItsOwnRealValue() {
        assertNull(override.set("test/fake/device:16/B.2/2:user/release-keys", null))
        assertEquals("test/fake/device:16/B.2/2:user/release-keys", override.fingerprint("real-fp"))
        assertEquals("real-modem", override.extBuildId("real-modem"))

        assertNull(override.set(null, "MPSS.TEST.2"))
        assertEquals("real-fp", override.fingerprint("real-fp"))
        assertEquals("MPSS.TEST.2", override.extBuildId("real-modem"))
    }

    @Test
    fun clearRemovesTheOverride() {
        assertNull(override.set("fp", "modem"))
        assertTrue(override.clear())
        assertNull(override.current())
        assertTrue("A second clear has nothing to remove.", override.clear())
    }

    @Test
    fun badValuesAreRefusedAndChangeNothing() {
        assertNull(override.set("fp", null))
        listOf<Pair<String?, String?>>(
            null to null,
            "" to null,
            "has space" to null,
            null to "x".repeat(BuildOverride.MAX_CHARS + 1),
            "line\nbreak" to null,
        ).forEach { (fp, modem) ->
            assertNotNull("$fp / $modem must be refused", override.set(fp, modem))
        }
        assertEquals(BuildOverride.Values("fp", null), override.current())
    }

    @Test
    fun aFileThatIsNotValidMeansNoOverride() {
        listOf(
            "",
            "fingerprint=\n",
            "other=value\n",
            "fingerprint=a\nfingerprint=b\n",
            "no equals sign\n",
        ).forEach { text ->
            file.writeText(text)
            assertNull("\"$text\" must read as no override", override.current())
        }
        file.writeText("x".repeat(2_000))
        assertNull(override.current())
    }
}
