plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "dev.pageturner.core"
    compileSdk = 34

    defaultConfig {
        minSdk = 24
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    // Kotlin bytecode must match the Java target, or :app's JavaCompile fails
    // with an "inconsistent JVM-target" error.
    kotlinOptions {
        jvmTarget = "17"
    }
}
