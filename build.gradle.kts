plugins {
    id("com.android.application") version "9.1.1" apply false
    // AGP 9 bringt Kotlin mit; nur das Compose-Plugin kommt dazu, auf dieselbe Kotlin-Version festgelegt.
    id("org.jetbrains.kotlin.plugin.compose") version "2.2.10" apply false
}
