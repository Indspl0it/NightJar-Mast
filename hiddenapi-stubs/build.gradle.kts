// Compile-only stubs for hidden Android framework APIs. Consumers declare this project with
// compileOnly(project(":hiddenapi-stubs")). The convention plugin fails the build if it reaches
// a runtime classpath, so no stub class is packaged in an APK.

plugins {
    alias(libs.plugins.nightjar.compileonly.stubs)
}

dependencies {
    testImplementation(libs.junit4)
}
