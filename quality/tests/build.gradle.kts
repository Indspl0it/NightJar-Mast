// Instrumented and macrobenchmark tests that drive the app.
// The convention plugin sets the target project to :app and adds AndroidX Test, UIAutomator and
// Macrobenchmark. Shared test-level annotations come from :quality.

plugins {
    alias(libs.plugins.nightjar.android.test)
}

dependencies {
    implementation(project(":quality"))
    // The write-gate lab tests talk to the bridge with the contract frame codec and messages.
    // The test APK instruments itself, so the contract classes must be packed into it.
    implementation(project(":contract"))
    // The OTA reconcile and modem restart signal tests run the real enforcement and policy
    // reconcile code in the test process against in-memory fakes.
    implementation(project(":core:enforcement"))
    implementation(project(":core:policy"))
    implementation(project(":core:api"))
    implementation(project(":dal:api"))
    // The storage load test builds the store database through Room on a SQLCipher file of its
    // own, under a test file name, and reads it through androidx.sqlite.
    implementation(project(":core:store"))
    implementation(libs.androidx.sqlite)
    implementation(libs.androidx.room.runtime)
    // The tamper and update tests run the real device profile loader, the probe and the qdb match.
    implementation(project(":dal:registry"))
    // The storage load test runs the real recorder retention rules and its capture slice writer.
    implementation(project(":core:recorder"))
}
