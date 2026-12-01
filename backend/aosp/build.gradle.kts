// Device backend.

plugins {
    alias(libs.plugins.nightjar.android.library)
    alias(libs.plugins.nightjar.hilt)
}

dependencies {
    implementation(project(":core:api"))
    implementation(project(":dal:api"))
    implementation(project(":contract"))
    // Robolectric tests run the permission checks against a real Context.
    testImplementation(libs.robolectric)
}
