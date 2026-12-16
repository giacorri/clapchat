rootProject.name = "clapchat"

pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositories {
        google()
        mavenCentral()
    }
}

include(":shared", ":server")
// The server image builds without an Android SDK (see server/Dockerfile).
if (providers.gradleProperty("clapchat.serverOnly").orNull != "true") include(":composeApp")
