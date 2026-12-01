package dev.nightjar.mast.contract.golden

import com.squareup.wire.Message
import nightjar.contract.v1.NormalizedEvent
import okio.Buffer
import okio.ByteString
import java.io.File
import java.lang.reflect.Field
import java.lang.reflect.Modifier

/**
 * Folder with one golden file for each body type. Gradle runs unit tests in the module folder.
 * The second path is for a test run that starts in the repository root.
 */
internal val goldenDir: File =
    listOf(File("golden/events"), File("contract/golden/events")).firstOrNull { it.isDirectory }
        ?: File("golden/events")

/**
 * When the environment variable `NIGHTJAR_UPDATE_GOLDEN` is `1`, the golden test writes the
 * golden files from [goldenSamples] and then fails, so that a person reviews the changed files
 * and runs the test again. Use it only after an additive schema change.
 */
internal val updateGolden: Boolean = System.getenv("NIGHTJAR_UPDATE_GOLDEN") == "1"

/** The Kotlin fields that hold the members of the `body` oneof, read from the Wire class. */
private val bodyFields: List<Field> =
    NormalizedEvent::class.java.declaredFields
        .filter { !Modifier.isStatic(it.modifiers) && Message::class.java.isAssignableFrom(it.type) }
        .onEach { it.isAccessible = true }

/** The proto names of all body types, for example `cell_observed`. */
internal val bodyFieldNames: Set<String> = bodyFields.map { it.name }.toSet()

/** The proto names of the body fields that [event] sets. */
internal fun setBodies(event: NormalizedEvent): List<String> =
    bodyFields.filter { it.get(event) != null }.map { it.name }

/** Joins byte strings in order. */
internal fun concat(vararg parts: ByteString): ByteString {
    val buffer = Buffer()
    parts.forEach { buffer.write(it) }
    return buffer.readByteString()
}
