package hypnagogia.conflux.mouseprobe


import hypnagogia.conflux.shared.Pcs
import hypnagogia.conflux.shared.Protection
import hypnagogia.conflux.shared.RemoteLog
import android.app.Application
import android.os.Build

class RemoteApp : Application() {

    override fun onCreate() {
        super.onCreate()
        RemoteLog.init(this)

        val previousHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            RemoteLog.recordCrash(thread, error)
            previousHandler?.uncaughtException(thread, error)
        }

        version = packageManager.getPackageInfo(packageName, 0).versionName ?: "?"
        RemoteLog.log(
            "SESSION",
            "start app=$version manufacturer=\"${Build.MANUFACTURER}\" model=\"${Build.MODEL}\" " +
                "android=${Build.VERSION.RELEASE} sdk=${Build.VERSION.SDK_INT}",
        )

        // The key of this device has to be there before the first connection.
        Protection.init(this, version, client = "phone", kind = "Remote Android")

        // Joins the PCs that were joined when the app was last used.
        Pcs.init(getSharedPreferences(PREFS, MODE_PRIVATE))
    }

    companion object {
        /** From the time the app was called Mouse Probe. Another name would lose the settings. */
        const val PREFS = "probe"
        const val KEY_IMAGE_ENABLED = "image_enabled"
        const val KEY_PREVIEWS_ENABLED = "previews_enabled"

        /** The version of this app, without the `v` it is written with. */
        var version = "?"
            private set
    }
}
