# Conflux Remote

The side of Conflux you sit at. A remote connects to the [nodes](../node/README.md) of several PCs, shows their screens and sends them the input of a mouse and a keyboard. There is one for each of two platforms:

| Folder | What it is |
|---|---|
| [android](android/README.md) | **Remote Android**, for a phone: its screen, the accessibility service and the start-up |
| [horizon-os](horizon-os/README.md) | **Remote Horizon OS**, for the Quest 3, built with Meta Spatial SDK |
| `shared` | What the two have in common: the protocols, `SecureLink`, which opens every connection inside TLS and pairs, `InputLink`, `VideoLink`, `AudioLink`, `RemoteLog`, `NodeInfo`, `Pcs`, `KeyForwarder` with `KeyTracker`, and `CaptureView`. Its unit tests are there too |

## Building

The three folders are modules of one Gradle project, which is this folder. The [node for Android](../node/android/README.md) is a fourth, `node-android`, because it uses the shared module. It needs the Android SDK with the `android-37.2` platform and JDK 17 or newer. From a terminal you can use the JDK bundled with Android Studio:

```powershell
$env:JAVA_HOME = "$env:ProgramFiles\Android\Android Studio\jbr"; .\gradlew.bat assembleDebug
```

This builds both remotes and the node for Android, and `:android:assembleDebug`, `:horizon-os:assembleDebug` or `:node-android:assembleDebug` one of them. In Android Studio, open the `remote` folder and choose `Build > Generate App Bundles or APKs > Generate APKs`.

To have every build copy the APKs somewhere else, for example to a folder synced to the phone, add `apk.copy.dir=<folder>` to `local.properties`. A copy is named after the app and its version, as `conflux-remote-android-v0.2.4.apk`, so a new version does not replace the one before, and old ones stay until they are deleted by hand. Two builds of the same version do replace each other. The APK of Remote Horizon OS goes to the folder named by `horizon-os.apk.copy.dir`, and to that of Remote Android when there is no such line. That of the node for Android goes to `node-android.apk.copy.dir`. Backslashes and colons in the path are written with a backslash in front, as in `sdk.dir`.

Tool versions: Android Gradle Plugin 9.5.2 with built-in Kotlin support, Gradle 9.6.0, `compileSdk` 37.2.
