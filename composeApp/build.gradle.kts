import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.android.application)
    alias(libs.plugins.compose.multiplatform)
    alias(libs.plugins.compose.compiler)
}

kotlin {
    jvmToolchain(21)
    androidTarget { compilerOptions { jvmTarget.set(JvmTarget.JVM_17) } }
    // The iOS app links this framework; building it needs a Mac (see iosApp/README.md).
    listOf(iosX64(), iosArm64(), iosSimulatorArm64()).forEach {
        it.binaries.framework { baseName = "ClapchatApp"; isStatic = true }
    }

    sourceSets {
        commonMain.dependencies {
            implementation(project(":shared"))
            implementation(compose.runtime)
            implementation(compose.foundation)
            implementation(compose.material3)
            implementation(compose.ui)
            implementation(compose.components.resources)
            implementation(libs.lifecycle.runtime.compose)
            implementation(libs.compose.ui.backhandler)
        }
        commonTest.dependencies { implementation(kotlin("test")) }
        androidMain.dependencies {
            implementation(libs.activity.compose)
            implementation(libs.core.ktx)
            implementation(libs.core.splashscreen)
            implementation(libs.kotlinx.coroutines.android)
            implementation(libs.media3.exoplayer)
            implementation(libs.media3.ui)
            implementation(libs.work.runtime)
            implementation(libs.zxing.embedded)
            implementation(libs.metrics.performance)
            implementation(libs.ktor.client.okhttp)
        }
    }
}

// Release signing comes from the environment (see docs/RELEASING.md); nothing secret lives in the repo.
val keystore = providers.environmentVariable("APK_KEYSTORE")
val versionCodeEnv = providers.environmentVariable("APK_VERSION_CODE").map { it.toInt() }
val versionNameEnv = providers.environmentVariable("APK_VERSION_NAME")

android {
    namespace = "app.clapchat"
    compileSdk = 36

    defaultConfig {
        applicationId = "app.clapchat"
        minSdk = 26
        targetSdk = 36
        versionCode = versionCodeEnv.getOrElse(3)
        versionName = versionNameEnv.getOrElse("0.2.0")
    }

    signingConfigs {
        if (keystore.isPresent) create("release") {
            storeFile = file(keystore.get())
            storePassword = providers.environmentVariable("APK_KEYSTORE_PASSWORD").get()
            keyAlias = providers.environmentVariable("APK_KEY_ALIAS").getOrElse("clapchat")
            keyPassword = providers.environmentVariable("APK_KEYSTORE_PASSWORD").get()
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.findByName("release")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    packaging { resources { excludes += setOf("/META-INF/{AL2.0,LGPL2.1}", "/META-INF/INDEX.LIST", "/META-INF/io.netty.versions.properties") } }
}

compose.resources {
    publicResClass = false
    packageOfResClass = "app.clapchat.app.generated"
}
