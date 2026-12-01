// Device backend.

plugins {
    alias(libs.plugins.nightjar.android.library)
    alias(libs.plugins.nightjar.hilt)
}

dependencies {
    implementation(project(":core:api"))
    implementation(project(":dal:api"))
    implementation(project(":contract"))
    // The shared root bridge client. The provider forwards its events.
    implementation(project(":backend:bridgeclient"))
}
