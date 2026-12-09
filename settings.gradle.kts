pluginManagement {
    repositories {
        google()
        gradlePluginPortal()
        mavenCentral()
    }
}

dependencyResolutionManagement {
    repositories {
        google()
        mavenCentral()
    }
}

rootProject.name = "MeetingCatcher"

// Pure Kotlin/JVM: no Android dependency, so it is unit-testable on the desktop.
include(":parser")
include(":app")
