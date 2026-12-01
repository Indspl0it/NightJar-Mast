// Frozen device abstraction layer interfaces: provider contracts and the capability catalog.
// Plain Kotlin/JVM. The convention plugin turns on explicit API mode for this module.

plugins {
    alias(libs.plugins.nightjar.jvm.library)
    // Fakes for the frozen interfaces live in src/testFixtures.
    `java-test-fixtures`
}

dependencies {
    api(project(":contract"))
    api(libs.kotlinx.coroutines.core)
    testFixturesApi(libs.kotlinx.coroutines.core)
    testImplementation(kotlin("reflect"))
}
