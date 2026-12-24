pluginManagement {
    val androidPluginVersion = "8.13.2"
    val kotlinPluginVersion = "2.2.21"

    plugins {
        id("com.android.application") version androidPluginVersion
        id("org.jetbrains.kotlin.android") version kotlinPluginVersion
    }

    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
    }
}

rootProject.name = "AlertHub"
include(":app")
