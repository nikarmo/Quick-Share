plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val ciRunNumber = System.getenv("GITHUB_RUN_NUMBER")?.toIntOrNull() ?: 1
val appVersionCode = System.getenv("APP_VERSION_CODE")?.toIntOrNull() ?: (100 + ciRunNumber)
val appVersionName = System.getenv("APP_VERSION_NAME")?.takeIf { it.isNotBlank() }
    ?: "${rootProject.file("version.txt").readText().trim()}+b$ciRunNumber"

android {
    namespace = "dev.quickapk.receiver"
    compileSdk = 35

    defaultConfig {
        applicationId = "dev.quickapk.receiver"
        minSdk = 21
        targetSdk = 35
        versionCode = appVersionCode
        versionName = appVersionName
    }

    signingConfigs {
        create("persistentDebug") {
            storeFile = file("quickapk-debug.p12")
            storeType = "PKCS12"
            storePassword = System.getenv("QUICKAPK_STORE_PASSWORD") ?: "android"
            keyAlias = System.getenv("QUICKAPK_KEY_ALIAS") ?: "quickapk"
            keyPassword = System.getenv("QUICKAPK_KEY_PASSWORD") ?: "android"
            enableV1Signing = true
            enableV2Signing = true
        }
    }

    buildTypes {
        debug {
            signingConfig = signingConfigs.getByName("persistentDebug")
        }
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("persistentDebug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    testOptions {
        unitTests.isIncludeAndroidResources = true
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("com.google.zxing:core:3.5.3")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.14.1")
}
