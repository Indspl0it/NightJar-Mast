// Screen module.

plugins {
    alias(libs.plugins.nightjar.android.feature)
    // Records and verifies the screenshot goldens in src/test/snapshots.
    alias(libs.plugins.roborazzi)
}

dependencies {
    // The offline base map. It reads only local tile files and runs with networking off.
    implementation(libs.maplibre.android.sdk)

    // The shared screenshot harness: dark, light, font 200 %, right to left and the accessibility check.
    testImplementation(testFixtures(project(":ui:design")))
}
