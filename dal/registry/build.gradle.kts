// Picks the device backends for this phone.
//
// It also holds the host probe CLI in src/cli: a plain JVM program that drives adb, pulls the draft
// profile of the on-device probe and lints it. Task probeCliJar builds build/libs/nightjar-probe.jar
// with the Kotlin compiler, from src/cli/kotlin and the profile linter sources (they use no Android
// API). The unit tests compile src/cli/kotlin and src/cli/test/kotlin with the module tests, so the
// CLI tests run with every unit test run.

plugins {
    alias(libs.plugins.nightjar.android.library)
}

android {
    sourceSets {
        getByName("test") {
            kotlin.directories.add("src/cli/kotlin")
            kotlin.directories.add("src/cli/test/kotlin")
        }
    }
}

dependencies {
    implementation(project(":core:api"))
    implementation(project(":dal:api"))
    implementation(project(":contract"))
    testImplementation(testFixtures(project(":dal:api")))
}

// ---------------------------------------------------------------------------------------------
// Host probe CLI: nightjar-probe.jar.

fun Configuration.jvmRuntimeAttributes() {
    isCanBeConsumed = false
    isCanBeResolved = true
    attributes {
        attribute(Usage.USAGE_ATTRIBUTE, objects.named(Usage.JAVA_RUNTIME))
        attribute(Category.CATEGORY_ATTRIBUTE, objects.named(Category.LIBRARY))
        attribute(LibraryElements.LIBRARY_ELEMENTS_ATTRIBUTE, objects.named(LibraryElements.JAR))
        attribute(Bundling.BUNDLING_ATTRIBUTE, objects.named(Bundling.EXTERNAL))
        attribute(
            TargetJvmEnvironment.TARGET_JVM_ENVIRONMENT_ATTRIBUTE,
            objects.named(TargetJvmEnvironment.STANDARD_JVM),
        )
    }
}

/** The classes the CLI compiles against and packs: the contract messages, Wire and the Kotlin library. */
val probeCliClasspath: Configuration by configurations.creating { jvmRuntimeAttributes() }

/** The Kotlin compiler that compiles the CLI, at the Kotlin version of the build. */
val probeCliCompiler: Configuration by configurations.creating { jvmRuntimeAttributes() }

dependencies {
    probeCliClasspath(project(":contract"))
    probeCliClasspath(libs.kotlin.stdlib)
    // The version catalog is frozen and has no entry for the compiler, so the coordinate is written
    // here with the catalog Kotlin version.
    probeCliCompiler("org.jetbrains.kotlin:kotlin-compiler-embeddable:${libs.versions.kotlin.get()}")
}

val probeCliSources: FileCollection = fileTree("src/cli/kotlin") { include("**/*.kt") } +
    fileTree("src/main/kotlin/dev/nightjar/mast/dal/registry/lint") { include("**/*.kt") }
val probeCliClassesDir: Provider<Directory> = layout.buildDirectory.dir("probe-cli/classes")

val compileProbeCli = tasks.register<JavaExec>("compileProbeCli") {
    description = "Compiles the host probe CLI with the Kotlin compiler."
    group = "build"
    classpath = probeCliCompiler
    mainClass.set("org.jetbrains.kotlin.cli.jvm.K2JVMCompiler")
    inputs.files(probeCliSources).withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.files(probeCliClasspath).withNormalizer(ClasspathNormalizer::class.java)
    outputs.dir(probeCliClassesDir)
    val outDir = probeCliClassesDir.get().asFile
    val sources = probeCliSources
    val compileClasspath: FileCollection = probeCliClasspath
    argumentProviders.add(
        CommandLineArgumentProvider {
            listOf(
                "-no-stdlib",
                "-no-reflect",
                "-jvm-target", "17",
                "-module-name", "nightjar-probe",
                "-d", outDir.absolutePath,
                "-classpath", compileClasspath.asPath,
            ) + sources.files.map { it.absolutePath }.sorted()
        },
    )
    doFirst {
        outDir.deleteRecursively()
        outDir.mkdirs()
    }
}

val probeCliMaps: Directory = rootProject.layout.projectDirectory.dir("profiles/src/main/assets/f3maps")

tasks.register<Jar>("probeCliJar") {
    description = "Builds build/libs/nightjar-probe.jar, the host probe CLI with its F3 maps."
    group = "build"
    dependsOn(compileProbeCli)
    archiveFileName.set("nightjar-probe.jar")
    destinationDirectory.set(layout.buildDirectory.dir("libs"))
    from(probeCliClassesDir)
    from(probeCliMaps) {
        include("*.json")
        into("f3maps")
    }
    val runtime: FileCollection = probeCliClasspath
    from(provider { runtime.files.map { if (it.isDirectory) it else zipTree(it) } })
    exclude(
        "META-INF/*.SF",
        "META-INF/*.DSA",
        "META-INF/*.RSA",
        "META-INF/*.kotlin_module",
        "META-INF/versions/*/module-info.class",
        "module-info.class",
    )
    duplicatesStrategy = DuplicatesStrategy.EXCLUDE
    manifest {
        attributes("Main-Class" to "dev.nightjar.mast.dal.registry.cli.ProbeCli")
    }
}
