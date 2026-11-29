plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val buildNumber = (System.getenv("GITHUB_RUN_NUMBER") ?: "1").toInt()

android {
    namespace = "ua.obdlogger"
    compileSdk = 34

    defaultConfig {
        applicationId = "ua.obdlogger"
        minSdk = 29
        targetSdk = 34
        versionCode = buildNumber
        versionName = "0.1.$buildNumber"
    }

    // Постійний ключ, щоб нові збірки ставились поверх старих без видалення.
    signingConfigs {
        getByName("debug") {
            storeFile = file("../keystore/obdlogger.jks")
            storePassword = "obdlogger"
            keyAlias = "obdlogger"
            keyPassword = "obdlogger"
        }
    }
    buildTypes {
        getByName("debug") {
            signingConfig = signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
}
