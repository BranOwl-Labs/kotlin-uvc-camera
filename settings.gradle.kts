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

val siblingIso = listOf(file("../android-usb-iso/android"), file("_deps/android-usb-iso/android"))
    .firstOrNull { it.exists() }
if (siblingIso != null && !file("lib/libs/android-usb-iso-0.1.0.aar").exists()) {
    includeBuild(siblingIso) {
        dependencySubstitution {
            substitute(module("dev.branowl:android-usb-iso")).using(project(":lib"))
        }
    }
}
