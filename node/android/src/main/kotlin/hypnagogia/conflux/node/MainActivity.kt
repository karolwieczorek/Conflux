package hypnagogia.conflux.node

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import hypnagogia.conflux.shared.SecureLink
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.concurrent.thread
import kotlin.math.roundToInt

/** The one screen of the app: turn the node on, allow the capture, pair a device, save the log. */
class MainActivity : Activity() {

    private lateinit var stateView: TextView
    private lateinit var startButton: Button
    private lateinit var captureView: TextView
    private lateinit var captureButton: Button
    private lateinit var inputView: TextView
    private lateinit var inputButtons: View
    private lateinit var pairButton: Button
    private lateinit var codeBox: View
    private lateinit var codeView: TextView
    private lateinit var codeStateView: TextView
    private lateinit var devicesList: LinearLayout
    private lateinit var refusedView: TextView

    /** What the list of devices was last built from, so that it is built again only when that changed. */
    private var listed = ""

    private val handler = Handler(Looper.getMainLooper())
    private val refresh = object : Runnable {
        override fun run() {
            render()
            handler.postDelayed(this, REFRESH_MS)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(buildUi())
    }

    override fun onResume() {
        super.onResume()
        handler.post(refresh)
    }

    override fun onPause() {
        super.onPause()
        handler.removeCallbacks(refresh)
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQUEST_CAPTURE) NodeLog.log("SCREEN", "asked for the capture, answer=$resultCode")
        if (resultCode != RESULT_OK || data == null) return
        when (requestCode) {
            REQUEST_CAPTURE -> NodeService.capture(this, resultCode, data)
            REQUEST_SAVE_LOG -> data.data?.let(::saveLogTo)
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<String>, results: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, results)
        // Without the permission the node works as well, only its notification does not show.
        if (requestCode == REQUEST_NOTIFICATIONS) startNode()
    }

    // --- What the buttons do -----------------------------------------------

    private fun toggleNode() {
        if (Node.running) {
            NodeService.stop(this)
        } else if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQUEST_NOTIFICATIONS)
        } else {
            startNode()
        }
    }

    private fun startNode() {
        NodeService.start(this)
        askForCapture()
    }

    private fun askForCapture() {
        val manager = getSystemService(MediaProjectionManager::class.java)
        val question = if (Build.VERSION.SDK_INT >= 34) {
            // Only the whole screen will do, so a single app is not offered.
            manager.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
        } else {
            manager.createScreenCaptureIntent()
        }
        startActivityForResult(question, REQUEST_CAPTURE)
    }

    private fun openPairing() {
        Node.gate?.trust?.openWindow()
        render()
    }

    private fun closePairing() {
        Node.gate?.trust?.closeWindow()
        render()
    }

    private fun remove(device: Device) {
        // Ending a connection is work for another thread than the one that draws.
        thread(name = "remove-device", isDaemon = true) {
            val closed = Node.gate?.remove(device.fingerprint)
            NodeLog.log("PAIR", "${device.name} was removed from the paired devices: closed $closed connections")
        }
    }

    private fun saveLog() {
        val name = "conflux-node-android-log-${SimpleDateFormat("yyyyMMdd-HHmmss", Locale.ROOT).format(Date())}.txt"
        startActivityForResult(
            Intent(Intent.ACTION_CREATE_DOCUMENT)
                .addCategory(Intent.CATEGORY_OPENABLE)
                .setType("text/plain")
                .putExtra(Intent.EXTRA_TITLE, name),
            REQUEST_SAVE_LOG,
        )
    }

    private fun saveLogTo(target: Uri) {
        NodeLog.log("NODE", "log saved")
        thread(name = "save-log") {
            val result = try {
                contentResolver.openOutputStream(target)?.use(NodeLog::copyTo) ?: throw IOException("no file")
                "The log was saved"
            } catch (e: Exception) {
                "The log was not saved: ${e.message}"
            }
            runOnUiThread { Toast.makeText(this, result, Toast.LENGTH_LONG).show() }
        }
    }

    // --- What the screen shows ---------------------------------------------

    private fun render() {
        val gate = Node.gate
        startButton.show(if (Node.running) "Stop the node" else "Start the node")
        startButton.isEnabled = gate != null
        pairButton.isEnabled = gate != null
        stateView.show(buildString {
            append("Conflux Node v${Node.version}\n")
            Node.error?.let { append(it).append('\n') }
            if (Node.running) {
                append("Running on port ${Node.PORT}. Join this phone by one of these addresses:\n")
                val addresses = Node.addresses()
                append(if (addresses.isEmpty()) "no network" else addresses.joinToString("\n"))
            } else {
                append("Off. Nothing can connect to this phone.")
            }
        })
        val screen = Node.screen
        captureButton.visibility = if (Node.running && !screen.approved) View.VISIBLE else View.GONE
        captureView.show(when {
            !Node.running -> "Shown to nobody while the node is off."
            !screen.approved -> screen.error
                ?: "Not allowed, so remotes get no image. Android asks once for each session, which ends when the phone locks."
            screen.streaming != null -> "Watched by ${screen.feed.watching}: ${screen.streaming}"
            else -> "Allowed. Nobody is watching, so nothing is captured."
        })
        val inputOn = InputService.active != null
        inputButtons.visibility = if (inputOn) View.GONE else View.VISIBLE
        inputView.show(
            if (inputOn) {
                "On. Paired devices can operate this phone while the node runs."
            } else {
                "Off. Turn on Conflux input in the accessibility settings. If Android does not let you, " +
                    "open the app info, allow restricted settings in its menu, and try again."
            },
        )
        if (gate == null) return
        renderPairing(gate.trust)
        renderDevices(gate)

        val now = SystemClock.elapsedRealtime()
        refusedView.show(gate.refusals.reversed().joinToString("\n") {
            "${it.from}: ${it.reason}, ${it.count} times, last ${SecureLink.span((now - it.lastMs) / 1_000)} ago"
        }.ifEmpty { "none" })
    }

    /** Sets a text only when it changed. Each time costs a new picture for every remote that watches. */
    private fun TextView.show(text: String) {
        if (this.text.toString() != text) this.text = text
    }

    private fun renderPairing(trust: Trust) {
        val window = trust.window()
        codeBox.visibility = if (window == null) View.GONE else View.VISIBLE
        pairButton.show(if (window == null) "Pair a device" else "Make a new code")
        if (window == null) return
        codeView.show(if (window.stopped) "no code" else window.code)
        val seconds = window.timeLeftMs / 1_000
        codeStateView.show(when {
            window.stopped -> "Three wrong tries, the last from ${window.lastWrongFrom}. Make a new code."
            !Node.running -> "Start the node, or the device cannot reach it."
            else -> "Type this code on the device. It works for ${seconds / 60}:${"%02d".format(seconds % 60)}" +
                (window.lastWrongFrom?.let { ". Wrong try from $it" } ?: "")
        })
    }

    private fun renderDevices(gate: Gate) {
        val now = System.currentTimeMillis() / 1_000
        val texts = gate.trust.devices.associateWith { device ->
            val links = gate.linksOf(device.fingerprint)
            val pairing = if (device.ended(now)) {
                "The pairing has ended, pair it again"
            } else {
                "Paired for another ${SecureLink.span(device.endsAt - now)}"
            }
            "${device.name}\n$pairing, " + if (links > 0) "connected" else "not connected"
        }
        val state = texts.entries.joinToString("\n") { it.key.fingerprint + it.value } + gate.trust.storeError
        if (state == listed) return
        listed = state
        devicesList.removeAllViews()
        for ((device, text) in texts) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                addView(text(text), LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
                addView(button("Remove") { remove(device) }, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
            }
            devicesList.addView(row)
        }
        if (texts.isEmpty()) devicesList.addView(text("none"))
        gate.trust.storeError?.let { devicesList.addView(text("The list could not be stored: $it")) }
    }

    private fun buildUi(): View {
        stateView = text("")
        startButton = button("") { toggleNode() }
        captureView = text("")
        captureButton = button("Allow the screen capture") { askForCapture() }
        inputView = text("")
        inputButtons = column(
            button("Accessibility settings") { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) },
            button("App info") {
                startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)))
            },
        )
        pairButton = button("") { openPairing() }
        codeView = TextView(this).apply {
            typeface = Typeface.MONOSPACE
            textSize = 26f
            gravity = Gravity.CENTER
        }
        codeStateView = text("").apply { gravity = Gravity.CENTER }
        codeBox = column(codeView, codeStateView, button("Close the pairing window") { closePairing() })
        devicesList = column()
        refusedView = text("")

        val content = column(
            stateView,
            startButton,
            heading("Screen"),
            captureView,
            captureButton,
            heading("Mouse and keyboard"),
            inputView,
            inputButtons,
            heading("Pairing"),
            pairButton,
            codeBox,
            heading("Paired devices"),
            devicesList,
            heading("Refused connections"),
            refusedView,
            heading("Log"),
            text("What the node did, for finding a fault. It holds no code and nothing that was typed."),
            button("Save the log to a file") { saveLog() },
        )
        val pad = dp(16)
        content.setPadding(pad, pad, pad, pad)
        // The padding from fitsSystemWindows replaces a view's own, hence the wrapper.
        return FrameLayout(this).apply {
            fitsSystemWindows = true
            addView(ScrollView(context).apply { addView(content) }, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        }
    }

    private fun column(vararg views: View) = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        for (view in views) addView(view, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
    }

    private fun heading(text: String) = TextView(this).apply {
        this.text = text
        textSize = 16f
        typeface = Typeface.DEFAULT_BOLD
        setPadding(0, dp(20), 0, dp(4))
    }

    private fun text(text: String) = TextView(this).apply {
        this.text = text
        textSize = 14f
    }

    private fun button(text: String, onClick: () -> Unit) = Button(this).apply {
        this.text = text
        isAllCaps = false
        setOnClickListener { onClick() }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).roundToInt()

    private companion object {
        const val REFRESH_MS = 500L
        const val REQUEST_SAVE_LOG = 1
        const val REQUEST_NOTIFICATIONS = 2
        const val REQUEST_CAPTURE = 3
    }
}
