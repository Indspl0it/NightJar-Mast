// Core runtime module. It never depends on another core runtime module.

plugins {
    alias(libs.plugins.nightjar.android.library)
    alias(libs.plugins.kotlin.serialization)
    // Hilt with KSP: the runtime declares the preflight check set that other modules add to.
    alias(libs.plugins.nightjar.hilt)
    alias(libs.plugins.ksp)
}

dependencies {
    implementation(project(":core:api"))
    implementation(project(":dal:api"))
    implementation(project(":contract"))
    implementation(libs.kaml)
    implementation(libs.kotlinx.serialization.json)

    // The in-memory fakes of the frozen interfaces (journal, guard, event bus, clock).
    testImplementation(testFixtures(project(":core:api")))
}
