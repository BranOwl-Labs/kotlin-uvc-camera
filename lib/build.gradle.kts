plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "dev.branowl.uvc"
    compileSdk = 35

    defaultConfig {
        minSdk = 26
        consumerProguardFiles("consumer-rules.pro")
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }
}

dependencies {
    val siblingIsoAar = file("libs/android-usb-iso-0.1.0.aar")
    if (siblingIsoAar.exists()) {
        api(files(siblingIsoAar))
    } else {
        api("dev.branowl:android-usb-iso:0.1.0")
    }

    testImplementation("junit:junit:4.13.2")
}
