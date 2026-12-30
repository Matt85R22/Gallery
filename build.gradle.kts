plugins {
    alias(libs.plugins.android).apply(false)
    alias(libs.plugins.ksp).apply(false)
    alias(libs.plugins.detekt).apply(false)
}

// Built-in Kotlin (AGP 9 ships KGP 2.2.10): avif-coder 3.0.2 needs metadata >= 2.4,
// so align the built-in Kotlin to the catalog version (reads 2.4 metadata fine).
buildscript {
    dependencies {
        classpath(libs.kotlin.gradle.plugin)
    }
}
