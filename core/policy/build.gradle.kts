// Core runtime module. It never depends on another core runtime module.

plugins {
    alias(libs.plugins.nightjar.android.library)
    alias(libs.plugins.kotlin.serialization)
}

dependencies {
    implementation(project(":core:api"))
    implementation(project(":dal:api"))
    implementation(project(":contract"))
    // The protection level presets are JSON files in assets/presets/.
    implementation(libs.kotlinx.serialization.json)
    testImplementation(testFixtures(project(":core:api")))
    // Robolectric tests run the permission checks against a real Context.
    testImplementation(libs.robolectric)
}
