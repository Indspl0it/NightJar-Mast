// Screen module.

plugins {
    alias(libs.plugins.nightjar.android.feature)
}

dependencies {
    // The offline base map. It reads only local tile files and runs with networking off.
    implementation(libs.maplibre.android.sdk)

    // The shared Compose test harness and fixtures of the design module.
    testImplementation(testFixtures(project(":ui:design")))
}
