// OpenVM Android root build script.
// Toolchain pins are in SPEC.md section 2 (AGP 8.7.3, Kotlin 2.0.21, Gradle 8.11.1).

plugins {
    id("com.android.application") version "8.7.3" apply false
    id("org.jetbrains.kotlin.android") version "2.0.21" apply false
    id("org.jetbrains.kotlin.plugin.compose") version "2.0.21" apply false
}
