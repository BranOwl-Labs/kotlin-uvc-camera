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
    }
}

rootProject.name = "kotlin-uvc-camera"
include(":lib")

val siblingIso = file("../android-usb-iso/android")
if (siblingIso.exists() && !file("lib/libs/android-usb-iso-0.1.0.aar").exists()) {
    includeBuild(siblingIso) {
        dependencySubstitution {
            substitute(module("dev.branowl:android-usb-iso")).using(project(":lib"))
        }
    }
}
