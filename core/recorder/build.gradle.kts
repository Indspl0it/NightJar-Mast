// Core runtime module. It never depends on another core runtime module.

plugins {
    alias(libs.plugins.nightjar.android.library)
    // Hilt with KSP: the recorder components contribute to one set, and the module provides the
    // controller and its parts.
    alias(libs.plugins.nightjar.hilt)
    alias(libs.plugins.ksp)
}

dependencies {
    implementation(project(":core:api"))
    implementation(project(":dal:api"))
    implementation(project(":contract"))
    // The minute rollup runs as a Hilt CoroutineWorker every 15 minutes.
    implementation(libs.androidx.work.runtime.ktx)
    implementation(libs.androidx.hilt.work)
    ksp(libs.androidx.hilt.compiler)

    // The in-memory fakes of the frozen interfaces (event bus, stores, clock).
    testImplementation(testFixtures(project(":core:api")))
    testImplementation(libs.androidx.work.testing)
}
