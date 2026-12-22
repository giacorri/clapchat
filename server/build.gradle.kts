plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
    application
}

group = "app.clapchat"
version = providers.gradleProperty("clapchatVersion").getOrElse("0.2.0")

kotlin { jvmToolchain(21) }

application {
    mainClass.set("app.clapchat.server.MainKt")
    applicationName = "clapchat-server"
}

dependencies {
    implementation(project(":shared"))
    implementation(libs.ktor.server.core)
    implementation(libs.ktor.server.netty)
    implementation(libs.ktor.server.content.negotiation)
    implementation(libs.ktor.server.auth)
    implementation(libs.ktor.server.status.pages)
    implementation(libs.ktor.server.partial.content)
    implementation(libs.ktor.server.auto.head)
    implementation(libs.ktor.server.call.logging)
    implementation(libs.ktor.serialization.json)
    implementation(libs.ktor.client.cio)
    implementation(libs.ktor.client.content.negotiation)
    implementation(libs.zxing.core)
    implementation(libs.logback)

    testImplementation(kotlin("test"))
    testImplementation(libs.ktor.server.test.host)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.ktor.client.mock)
}

// The Python helper ships inside the server; ToolService writes it out at startup.
tasks.processResources {
    from("tools/clapchat_ai.py") { into("clapchat") }
    from(rootProject.file("composeApp/src/commonMain/composeResources/font")) { into("clapchat/fonts") }
    from(rootProject.file("composeApp/src/commonMain/composeResources/files/font-licenses")) { into("clapchat/font-licenses") }
}

tasks.test {
    useJUnitPlatform()
    // The tests run this machine's ffmpeg, Python and espeak-ng, which Gradle does not see: a pass elsewhere says nothing here.
    outputs.doNotCacheIf("runs the programs of this machine") { true }
    // Server tools tests run the Python helper: server/tools/setup-venv.sh makes the venv they use by default.
    val venvPython = file("tools/.venv/bin/python")
    environment("CLAPCHAT_PYTHON", System.getenv("CLAPCHAT_PYTHON") ?: if (venvPython.exists()) venvPython.absolutePath else "python3")
    environment("CLAPCHAT_WHISPER_MODEL", System.getenv("CLAPCHAT_WHISPER_MODEL") ?: "tiny")
    // The end-to-end export test runs only when pointed at a real backend (see docs/TESTING.md).
    environment("CLAPCHAT_E2E", System.getenv("CLAPCHAT_E2E") ?: "")
    if (System.getenv("CLAPCHAT_FAST_E2E") == "1") testLogging.showStandardStreams = true
    // A failure on another machine has to say what it saw.
    testLogging.exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
}

tasks.jar {
    manifest { attributes("Implementation-Version" to version.toString()) }
}
