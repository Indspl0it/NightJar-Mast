// Core runtime module. It never depends on another core runtime module.

plugins {
    alias(libs.plugins.nightjar.android.library)
    // Wire generates the stored alert settings message from src/main/proto.
    alias(libs.plugins.nightjar.wire)
    // Hilt with KSP: the alerts module provides the incident notifier and the system notices.
    alias(libs.plugins.nightjar.hilt)
    alias(libs.plugins.ksp)
    // The record and verify tasks of screenshot tests, the same as the UI modules.
    alias(libs.plugins.roborazzi)
}

dependencies {
    implementation(project(":core:api"))
    implementation(project(":dal:api"))
    implementation(project(":contract"))
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.androidx.datastore.core)
    implementation(libs.androidx.startup.runtime)

    // Robolectric tests run the channel initializer against a real notification manager.
    testImplementation(libs.robolectric)
    testImplementation(libs.androidx.test.core)
    // The shared in-memory fakes of the core interfaces (clock, readers), in place of local copies.
    testImplementation(testFixtures(project(":core:api")))
}
