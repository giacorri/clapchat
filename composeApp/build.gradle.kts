import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.android.application)
    alias(libs.plugins.compose.multiplatform)
    alias(libs.plugins.compose.compiler)
    alias(libs.plugins.roborazzi)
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
            implementation(libs.atomicfu)
        }
        commonTest.dependencies { implementation(kotlin("test")) }
        // UI tests run on the JVM under Robolectric: Compose Multiplatform on Android is Jetpack Compose,
        // so the androidx test APIs drive the real composables (see docs/TESTING.md).
        val androidUnitTest by getting {
            dependencies {
                implementation(libs.compose.ui.test.junit4)
                implementation(libs.robolectric)
                implementation(libs.roborazzi)
                implementation(libs.roborazzi.compose)
                implementation(libs.roborazzi.junit.rule)
                implementation(libs.androidx.test.junit)
                implementation(libs.ktor.client.mock)
                implementation(libs.kotlinx.coroutines.test)
            }
        }
        val androidInstrumentedTest by getting {
            dependencies {
                implementation(libs.androidx.test.junit)
                implementation(libs.androidx.test.runner)
                implementation(libs.junit)
                implementation(kotlin("test"))
            }
        }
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
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    testOptions {
        unitTests {
            // Robolectric reads the merged manifest and the Compose resources packed as assets.
            isIncludeAndroidResources = true
            all {
                it.systemProperty("robolectric.graphicsMode", "NATIVE")
                it.systemProperty("robolectric.pixelCopyRenderMode", "hardware")
                it.maxHeapSize = "2g"
            }
        }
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

dependencies {
    // The activity createComposeRule starts; debug builds only, never in a release.
    debugImplementation(libs.compose.ui.test.manifest)
}

compose.resources {
    publicResClass = false
    packageOfResClass = "app.clapchat.app.generated"
}

// Screenshot goldens are committed next to the tests that make them.
roborazzi {
    outputDir.set(file("src/androidUnitTest/screenshots"))
}

// FeatureMapTraceTest reads the feature map and every module's test sources as plain files: declared
// here so a change to either reruns the unit tests instead of coming back from the build cache.
tasks.withType<Test>().configureEach {
    inputs.file(rootProject.file("docs/FEATURE-MAP.md")).withPropertyName("featureMap").withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.files(rootProject.fileTree(rootProject.projectDir) { include("*/src/*Test/**/*.kt", "*/src/test/**/*.kt") })
        .withPropertyName("testSources").withPathSensitivity(PathSensitivity.RELATIVE)
}
