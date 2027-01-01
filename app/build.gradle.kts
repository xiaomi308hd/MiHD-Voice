plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

dependencies {
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
}

android {
    // The app is installed directly (not from Google Play), so the Play targetSdk
    // lint rule must not stop the build.
    lint {
        checkReleaseBuilds = false
        abortOnError = false
        disable += "ExpiredTargetSdkVersion"
    }
    buildTypes {
        getByName("debug") {
            isDebuggable = false
        }
    }

    namespace = "com.mhd.voice"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.mhd.voice"
        minSdk = 23
        targetSdk = 30
        versionCode = 1
        versionName = "1.0.0"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
}
