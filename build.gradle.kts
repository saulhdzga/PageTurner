// AGP pinned to a version compatible with Gradle 8.9 (the toolchain baked into
// the pageturner-build image on the lab).
plugins {
    id("com.android.application") version "8.5.2" apply false
    id("com.android.library") version "8.5.2" apply false
    // Pinned here, applied by :core only. Kotlin 1.9.24 is the last 1.9 release
    // and pairs with AGP 8.5.x on JDK 17 bytecode.
    id("org.jetbrains.kotlin.android") version "1.9.24" apply false
}
