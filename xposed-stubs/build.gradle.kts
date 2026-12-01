// Compile-only signatures of the Xposed API (classic API 82, supported by LSPosed).

plugins {
    alias(libs.plugins.nightjar.compileonly.stubs)
}

dependencies {
    testImplementation(libs.junit4)
}
