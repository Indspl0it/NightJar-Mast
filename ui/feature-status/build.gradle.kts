// Screen module: the Status screen (attack, watch and all-clear states) and the per-SIM Radio screen.

plugins {
    alias(libs.plugins.nightjar.android.feature)
    // Records and verifies the screenshot goldens in src/test/snapshots.
    alias(libs.plugins.roborazzi)
}

dependencies {
    // The shared screenshot harness (NjScreenshotRule) of the design module.
    testImplementation(testFixtures(project(":ui:design")))
    testImplementation(libs.junit4)
    testImplementation(libs.kotlin.test)
    testImplementation(libs.kotlin.test.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.turbine)
}
