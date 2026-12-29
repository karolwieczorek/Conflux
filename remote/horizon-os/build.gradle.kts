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
    // The app was called Conflux Quest. Its id and its package keep the old word
    // for the reason given in the build file of Remote Android.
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
        // Every remote has the version that remote/gradle.properties holds.
        versionCode = providers.gradleProperty("conflux.remote.versionCode").get().toInt()
        versionName = providers.gradleProperty("conflux.remote.version").get()

        // The PC joined on the first start, so that the first test needs no
        // typing in the headset. It comes from local.properties, because an
        // address of one network does not belong in the repository.
        buildConfigField("String", "DEFAULT_PC", "\"${localProperties.getProperty("horizon-os.default.pc", "")}\"")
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

// Copies the debug APK after each build to the folder named by
// horizon-os.apk.copy.dir in local.properties, under a name that carries the
// version, so that a new version does not replace the one before. Without
// that property it goes to the folder of Remote Android, apk.copy.dir.
val apkCopyDir: String? =
    localProperties.getProperty("horizon-os.apk.copy.dir") ?: localProperties.getProperty("apk.copy.dir")

if (!apkCopyDir.isNullOrBlank()) {
    val copyDebugApk = tasks.register<Copy>("copyDebugApk") {
        from(layout.buildDirectory.file("outputs/apk/debug/horizon-os-debug.apk"))
        into(apkCopyDir)
        rename { "conflux-remote-horizon-os-v${android.defaultConfig.versionName}.apk" }
    }
    tasks.configureEach {
        if (name == "assembleDebug") finalizedBy(copyDebugApk)
    }
}
