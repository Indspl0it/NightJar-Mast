// Protobuf contracts (Wire). Explicit API mode.
//
// The nightjar.wire convention plugin adds one Kotlin output for src/main/proto. This module pins
// that output to plain Kotlin: no Java interop and no Android Parcelable code, so the generated
// classes stay usable from JVM-only modules and tests.
//
// @since apiLevel 1

import com.squareup.wire.gradle.KotlinOutput

plugins {
    alias(libs.plugins.nightjar.wire)
}

wire {
    val kotlinOutputs = outputs.get().filterIsInstance<KotlinOutput>()
    check(kotlinOutputs.size == 1) {
        "Expected exactly one Wire Kotlin output, found ${kotlinOutputs.size}."
    }
    kotlinOutputs.forEach { output ->
        output.javaInterop = false
        output.android = false
    }
}
