package hypnagogia.conflux.node

import android.app.ActivityManager
import android.app.Application
import android.os.Build
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class NodeApp : Application() {

    override fun onCreate() {
        super.onCreate()
        NodeLog.open(File(filesDir, "node-log.txt"))

        val previousHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            NodeLog.crash(thread, error)
            previousHandler?.uncaughtException(thread, error)
        }

        val installed = packageManager.getPackageInfo(packageName, 0)
        val version = installed.versionName ?: "?"
        NodeLog.log(
            "SESSION",
            "start node=$version installed=\"${time(installed.lastUpdateTime)}\" " +
                "manufacturer=\"${Build.MANUFACTURER}\" model=\"${Build.MODEL}\" " +
                "android=${Build.VERSION.RELEASE} sdk=${Build.VERSION.SDK_INT} build=\"${Build.DISPLAY}\"",
        )
        logLastExits()
        Node.init(this, version)
    }

    /**
     * Says how the app ended before. That is the only trace of an end the app
     * did not see coming, such as a crash in native code or the system making
     * room.
     */
    private fun logLastExits() {
        if (Build.VERSION.SDK_INT < 30) return
        val manager = getSystemService(ActivityManager::class.java)
        for (exit in manager.getHistoricalProcessExitReasons(null, 0, 3)) {
            NodeLog.log(
                "EXIT",
                "at=\"${time(exit.timestamp)}\" reason=${exit.reason} status=${exit.status} " +
                    "importance=${exit.importance} description=\"${exit.description}\"",
            )
        }
    }

    private fun time(ms: Long) = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.ROOT).format(Date(ms))
}
