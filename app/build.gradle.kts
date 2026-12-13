import org.gradle.api.tasks.Sync
import org.gradle.process.ExecOperations
import java.io.ByteArrayOutputStream

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

val native = evaluationDependsOn(":native")
val vendor = rootProject.layout.projectDirectory.dir("vendor/appine")

android {
    namespace = "io.github.mthli.appine"
    compileSdk = 37
    compileSdkMinor = 1
    buildToolsVersion = "37.0.0"
    ndkVersion = "29.0.14206865"

    defaultConfig {
        applicationId = "com.tamimarafat.porthole"
        minSdk = 30
        targetSdk = 37
        versionCode = 1
        versionName = "0.1"
        ndk.abiFilters += "arm64-v8a"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    buildFeatures {
        buildConfig = true
        compose = true
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    packaging.jniLibs.useLegacyPackaging = false
}

dependencies {
    implementation(platform("androidx.compose:compose-bom:2026.11.01"))
    implementation("androidx.activity:activity-compose:1.13.0")
    implementation("androidx.compose.animation:animation")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material:material-icons-core")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.11.1")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.11.1")

    androidTestImplementation("androidx.test.ext:junit:1.3.0")
    androidTestImplementation("androidx.test:runner:1.7.0")
    testImplementation("junit:junit:4.13.2")
}

abstract class StagePortholeFiles : Sync() {
    @get:OutputDirectory
    abstract val directory: DirectoryProperty

    init {
        into(directory)
    }
}

/** Fetches the Alpine minirootfs; fetch-rootfs checks it (also a cached copy) against its sha256 pin. */
abstract class FetchAlpineSeed : DefaultTask() {
    @get:InputFile
    abstract val script: RegularFileProperty

    @get:OutputFile
    abstract val seed: RegularFileProperty

    @get:Inject
    abstract val exec: ExecOperations

    @TaskAction
    fun fetch() {
        val output = ByteArrayOutputStream()
        val cache = temporaryDir
        exec.exec {
            commandLine("sh", script.get().asFile, "--minirootfs-only", cache)
            standardOutput = output
        }
        val fetched = File(output.toString().lines().last { it.isNotBlank() })
        check(fetched.parentFile == cache) { "fetch-rootfs wrote outside its cache: $fetched" }
        fetched.copyTo(seed.get().asFile, overwrite = true)
    }
}

val seed =
    tasks.register<FetchAlpineSeed>("fetchAlpineSeed") {
        script.set(vendor.file("scripts/fetch-rootfs"))
        seed.set(layout.buildDirectory.file("alpine/rootfs.tgz"))
    }
val nativeApi =
    tasks.register<StagePortholeFiles>("stagePortholeNativeApi") {
        from(native.layout.projectDirectory.dir("kotlin"))
        directory.set(layout.buildDirectory.dir("generated/portholeKotlin"))
    }
val libraries =
    tasks.register<StagePortholeFiles>("stagePortholeJni") {
        from(native.tasks.named("buildPortholeAppine"))
        directory.set(layout.buildDirectory.dir("generated/portholeJni"))
    }
val assets =
    tasks.register<StagePortholeFiles>("stagePortholeAssets") {
        from(seed)
        from(vendor.dir("android/app/src/main/assets/notices")) { into("notices") }
        directory.set(layout.buildDirectory.dir("generated/portholeAssets"))
    }

androidComponents {
    onVariants { variant ->
        variant.sources.kotlin!!.addGeneratedSourceDirectory(nativeApi, StagePortholeFiles::directory)
        variant.sources.jniLibs!!.addGeneratedSourceDirectory(libraries, StagePortholeFiles::directory)
        variant.sources.assets!!.addGeneratedSourceDirectory(assets, StagePortholeFiles::directory)
    }
}
