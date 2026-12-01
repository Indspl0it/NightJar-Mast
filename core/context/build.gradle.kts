// Core runtime module. It never depends on another core runtime module.

plugins {
    alias(libs.plugins.nightjar.android.library)
}

dependencies {
    implementation(project(":core:api"))
    implementation(project(":dal:api"))
    implementation(project(":contract"))
}
