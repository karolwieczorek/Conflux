import java.util.Properties

plugins {
    id("com.android.application")
}

android {
    // The app was called Conflux Mouse Probe. Android knows an app by its id and
    // a service by its class, so both keep the old word: with a new one this
    // would be another app, to be installed and paired from the start.
    namespace = "hypnagogia.conflux.mouseprobe"
    compileSdk {
        version = release(37) { minorApiLevel = 2 }
    }

    defaultConfig {
        applicationId = "hypnagogia.conflux.mouseprobe"
        // TLS 1.3, which every connection uses, exists since API 29.
        minSdk = 29
        targetSdk = 37
        // Every remote has the version that remote/gradle.properties holds.
        versionCode = providers.gradleProperty("conflux.remote.versionCode").get().toInt()
        versionName = providers.gradleProperty("conflux.remote.version").get()
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    implementation(project(":shared"))
}

// Copies the debug APK after each build to the folder named by apk.copy.dir in
// local.properties, for example a folder synced to the phone. The copy carries
// the version in its name, so that a new version does not replace the one
// before. Without the property nothing is copied.
val apkCopyDir: String? = rootProject.file("local.properties")
    .takeIf { it.exists() }
    ?.inputStream()
    ?.use { stream -> Properties().apply { load(stream) } }
    ?.getProperty("apk.copy.dir")

if (!apkCopyDir.isNullOrBlank()) {
    val copyDebugApk = tasks.register<Copy>("copyDebugApk") {
        from(layout.buildDirectory.file("outputs/apk/debug/android-debug.apk"))
        into(apkCopyDir)
        rename { "conflux-remote-android-v${android.defaultConfig.versionName}.apk" }
    }
    tasks.configureEach {
        if (name == "assembleDebug") finalizedBy(copyDebugApk)
    }
}
