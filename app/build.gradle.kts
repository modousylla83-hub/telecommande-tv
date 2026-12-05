plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.chifahi.telecommande"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.chifahi.telecommande"
        minSdk = 30
        targetSdk = 35
        versionCode = (System.getenv("GITHUB_RUN_NUMBER") ?: "1").toInt()
        versionName = "1." + (System.getenv("GITHUB_RUN_NUMBER") ?: "0")
    }

    signingConfigs {
        create("telecommande") {
            storeFile = file("telecommande.keystore")
            storePassword = "telecom123"
            keyAlias = "telecommande"
            keyPassword = "telecom123"
        }
    }

    buildTypes {
        getByName("debug") { signingConfig = signingConfigs.getByName("telecommande") }
        getByName("release") {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("telecommande")
        }
    }

    packaging {
        resources {
            excludes += setOf(
                "META-INF/versions/9/OSGI-INF/MANIFEST.MF",
                "META-INF/DEPENDENCIES", "META-INF/LICENSE*", "META-INF/NOTICE*"
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}

dependencies {
    implementation("com.github.MuntashirAkon:libadb-android:3.1.1")
    implementation("org.conscrypt:conscrypt-android:2.5.3")
    implementation("org.bouncycastle:bcpkix-jdk15to18:1.81")
}
