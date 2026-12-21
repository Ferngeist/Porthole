plugins { id("com.android.application") }

android {
    namespace = "com.tamimarafat.porthole.client"
    compileSdk = 37
    compileSdkMinor = 1
    buildToolsVersion = "37.0.0"

    defaultConfig {
        applicationId = "com.tamimarafat.porthole.client"
        minSdk = 30
        targetSdk = 37
        versionCode = 1
        versionName = "1"
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    implementation(project(":porthole-api"))
    implementation("androidx.activity:activity:1.13.0")
}
