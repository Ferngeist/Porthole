plugins { id("com.android.library") }

android {
    namespace = "com.tamimarafat.porthole.api"
    compileSdk = 37
    compileSdkMinor = 1
    defaultConfig { minSdk = 30 }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}
