import org.gradle.api.tasks.Sync
import org.gradle.process.ExecOperations
import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

val native = evaluationDependsOn(":native")
val vendor = rootProject.layout.projectDirectory.dir("vendor/appine")

// Release signing stays out of Git: keystore.properties in the repo root (gitignored) or
// PORTHOLE_KEYSTORE_FILE, PORTHOLE_KEYSTORE_PASSWORD, PORTHOLE_KEY_ALIAS, PORTHOLE_KEY_PASSWORD.
val keystoreProperties =
    rootProject
        .file("keystore.properties")
        .takeIf { it.isFile }
        ?.let { file ->
            Properties().apply { file.inputStream().use { stream -> load(stream) } }
        }
val releaseSigningValue = { key: String, env: String ->
    keystoreProperties?.getProperty(key) ?: System.getenv(env)
}
val releaseStoreFile = releaseSigningValue("storeFile", "PORTHOLE_KEYSTORE_FILE")
val releaseStorePassword = releaseSigningValue("storePassword", "PORTHOLE_KEYSTORE_PASSWORD")
val releaseKeyAlias = releaseSigningValue("keyAlias", "PORTHOLE_KEY_ALIAS")
val releaseKeyPassword = releaseSigningValue("keyPassword", "PORTHOLE_KEY_PASSWORD")
val releaseSigningConfigured =
    listOf(releaseStoreFile, releaseStorePassword, releaseKeyAlias, releaseKeyPassword)
        .all { !it.isNullOrBlank() }
val unsignedReleaseRequested =
    providers.gradleProperty("porthole.unsignedRelease").orNull == "true"
if (!unsignedReleaseRequested) {
    gradle.taskGraph.whenReady {
        val packagesRelease =
            allTasks.any { it.path == ":app:packageRelease" || it.path == ":app:bundleRelease" }
        if (packagesRelease && !releaseSigningConfigured) {
            throw GradleException(
                "Release signing is not configured. Add keystore.properties to the repository " +
                    "root (storeFile, storePassword, keyAlias, keyPassword) or set " +
                    "PORTHOLE_KEYSTORE_FILE, PORTHOLE_KEYSTORE_PASSWORD, PORTHOLE_KEY_ALIAS " +
                    "and PORTHOLE_KEY_PASSWORD; pass -Pporthole.unsignedRelease=true for an " +
                    "unsigned inspection build.",
            )
        }
    }
}
if (releaseSigningConfigured) {
    require(rootProject.file(releaseStoreFile!!).isFile) {
        "Release keystore not found: $releaseStoreFile (set storeFile in keystore.properties " +
            "or PORTHOLE_KEYSTORE_FILE)"
    }
}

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
        versionCode = 3
        versionName = "0.2.1"
        ndk.abiFilters += "arm64-v8a"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    signingConfigs {
        if (releaseSigningConfigured) {
            create("release") {
                storeFile = rootProject.file(releaseStoreFile!!)
                storePassword = releaseStorePassword
                keyAlias = releaseKeyAlias
                keyPassword = releaseKeyPassword
            }
        }
    }
    buildTypes {
        release {
            if (releaseSigningConfigured) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
    }

    buildFeatures {
        buildConfig = true
        compose = true
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    sourceSets {
        // Package fixtures shared by the JVM tests and the device tests.
        for (name in listOf("test", "androidTest")) {
            getByName(name) {
                kotlin.srcDir("src/sharedTest/java")
                java.srcDir("src/sharedTest/java")
            }
        }
    }
    packaging.jniLibs.useLegacyPackaging = false
}

dependencies {
    implementation(project(":porthole-api"))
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
    androidTestImplementation("androidx.test.uiautomator:uiautomator:2.3.0")
    testImplementation("junit:junit:4.13.2")
}

abstract class StagePortholeFiles : Sync() {
    @get:OutputDirectory
    abstract val directory: DirectoryProperty

    init {
        into(directory)
    }
}

/** Fetches the Debian rootfs and lists its packages; the script checks it against its sha256 pin. */
abstract class FetchSeed : DefaultTask() {
    @get:InputFile
    abstract val script: RegularFileProperty

    @get:OutputDirectory
    abstract val directory: DirectoryProperty

    @get:Inject
    abstract val exec: ExecOperations

    @TaskAction
    fun fetch() {
        exec.exec { commandLine("sh", script.get().asFile, directory.get().asFile) }
    }
}

val seed =
    tasks.register<FetchSeed>("fetchSeed") {
        script.set(rootProject.file("scripts/fetch-seed"))
        directory.set(layout.buildDirectory.dir("seed"))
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
val debugLibraries =
    tasks.register<StagePortholeFiles>("stagePortholeDebugJni") {
        from(native.tasks.named("buildAppine"))
        directory.set(layout.buildDirectory.dir("generated/portholeDebugJni"))
    }
val assets =
    tasks.register<StagePortholeFiles>("stagePortholeAssets") {
        from(seed)
        from(vendor.dir("android/app/src/main/assets/notices")) {
            into("notices")
            // The app shows no notice index, and the seed is Debian, not Alpine.
            exclude("alpine.html", "index.json")
        }
        from(rootProject.file("LICENSE")) {
            into("notices")
            rename { "porthole-license.txt" }
        }
        directory.set(layout.buildDirectory.dir("generated/portholeAssets"))
    }

androidComponents {
    onVariants { variant ->
        variant.sources.kotlin!!.addGeneratedSourceDirectory(nativeApi, StagePortholeFiles::directory)
        val jni = if (variant.buildType == "debug") debugLibraries else libraries
        variant.sources.jniLibs!!.addGeneratedSourceDirectory(jni, StagePortholeFiles::directory)
        variant.sources.assets!!.addGeneratedSourceDirectory(assets, StagePortholeFiles::directory)
    }
}
