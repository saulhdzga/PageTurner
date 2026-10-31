// AGP pinned to a version compatible with Gradle 8.9 (the toolchain baked into
// the pageturner-build image on the lab).
plugins {
    id("com.android.application") version "8.5.2" apply false
    id("com.android.library") version "8.5.2" apply false
}
