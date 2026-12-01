// Screen module.

plugins {
    alias(libs.plugins.nightjar.android.feature)
}

dependencies {
    // The shared Compose test harness and fixtures of the design module.
    testImplementation(testFixtures(project(":ui:design")))
}
