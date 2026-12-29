package hypnagogia.conflux.quest

import android.app.Application
import android.os.Build
import hypnagogia.conflux.shared.KeyForwarder
import hypnagogia.conflux.shared.Pcs
import hypnagogia.conflux.shared.Protection
import hypnagogia.conflux.shared.RemoteLog

class RemoteApp : Application() {

    override fun onCreate() {
        super.onCreate()
        RemoteLog.init(this)

        // There is no cable to the headset, so this is the only way an
        // uncaught exception is ever seen. Its record is sent on the next start.
        val previousHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            RemoteLog.recordCrash(thread, error)
            previousHandler?.uncaughtException(thread, error)
        }

        version = packageManager.getPackageInfo(packageName, 0).versionName ?: "?"
        // client=quest tells these sessions from those of Remote Android.
        RemoteLog.log(
            "SESSION",
            "start client=quest app=$version spatial_sdk=${BuildConfig.SPATIAL_SDK} " +
                "manufacturer=\"${Build.MANUFACTURER}\" model=\"${Build.MODEL}\" " +
                "android=${Build.VERSION.RELEASE} sdk=${Build.VERSION.SDK_INT}",
        )

        // The key of this device has to be there before the first connection.
        Protection.init(this, version, client = "quest", kind = "Remote Horizon OS")

        // Joins the PCs that were joined when the app was last used.
        val prefs = getSharedPreferences(PREFS, MODE_PRIVATE)
        RemoteSettings.init(prefs)
        KeyForwarder.windowsKeyStandIn = RemoteSettings.windowsKeyStandIn
        Pcs.init(prefs)

        // On the very first start there is none, and the PC named at build
        // time is joined, so that the first test needs no typing.
        if (!prefs.getBoolean(KEY_DEFAULT_JOINED, false)) {
            prefs.edit().putBoolean(KEY_DEFAULT_JOINED, true).apply()
            val default = RemoteLog.parseEndpoint(BuildConfig.DEFAULT_PC)
            if (default != null && Pcs.list.isEmpty()) {
                RemoteLog.log("SESSION", "first start, joining the default PC $default")
                Pcs.join(default)
            }
        }
    }

    companion object {
        /** From the time the app was called Conflux Quest. Another name would lose the settings. */
        const val PREFS = "quest"
        private const val KEY_DEFAULT_JOINED = "default_pc_joined"

        /** The version of this app, without the `v` it is written with. */
        var version = "?"
            private set
    }
}
