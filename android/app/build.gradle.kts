import java.util.Properties

plugins {
    id("com.android.application")
}

android {
    namespace = "hypnagogia.conflux.mouseprobe"
    compileSdk {
        version = release(37) { minorApiLevel = 2 }
    }

    defaultConfig {
        applicationId = "hypnagogia.conflux.mouseprobe"
        // Pointer capture exists since API 26.
        minSdk = 26
        targetSdk = 37
        // The scheme is described in docs/versioning.md.
        versionCode = 13
        versionName = "0.1.3"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    testImplementation("junit:junit:4.13.2")
}

// Copies the debug APK after each build to the folder named by apk.copy.dir in
// local.properties, for example a folder synced to the phone. Without the
// property nothing is copied.
val apkCopyDir: String? = rootProject.file("local.properties")
    .takeIf { it.exists() }
    ?.inputStream()
    ?.use { stream -> Properties().apply { load(stream) } }
    ?.getProperty("apk.copy.dir")

if (!apkCopyDir.isNullOrBlank()) {
    val copyDebugApk = tasks.register<Copy>("copyDebugApk") {
        from(layout.buildDirectory.file("outputs/apk/debug/app-debug.apk"))
        into(apkCopyDir)
    }
    tasks.configureEach {
        if (name == "assembleDebug") finalizedBy(copyDebugApk)
    }
}
