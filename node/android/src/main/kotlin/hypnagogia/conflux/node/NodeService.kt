package hypnagogia.conflux.node

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.os.IBinder

/** Keeps the node running while other apps are on the screen. */
class NodeService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        // Android wants the notification within seconds, whatever comes of the start.
        startForeground(NOTIFICATION, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        if (!Node.start()) stopSelf()
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        Node.stop()
        super.onDestroy()
    }

    private fun notification(): Notification {
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, "Node", NotificationManager.IMPORTANCE_LOW),
        )
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE,
        )
        val stop = PendingIntent.getService(this, 0, intent(this, ACTION_STOP), PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_upload_done)
            .setContentTitle("Conflux Node is running")
            .setContentText("Paired devices can connect to this phone")
            .setContentIntent(open)
            .addAction(
                Notification.Action.Builder(null as Icon?, "Stop", stop).build(),
            )
            .setOngoing(true)
            .build()
    }

    companion object {
        private const val ACTION_START = "start"
        private const val ACTION_STOP = "stop"
        private const val CHANNEL = "node"
        private const val NOTIFICATION = 1

        fun start(context: Context) {
            context.startForegroundService(intent(context, ACTION_START))
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, NodeService::class.java))
        }

        private fun intent(context: Context, action: String) =
            Intent(context, NodeService::class.java).setAction(action)
    }
}
