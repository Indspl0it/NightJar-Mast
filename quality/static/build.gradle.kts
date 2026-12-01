// Static checks that run on the JVM.

plugins {
    alias(libs.plugins.nightjar.jvm.library)
}

dependencies {
    implementation(project(":core:api"))
    implementation(project(":dal:api"))
    implementation(libs.kaml)
    // The version catalog is frozen and has no entry for dexlib2, so the version is pinned here.
    // Move it to the catalog in the next catalog change.
    implementation("com.android.tools.smali:smali-dexlib2:3.0.9")
}
