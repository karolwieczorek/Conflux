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
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper

/** Keeps the node running, and the screen captured, while other apps are in front. */
class NodeService : Service() {

    private val handler = Handler(Looper.getMainLooper())
    private var destroyed = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        Node.screen.onApproval = { handler.post { if (!destroyed) show(capturing = Node.screen.approved) } }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> stopSelf()
            ACTION_CAPTURE -> {
                // First the service says that it captures, and then it may.
                show(capturing = true)
                val data = consent(intent)
                when {
                    // It runs already, unless the app was ended while Android asked.
                    !Node.start() -> stopSelf()
                    data != null -> Node.screen.approve(intent.getIntExtra(EXTRA_RESULT, 0), data)
                }
            }
            else -> {
                // Android wants the notification within seconds, whatever comes of the start.
                show(capturing = Node.screen.approved)
                if (!Node.start()) stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        destroyed = true
        Node.screen.onApproval = null
        Node.stop()
        super.onDestroy()
    }

    /** Puts the service in the foreground, as one that captures the screen or as one that does not. */
    private fun show(capturing: Boolean) {
        var type = ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
        if (capturing) type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
        try {
            startForeground(NOTIFICATION, notification(capturing), type)
        } catch (e: RuntimeException) {
            // SecurityException, or that the app may not do this from behind.
            NodeLog.log("SERVICE", "not in the foreground capturing=$capturing ${e.stackTraceToString()}")
        }
    }

    private fun consent(intent: Intent): Intent? =
        if (Build.VERSION.SDK_INT >= 33) {
            intent.getParcelableExtra(EXTRA_DATA, Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(EXTRA_DATA)
        }

    private fun notification(capturing: Boolean): Notification {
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
            .setContentText(
                if (capturing) "Paired devices can show this screen" else "No image: tap to allow the screen capture",
            )
            .setContentIntent(open)
            .addAction(Notification.Action.Builder(null as Icon?, "Stop", stop).build())
            .setOngoing(true)
            .build()
    }

    companion object {
        private const val ACTION_START = "start"
        private const val ACTION_CAPTURE = "capture"
        private const val ACTION_STOP = "stop"
        private const val EXTRA_RESULT = "result"
        private const val EXTRA_DATA = "data"
        private const val CHANNEL = "node"
        private const val NOTIFICATION = 1

        fun start(context: Context) {
            context.startForegroundService(intent(context, ACTION_START))
        }

        /** Hands over what the user answered when Android asked about the screen capture. */
        fun capture(context: Context, resultCode: Int, data: Intent) {
            context.startForegroundService(
                intent(context, ACTION_CAPTURE).putExtra(EXTRA_RESULT, resultCode).putExtra(EXTRA_DATA, data),
            )
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, NodeService::class.java))
        }

        private fun intent(context: Context, action: String) =
            Intent(context, NodeService::class.java).setAction(action)
    }
}
