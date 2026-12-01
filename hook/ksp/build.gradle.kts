// Annotation processor that writes the hook plug-in index. The hook module runs it with KSP.
// It runs on the build machine only and never ships in the APK.

plugins {
    alias(libs.plugins.nightjar.jvm.library)
}

dependencies {
    implementation(libs.ksp.symbol.processing.api)
}
