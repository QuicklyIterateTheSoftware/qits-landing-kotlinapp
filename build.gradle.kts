// The plugins every module uses, resolved once here. org.jetbrains.kotlin.android is never applied
// (AGP 9 compiles Kotlin itself): it is declared only so the Kotlin Gradle plugin AGP runs is the
// catalog's Kotlin, the same version as the Compose compiler and serialization plugins.
plugins {
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.kotlin.android) apply false
    alias(libs.plugins.kotlin.compose) apply false
    alias(libs.plugins.kotlin.serialization) apply false
}
