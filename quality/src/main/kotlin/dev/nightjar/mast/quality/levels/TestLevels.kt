package dev.nightjar.mast.quality.levels

import kotlin.reflect.KClass

/**
 * The five test levels. Each level names the Gradle task that runs it, the source set that holds
 * its tests, the annotations that mark its tests and the CI jobs that run it.
 * An empty list means the level has no annotation or no named CI job.
 *
 * The device level lives in the `:quality:tests` module. It is a `com.android.test` module, so its
 * tests sit in `src/main`.
 */
enum class TestLevel(
    val displayName: String,
    val gradleTask: String,
    val sourceSet: String,
    val annotations: List<KClass<out Annotation>>,
    val ciJobs: List<String>,
) {
    UnitTest(
        displayName = "Unit",
        gradleTask = "test",
        sourceSet = "test",
        annotations = emptyList(),
        ciJobs = listOf("nightjarUnit"),
    ),
    Replay(
        displayName = "Replay",
        gradleTask = "replayCheck",
        sourceSet = "test",
        annotations = emptyList(),
        ciJobs = listOf("nightjarReplay"),
    ),
    Fuzz(
        displayName = "Fuzz",
        gradleTask = "cargo fuzz",
        sourceSet = "fuzz_targets",
        annotations = emptyList(),
        ciJobs = listOf("fuzz-smoke", "fuzz-long"),
    ),
    ProfileLint(
        displayName = "Profile lint",
        gradleTask = "nightjarProfileLint",
        sourceSet = "main",
        annotations = emptyList(),
        ciJobs = listOf("nightjarProfileLint"),
    ),
    Device(
        displayName = "Device",
        gradleTask = ":quality:tests:connectedAndroidTest",
        sourceSet = "main",
        annotations = listOf(DeviceSmoke::class, LabDeviceOnly::class),
        ciJobs = emptyList(),
    ),
    ;

    companion object {
        /** Returns the level that [annotation] marks, or null if it marks none. */
        fun forAnnotation(annotation: KClass<out Annotation>): TestLevel? =
            entries.firstOrNull { annotation in it.annotations }
    }
}
