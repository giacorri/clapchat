plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.android.library) apply false
}

// The server image builds without an Android SDK: -Pclapchat.serverOnly=true leaves the Android target out.
val withAndroid = providers.gradleProperty("clapchat.serverOnly").orNull != "true"
if (withAndroid) apply(plugin = "com.android.library")

kotlin {
    jvmToolchain(21)
    jvm()
    if (withAndroid) androidTarget()
    // iOS targets compile on macOS hosts only; on Linux they are skipped (kotlin.native.ignoreDisabledTargets).
    iosX64()
    iosArm64()
    iosSimulatorArm64()

    sourceSets {
        commonMain.dependencies {
            api(libs.kotlinx.serialization.json)
            api(libs.kotlinx.coroutines.core)
            api(libs.ktor.client.core)
            implementation(libs.ktor.client.content.negotiation)
            implementation(libs.ktor.serialization.json)
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
            implementation(libs.kotlinx.coroutines.test)
            implementation(libs.ktor.client.mock)
        }
        jvmMain.dependencies { implementation(libs.ktor.client.cio) }
        if (withAndroid) androidMain.dependencies { implementation(libs.ktor.client.okhttp) }
        iosMain.dependencies { implementation(libs.ktor.client.darwin) }
    }
}

if (withAndroid) extensions.configure<com.android.build.gradle.LibraryExtension> {
    namespace = "app.clapchat.shared"
    compileSdk = 36
    defaultConfig { minSdk = 26 }
}
