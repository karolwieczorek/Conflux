// What Remote Android and Remote Horizon OS have in common: the protocols, the
// connections to a PC, the list of PCs and the handling of keys.
plugins {
    id("com.android.library")
}

android {
    namespace = "hypnagogia.conflux.shared"
    compileSdk {
        version = release(37) { minorApiLevel = 2 }
    }

    defaultConfig {
        // The lowest of the apps that use it: Remote Android.
        minSdk = 29
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    testImplementation("junit:junit:4.13.2")
}
