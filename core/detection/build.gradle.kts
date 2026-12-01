// Core runtime module. It never depends on another core runtime module.

plugins {
    alias(libs.plugins.nightjar.android.library)
    // Hilt with KSP: each Kotlin analyzer adds itself to the analyzer map by its descriptor ID.
    // The convention plugin adds hilt-android and the Hilt compiler.
    alias(libs.plugins.nightjar.hilt)
    alias(libs.plugins.ksp)
}

dependencies {
    implementation(project(":core:api"))
    implementation(project(":dal:api"))
    implementation(project(":contract"))
    testImplementation(testFixtures(project(":core:api")))
    androidTestImplementation(libs.bundles.android.instrumented.test)
    androidTestImplementation(libs.kotlin.test)
    androidTestImplementation(libs.kotlinx.coroutines.test)
}
