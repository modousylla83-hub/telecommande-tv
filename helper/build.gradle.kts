plugins { id("com.android.application") }

android {
    namespace = "com.chifahi.boxhelper"
    compileSdk = 35
    defaultConfig {
        applicationId = "com.chifahi.boxhelper"
        minSdk = 30
        targetSdk = 35
        versionCode = 1
        versionName = "1"
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}
