// Sideload-only bridge to Apple's MusicKit for Android (MediaPlayback + MusicKitAuth AARs).
// Lives outside the Light tool module: it needs Apple's native libraries, an Android Context
// and its own playback service, none of which a Light SDK tool may use. The AARs are Apple's
// and not redistributable: copy them into libs/ from Apple's "Android MusicKit" 1.1.4 download.
plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
}

android {
    namespace = "io.github.sevgjan.jukebox.musickit"
    compileSdk = rootProject.ext["compileSdk"] as Int
    defaultConfig {
        minSdk = rootProject.ext["minSdk"] as Int
        consumerProguardFiles("consumer-rules.pro")
    }
    compileOptions {
        sourceCompatibility = JavaVersion.toVersion(rootProject.ext["jvmTarget"] as String)
        targetCompatibility = JavaVersion.toVersion(rootProject.ext["jvmTarget"] as String)
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.fromTarget(rootProject.ext["jvmTarget"] as String))
    }
}

dependencies {
    implementation(files("libs/MediaPlayback-release-1.1.4.aar", "libs/MusicKitAuth-release-1.1.5.aar"))
    implementation(libs.kotlinx.coroutines)
}
