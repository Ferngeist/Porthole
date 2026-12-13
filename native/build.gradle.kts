plugins {
    id("com.android.library")
}

// Owns the JNI bridge to libappine.so: the Kotlin `Native*` objects (kotlin/, staged as source by
// each app because they are `internal`) and the Cargo builds of the library.
android {
    namespace = "io.github.mthli.appine.nativebridge"
    compileSdk = 37
    buildToolsVersion = "37.0.0"
    ndkVersion = "29.0.14206865"
    defaultConfig.minSdk = 30
}

// kotlin/ is staged into each app as generated source, which the app's linters skip; lint it here.
// It is no source set of this module (it needs the app's BuildConfig), so it joins ktlint's tasks
// for this project's own files; their default patterns take .kt as well as .kts.
listOf("runKtlintCheckOverKotlinScripts", "runKtlintFormatOverKotlinScripts").forEach { name ->
    tasks.named<org.jlleitschuh.gradle.ktlint.tasks.BaseKtLintCheckTask>(name) { source(fileTree("kotlin")) }
}
tasks.named<dev.detekt.gradle.Detekt>("detekt") { setSource(files("kotlin")) }

abstract class BuildAppine : DefaultTask() {
    @get:Internal
    abstract val workspace: DirectoryProperty

    @get:InputDirectory
    abstract val ndk: DirectoryProperty

    @get:Input
    abstract val features: ListProperty<String>

    @get:Internal
    abstract val cargoTarget: Property<String>

    @get:OutputDirectory
    abstract val libraries: DirectoryProperty

    @get:Inject
    abstract val exec: ExecOperations

    init {
        // Cargo's incremental build owns invalidation for the vendored workspace.
        outputs.upToDateWhen { false }
    }

    @TaskAction
    fun build() {
        exec.exec {
            workingDir = workspace.get().asFile
            commandLine(
                "cargo",
                "+1.90.0",
                "ndk",
                "-t",
                "arm64-v8a",
                "--platform",
                "30",
                "-o",
                libraries.get().asFile.path,
                "build",
                "--locked",
                "-p",
                "appine-android",
                "--profile",
                "release",
                *features
                    .get()
                    .takeIf { it.isNotEmpty() }
                    ?.let { arrayOf("--features", it.joinToString(",")) }
                    .orEmpty(),
            )
            val ndkPath = ndk.get().asFile.path
            environment("ANDROID_NDK_HOME", ndkPath)
            environment("ANDROID_NDK_ROOT", ndkPath)
            environment(
                "CARGO_TARGET_DIR",
                workspace
                    .dir(cargoTarget.get())
                    .get()
                    .asFile.path,
            )
        }
    }
}

tasks.withType<BuildAppine>().configureEach {
    workspace.set(rootProject.layout.projectDirectory.dir("vendor/appine"))
    ndk.set(androidComponents.sdkComponents.ndkDirectory)
}

// Keep the two Cargo targets separate: cargo-ndk copies libappine.so after Cargo unlocks it.
// Debug and verification builds use the test-hooks build; the Porthole app ships the plain one.
tasks.register<BuildAppine>("buildAppine") {
    features.set(listOf("test-hooks", "borrow-check"))
    cargoTarget.set("target/android")
    libraries.set(layout.buildDirectory.dir("generated/appine/jniLibs"))
}
tasks.register<BuildAppine>("buildPortholeAppine") {
    features.set(emptyList())
    cargoTarget.set("target/porthole-android")
    libraries.set(layout.buildDirectory.dir("generated/portholeAppine/jniLibs"))
}
