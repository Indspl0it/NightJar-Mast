// Screen module: the Status screen (attack, watch and all-clear states) and the per-SIM Radio screen.

plugins {
    alias(libs.plugins.nightjar.android.feature)
}

dependencies {
    // The shared Compose test rule and fixtures (NjComposeRule) of the design module.
    testImplementation(testFixtures(project(":ui:design")))
    testImplementation(libs.junit4)
    testImplementation(libs.kotlin.test)
    testImplementation(libs.kotlin.test.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.turbine)
}
