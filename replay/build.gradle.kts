// Replay harness: runs stored or imported events through the detection and correlation pipeline.
//
// An Android library, because the detection, context, baseline, recorder and correlation modules
// are Android libraries. The on-phone replay calls it from the app. The command-line replay runs
// on the JVM local-test classpath, so these modules load without a device.
//
// The Hilt-free pipeline assembly (contract event fields, gate sources, correlation pipeline)
// lives here, so the app and the replay run the same code. The app's Hilt modules provide it.
//
// The command line lives in src/cli. The unit tests compile src/cli/kotlin and src/cli/test/kotlin
// with the module tests, so the command line and its tests run with every unit test run.
// - replayCli runs it: ./gradlew :replay:replayCli --args="run --in <path> --profile <id> --out report.json"
// - replayTest runs it on the reference capture corpus. The CI replay job (nightjarReplay) runs it.

import java.util.concurrent.Callable

plugins {
    alias(libs.plugins.nightjar.android.library)
}

android {
    sourceSets {
        getByName("test") {
            kotlin.directories.add("src/cli/kotlin")
            kotlin.directories.add("src/cli/test/kotlin")
        }
    }
}

dependencies {
    implementation(project(":contract"))
    implementation(project(":core:api"))
    implementation(project(":dal:api"))
    implementation(project(":core:context"))
    implementation(project(":core:detection"))
    implementation(project(":core:correlation"))
    // The recorded-event source and row decoder of the on-phone replay.
    implementation(project(":core:recorder"))
    implementation(libs.kotlinx.coroutines.core)
    // Reads the records file of an evidence bundle.
    implementation(libs.kotlinx.serialization.json)

    // The proto3 JSON event reader and the live-service fakes of the replay tests and the command line.
    testImplementation(testFixtures(project(":core:api")))
    // The baseline engine, for the conformance tests that drive the engines with the shipped config.
    testImplementation(project(":core:baseline"))
}

// ---------------------------------------------------------------------------------------------
// Replay command line.

/** The main class of the command line (top-level main in ReplayCli.kt). */
val replayCliMain = "dev.nightjar.mast.replay.cli.ReplayCliKt"

/**
 * The debug unit-test runtime classpath: the compiled module and test classes, the Android-library
 * dependencies, the test fixtures and the stub Android jar. It is read when the task graph is
 * made, after the Android plugin registers the unit-test task. It carries the tasks that build it.
 */
val unitTestClasspath: FileCollection = files(Callable { tasks.named<Test>("testDebugUnitTest").get().classpath })

tasks.register<JavaExec>("replayCli") {
    description = "Runs the replay command line. Give the command with --args, for example " +
        "--args=\"run --in events.jsonl --profile generic-qualcomm --out report.json\"."
    group = "verification"
    classpath = unitTestClasspath
    mainClass.set(replayCliMain)
    // Relative paths in the arguments start from the repository root.
    workingDir = rootDir
}

tasks.register<JavaExec>("replayTest") {
    description = "Replays the reference capture corpus with the replay command line and checks it against its expected file."
    group = "verification"
    classpath = unitTestClasspath
    mainClass.set(replayCliMain)
    workingDir = rootDir
    inputs.dir("src/test/resources/corpus/feas").withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.file("src/cli/expected/feas-corpus.expected.json").withPathSensitivity(PathSensitivity.RELATIVE)
    args(
        "suite",
        "--dir", "replay/src/test/resources/corpus/feas",
        "--profile", "oneplus13-cph2649",
        "--expected", "replay/src/cli/expected/feas-corpus.expected.json",
        "--allow-info",
        "--out", "replay/build/reports/replay/feas",
    )
}
