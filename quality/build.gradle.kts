// Test tooling and the test-level catalog. The test control provider is in the debug source set only.

plugins {
    alias(libs.plugins.nightjar.android.library)
    alias(libs.plugins.nightjar.hilt)
}

dependencies {
    implementation(project(":core:api"))
}
