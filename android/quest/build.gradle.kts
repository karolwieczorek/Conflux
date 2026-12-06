import java.util.Properties

plugins {
    id("com.android.application")
}

// The version of Meta Spatial SDK. The app reports it in its SESSION line.
val spatialSdk = "0.15.0"

val localProperties = Properties().apply {
    rootProject.file("local.properties").takeIf { it.exists() }?.inputStream()?.use { load(it) }
}

android {
    namespace = "hypnagogia.conflux.quest"
    compileSdk {
        version = release(37) { minorApiLevel = 2 }
    }

    defaultConfig {
        applicationId = "hypnagogia.conflux.quest"
        // Horizon OS on the Quest 3 is Android 14, and the samples of Spatial
        // SDK set both numbers to 34.
        minSdk = 34
        targetSdk = 34
        // The scheme is described in docs/versioning.md.
        versionCode = 10
        versionName = "0.2.0"

        // The PC joined on the first start, so that the first test needs no
        // typing in the headset. It comes from local.properties, because an
        // address of one network does not belong in the repository.
        buildConfigField("String", "DEFAULT_PC", "\"${localProperties.getProperty("quest.default.pc", "")}\"")
        buildConfigField("String", "SPATIAL_SDK", "\"$spatialSdk\"")

        ndk { abiFilters += "arm64-v8a" }
    }

    buildFeatures {
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    packaging { resources.excludes.add("META-INF/LICENSE") }
}

dependencies {
    implementation(project(":shared"))
    implementation("com.meta.spatial:meta-spatial-sdk:$spatialSdk")
    implementation("com.meta.spatial:meta-spatial-sdk-toolkit:$spatialSdk")
    implementation("com.meta.spatial:meta-spatial-sdk-vr:$spatialSdk")
    testImplementation("junit:junit:4.13.2")
}

// Copies the debug APK after each build to the folder named by apk.copy.dir in
// local.properties, under a name of its own, next to the APK of the phone app.
val apkCopyDir: String? = localProperties.getProperty("apk.copy.dir")

if (!apkCopyDir.isNullOrBlank()) {
    val copyDebugApk = tasks.register<Copy>("copyDebugApk") {
        from(layout.buildDirectory.file("outputs/apk/debug/quest-debug.apk"))
        into(apkCopyDir)
        rename { "conflux-quest-debug.apk" }
    }
    tasks.configureEach {
        if (name == "assembleDebug") finalizedBy(copyDebugApk)
    }
}
