import java.util.Properties

plugins {
    id("com.android.application")
}

// Every node has the version that node/Cargo.toml holds, whatever its platform.
// The first line that starts with "version" is the one of the package.
val nodeVersion: String = providers.fileContents(layout.projectDirectory.file("../Cargo.toml")).asText.get()
    .lineSequence()
    .first { it.startsWith("version") }
    .substringAfter('"').substringBefore('"')

android {
    namespace = "hypnagogia.conflux.node"
    compileSdk {
        version = release(37) { minorApiLevel = 2 }
    }

    defaultConfig {
        applicationId = "hypnagogia.conflux.node"
        // TLS 1.3, which every connection uses, exists since API 29.
        minSdk = 29
        // From 37 on, Android 17 lets an app take connections from the local
        // network only after it asked the user for ACCESS_LOCAL_NETWORK.
        targetSdk = 36
        versionName = nodeVersion
        // Android tells a newer build by this number. It is made from the
        // version, so that there is no second number to keep: 0.2.4 is 2004.
        versionCode = nodeVersion.split('.').fold(0) { code, part -> code * 1_000 + part.toInt() }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    // The keys the tests of the remotes use, for a device and for a node.
    sourceSets.getByName("test").resources.srcDir(rootProject.file("shared/src/test/resources"))
}

dependencies {
    // The code of pairing, and the key of this device in the key store of Android.
    implementation(project(":shared"))
    testImplementation("junit:junit:4.13.2")
}

// Copies the debug APK after each build to the folder named by
// node-android.apk.copy.dir in remote/local.properties, as the builds of the
// remotes do. Without the property nothing is copied.
val apkCopyDir: String? = rootProject.file("local.properties")
    .takeIf { it.exists() }
    ?.inputStream()
    ?.use { stream -> Properties().apply { load(stream) } }
    ?.getProperty("node-android.apk.copy.dir")

if (!apkCopyDir.isNullOrBlank()) {
    val copyDebugApk = tasks.register<Copy>("copyDebugApk") {
        from(layout.buildDirectory.file("outputs/apk/debug/node-android-debug.apk"))
        into(apkCopyDir)
        rename { "conflux-node-android-v$nodeVersion.apk" }
    }
    tasks.configureEach {
        if (name == "assembleDebug") finalizedBy(copyDebugApk)
    }
}
