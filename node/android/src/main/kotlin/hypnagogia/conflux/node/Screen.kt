package hypnagogia.conflux.node

import android.content.Context
import android.content.Intent
import android.graphics.PixelFormat
import android.graphics.Point
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Handler
import android.os.HandlerThread
import android.os.PowerManager
import android.os.SystemClock
import android.view.Display
import android.view.Surface

/**
 * The screen of the phone as the source of the image.
 *
 * The user approves the capture once for a session. Android gives one virtual
 * display for each approval, so that one is kept until the session ends and has
 * a surface only while a remote watches. Without a surface it draws nothing.
 *
 * Everything about the capture and the encoder happens on a thread of its own.
 */
class Screen(private val context: Context) : ImageFeed.Source {
    val feed = ImageFeed(this)

    private val handler = Handler(HandlerThread("screen").apply { start() }.looper)
    private val displays = context.getSystemService(DisplayManager::class.java)
    private val main: Display = displays.getDisplay(Display.DEFAULT_DISPLAY)

    /** Whether the user approved the capture and it has not ended since. */
    @Volatile
    var approved = false
        private set

    /** Why the last approval could not be used, if it could not. */
    @Volatile
    var error: String? = null
        private set

    /** The size of the picture and how it runs, for the screen of the app. Null while nobody watches. */
    @Volatile
    var streaming: String? = null
        private set

    /** Called on the thread of the capture when [approved] changed. */
    @Volatile
    var onApproval: (() -> Unit)? = null

    // Only for the thread of the capture.
    private var session: Session? = null
    private var virtual: VirtualDisplay? = null
    private var probe: ImageReader? = null
    private var encoder: ScreenEncoder? = null
    private var screenSize = Point()

    /**
     * Keeps the phone from locking while somebody watches, because nobody
     * touches it then, and the lock ends the capture. The screen may go dim.
     */
    @Suppress("DEPRECATION") // What replaces it works only for a window of the app.
    private val awake = context.getSystemService(PowerManager::class.java)
        .newWakeLock(PowerManager.SCREEN_DIM_WAKE_LOCK, "conflux:watched")
        .apply { setReferenceCounted(false) }

    private val turned = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(id: Int) = Unit
        override fun onDisplayRemoved(id: Int) = Unit
        override fun onDisplayChanged(id: Int) {
            if (id == Display.DEFAULT_DISPLAY) screenChanged()
        }
    }

    /** One approval. What Android still says about an earlier one is of no use. */
    private inner class Session(val projection: MediaProjection) : MediaProjection.Callback() {
        override fun onStop() {
            if (session === this) ended()
        }

        override fun onCapturedContentResize(width: Int, height: Int) {
            NodeLog.log("SCREEN", "Android says the captured size is ${width}x$height")
            screenChanged()
        }

        override fun onCapturedContentVisibilityChanged(isVisible: Boolean) {
            NodeLog.log("SCREEN", "visible=$isVisible")
        }
    }

    // --- The session ---------------------------------------------------------

    /**
     * Takes the approval of the user into use. Android wants the service in the
     * foreground with the type mediaProjection before this.
     */
    fun approve(resultCode: Int, data: Intent) {
        handler.post {
            endSession()
            try {
                val manager = context.getSystemService(MediaProjectionManager::class.java)
                val made = manager.getMediaProjection(resultCode, data)
                    ?: throw IllegalStateException("Android gave no projection")
                session = Session(made).also { made.registerCallback(it, handler) }
                val size = sizeOfScreen()
                virtual = made.createVirtualDisplay(
                    "Conflux Node", size.x, size.y, density(),
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, startProbe(size), null, handler,
                ) ?: throw IllegalStateException("Android gave no virtual display")
                approved = true
                error = null
                NodeLog.log("SCREEN", "capture approved screen=${size.x}x${size.y} density=${density()} hz=${main.refreshRate}")
            } catch (e: RuntimeException) {
                NodeLog.log("SCREEN", "capture failed ${e.stackTraceToString()}")
                error = "The screen capture did not start: ${e.message ?: e.javaClass.simpleName}"
                endSession()
            }
            onApproval?.invoke()
            // For remotes that watched through an approval this one replaced.
            if (approved) feed.restart() else feed.end(NOT_APPROVED)
        }
    }

    /** Ends the session, as when the node is turned off. */
    fun close() {
        handler.post {
            if (session == null) return@post
            NodeLog.log("SCREEN", "capture given up")
            endSession()
            feed.end(NOT_APPROVED)
            onApproval?.invoke()
        }
    }

    /** Android ended the session: the phone was locked, or the user or another app stopped it. */
    private fun ended() {
        NodeLog.log("SCREEN", "capture ended by Android display_state=${main.state}")
        endSession()
        feed.end(ENDED)
        onApproval?.invoke()
    }

    /**
     * A surface for the first moments of a session. A display that is made
     * without one may count as switched off, and whether it wakes up with the
     * first encoder is up to the version of Android. It also puts into the log
     * whether the capture gives pictures at all, apart from the encoder.
     */
    private fun startProbe(size: Point): Surface {
        val started = SystemClock.elapsedRealtime()
        var seen = false
        val reader = ImageReader.newInstance(size.x, size.y, PixelFormat.RGBA_8888, 2)
        reader.setOnImageAvailableListener({
            it.acquireLatestImage()?.close()
            if (!seen) NodeLog.log("SCREEN", "the capture works, first picture after_ms=${SystemClock.elapsedRealtime() - started}")
            seen = true
        }, handler)
        probe = reader
        handler.postDelayed(endProbe, PROBE_MS)
        return reader.surface
    }

    private val endProbe = Runnable {
        if (encoder == null) virtual?.surface = null
        closeProbe()
    }

    /** Only when the display draws into something else, or into nothing. */
    private fun closeProbe() {
        handler.removeCallbacks(endProbe)
        probe?.close()
        probe = null
    }

    private fun endSession() {
        approved = false
        stopEncoding()
        virtual?.release()
        virtual = null
        closeProbe()
        val old = session ?: return
        session = null
        old.projection.unregisterCallback(old)
        old.projection.stop()
    }

    // --- The stream ------------------------------------------------------------

    override fun refusal(): String? = when {
        !approved -> NOT_APPROVED
        !isOn() -> SCREEN_OFF
        else -> null
    }

    override fun encode(request: ImageRequest) {
        handler.post { startEncoding(request) }
    }

    override fun rest() {
        handler.post { stopEncoding() }
    }

    override fun requestKeyframe() {
        handler.post { encoder?.requestKeyframe() }
    }

    private fun startEncoding(request: ImageRequest) {
        // The session may have ended while this was waiting its turn.
        val virtual = virtual ?: return feed.end(NOT_APPROVED)
        val size = sizeOfScreen()
        var next: ScreenEncoder? = null
        try {
            next = ScreenEncoder(size.x, size.y, request, feed, handler) { reason ->
                stopEncoding()
                feed.end("The encoder of the phone stopped: $reason")
            }
            virtual.resize(next.size.width, next.size.height, density())
            virtual.surface = next.surface
        } catch (e: Exception) {
            NodeLog.log("SCREEN", "stream failed ${e.stackTraceToString()}")
            stopEncoding()
            next?.release()
            feed.end("The phone cannot encode its screen: ${e.message ?: e.javaClass.simpleName}")
            return
        }
        // The old encoder goes when the display no longer draws into it.
        encoder?.release()
        encoder = next
        closeProbe()
        screenSize = size
        streaming = "${next.size.width}x${next.size.height}"
        awake.acquire()
        handler.removeCallbacks(silence)
        handler.postDelayed(silence, SILENCE_MS)
        report.start()
    }

    private fun stopEncoding() {
        handler.removeCallbacks(silence)
        handler.removeCallbacks(report)
        streaming = null
        if (awake.isHeld) awake.release()
        val old = encoder ?: return
        encoder = null
        virtual?.surface = null
        old.release()
        NodeLog.log("SCREEN", "nothing is captured any more")
    }

    /** The phone was turned, or its screen went on or off. */
    private fun screenChanged() {
        if (encoder == null) return
        if (!isOn()) {
            NodeLog.log("SCREEN", "the screen went off display_state=${main.state}")
            stopEncoding()
            feed.end(SCREEN_OFF)
            return
        }
        val size = sizeOfScreen()
        if (size == screenSize) return
        NodeLog.log("SCREEN", "size from=${screenSize.x}x${screenSize.y} to=${size.x}x${size.y}")
        // Kept already here: the next change may come before the new stream.
        screenSize = size
        feed.restart()
    }

    private fun isOn() = main.state != Display.STATE_OFF && main.state != Display.STATE_DOZE &&
        main.state != Display.STATE_DOZE_SUSPEND

    /**
     * The whole screen in pixels, the way the phone is held now.
     *
     * Android has a call for this, but its answer follows the configuration of
     * the app, which may change only after the screen did. The turn of the
     * display itself is there at once.
     */
    private fun sizeOfScreen(): Point {
        val mode = main.mode
        val sideways = main.rotation == Surface.ROTATION_90 || main.rotation == Surface.ROTATION_270
        return if (sideways) Point(mode.physicalHeight, mode.physicalWidth) else Point(mode.physicalWidth, mode.physicalHeight)
    }

    private fun density() = context.resources.displayMetrics.densityDpi

    // --- What goes to the log ----------------------------------------------------

    private val silence = Runnable {
        if (encoder?.hasPicture == false) {
            NodeLog.log("SCREEN", "no picture came within $SILENCE_MS ms display_state=${main.state}")
        }
    }

    /** Says every few seconds how the stream runs, while there is one. */
    private val report = object : Runnable {
        private var pictures = 0L
        private var bytes = 0L

        fun start() {
            pictures = feed.pictures.get()
            bytes = feed.bytes.get()
            handler.removeCallbacks(this)
            handler.postDelayed(this, REPORT_MS)
        }

        override fun run() {
            val nowPictures = feed.pictures.get()
            val nowBytes = feed.bytes.get()
            encoder?.let {
                val seconds = REPORT_MS / 1_000f
                val fps = (nowPictures - pictures) / seconds
                val kbps = (nowBytes - bytes) * 8 / 1_000 / seconds
                streaming = "${it.size.width}x${it.size.height}, ${fps.toInt()} pictures per second"
                NodeLog.log(
                    "IMAGE",
                    "watching=${feed.watching} size=${it.size.width}x${it.size.height} fps=${"%.1f".format(fps)} " +
                        "kbps=${kbps.toInt()} dropped=${feed.dropped} encoder_delay_ms ${it.delays()}",
                )
            }
            pictures = nowPictures
            bytes = nowBytes
            handler.postDelayed(this, REPORT_MS)
        }
    }

    // Last, because the calls that come from here on use everything above.
    init {
        displays.registerDisplayListener(turned, handler)
    }

    private companion object {
        const val REPORT_MS = 5_000L
        const val SILENCE_MS = 3_000L
        const val PROBE_MS = 2_000L

        const val NOT_APPROVED = "The screen capture is not approved: open Conflux Node on the phone and allow it"
        const val ENDED = "The screen capture has ended, as it does when the phone locks: open Conflux Node on the phone and allow it again"
        const val SCREEN_OFF = "The screen of the phone is off"
    }
}
