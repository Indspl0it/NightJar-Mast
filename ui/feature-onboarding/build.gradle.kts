// Screen module: the onboarding flow (Welcome, Device check, Level) and the first-run store.

plugins {
    alias(libs.plugins.nightjar.android.feature)
    // Records and verifies the screenshot goldens in src/test/snapshots.
    alias(libs.plugins.roborazzi)
}

dependencies {
    // The first-run flag lives in a preferences DataStore.
    implementation(libs.androidx.datastore.preferences)

    // The shared screenshot harness (NjScreenshotRule) of the design module.
    testImplementation(testFixtures(project(":ui:design")))
    testImplementation(libs.junit4)
    testImplementation(libs.kotlin.test)
    testImplementation(libs.kotlin.test.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.turbine)
}
