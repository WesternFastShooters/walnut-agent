pluginManagement {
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
        // libadb-android (background virtual display self-ADB path) is published on JitPack.
        maven { url = uri("https://jitpack.io") }
    }
}

rootProject.name = "walnut-agent-android"
include(":app")
