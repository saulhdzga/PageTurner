plugins {
    id("com.android.application")
}

android {
    namespace = "dev.pageturner.app"
    compileSdk = 34

    defaultConfig {
        applicationId = "dev.pageturner.app"
        minSdk = 24
        targetSdk = 34
        versionCode = 1
        versionName = "0.1"
    }

    buildTypes {
        debug {
            // Pinned so repeated builds share one signature; otherwise every
            // container build generates a new debug key and adb refuses the
            // upgrade with INSTALL_FAILED_UPDATE_INCOMPATIBLE.
            signingConfig = signingConfigs.getByName("debug")
        }
        release {
            isMinifyEnabled = false
        }
    }

    signingConfigs {
        getByName("debug") {
            storeFile = rootProject.file("keystore/debug.keystore")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    implementation(project(":core"))
    implementation(project(":band"))
    // Only for FileProvider: the screenshot viewer needs a granted content://
    // URI, and file:// is rejected by the platform on API 24+.
    implementation("androidx.core:core:1.12.0")
}
