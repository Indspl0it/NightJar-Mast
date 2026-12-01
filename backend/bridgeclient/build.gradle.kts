// Shared client for the root bridge. Every backend that needs root depends on this module,
// never on :backend:qualcomm. It holds no vendor decoder: the bridge sends normalized events.

plugins {
    alias(libs.plugins.nightjar.hilt)
}

dependencies {
    implementation(project(":core:api"))
    implementation(project(":dal:api"))
    implementation(project(":contract"))
    api(libs.kotlinx.coroutines.core)
    // In-memory fakes of the frozen interfaces, for tests against a fake bridge.
    testImplementation(testFixtures(project(":core:api")))
    testImplementation(testFixtures(project(":dal:api")))
}
