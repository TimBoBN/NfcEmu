plugins {
    // AGP 9 compiles Kotlin itself (built-in Kotlin), so there's no
    // org.jetbrains.kotlin.android plugin anymore. The Kotlin version it uses is the
    // Kotlin Gradle plugin on the classpath, i.e. the kotlin.jvm version below.
    // Kotlin stays on 2.4.x until Hilt can read 2.5 metadata (2.61 tops out at 2.4).
    id("com.android.application") version "9.5.3" apply false
    id("org.jetbrains.kotlin.jvm") version "2.4.21" apply false
    id("org.jetbrains.kotlin.plugin.compose") version "2.4.21" apply false
    id("com.google.dagger.hilt.android") version "2.61" apply false
    id("org.jetbrains.kotlin.plugin.serialization") version "2.4.21" apply false
    id("com.google.devtools.ksp") version "2.3.16" apply false
}

tasks.register("clean", Delete::class) {
    delete(rootProject.layout.buildDirectory)
}
