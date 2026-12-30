package hypnagogia.conflux.node

import android.content.Context
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.system.Os
import android.system.OsConstants
import hypnagogia.conflux.shared.Identity
import hypnagogia.conflux.shared.KeystoreIdentity
import hypnagogia.conflux.shared.Pairing
import hypnagogia.conflux.shared.RemoteLog
import java.io.File
import java.io.IOException
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.Socket

/** The one node of this app: its key, who is paired with it, its screen, and its server while it runs. */
object Node {
    const val PORT = RemoteLog.DEFAULT_PORT

    /** The version of this app, without the `v` it is written with. */
    var version = "?"
        private set

    /** Null when this device could not make its key, which [error] then says. */
    var gate: Gate? = null
        private set
    private var identity: Identity? = null

    lateinit var screen: Screen
        private set

    @Volatile
    private var server: NodeServer? = null

    val running: Boolean get() = server != null

    /** Why the node does not run although it was started. */
    @Volatile
    var error: String? = null
        private set

    /** Called once, when the app starts. */
    fun init(context: Context, version: String) {
        this.version = version
        screen = Screen(context)
        try {
            val key = KeystoreIdentity()
            val trust = Trust(
                Pairing.fingerprint(key.certificate),
                File(context.filesDir, "paired-devices.txt"),
                SystemClock::elapsedRealtime,
            )
            gate = Gate(trust, SystemClock::elapsedRealtime)
            identity = key
            NodeLog.log("PAIR", "key ready, ${trust.devices.size} paired devices")
        } catch (e: Exception) {
            error = "This phone could not make the key of the node (${e.javaClass.simpleName}: ${e.message})"
            NodeLog.log("PAIR", "key failed ${e.stackTraceToString()}")
        }
    }

    /** Returns whether the node listens now. */
    fun start(): Boolean {
        if (server != null) return true
        val gate = gate ?: return false
        val identity = identity ?: return false
        val made = NodeServer(
            identity,
            gate,
            version,
            protocols = "input=${InputChannel.VERSION} image=${ImageProtocol.VERSION}",
            channels = mapOf(
                InputChannel.MAGIC to InputChannel { InputService.active }::serve,
                ImageProtocol.MAGIC to ImageChannel(screen.feed)::serve,
            ),
            prepare = ::prepare,
        )
        try {
            made.start(PORT)
        } catch (e: IOException) {
            error = "Cannot listen on port $PORT: ${e.message}"
            NodeLog.log("NODE", "cannot listen on port $PORT: ${e.message}")
            return false
        }
        server = made
        error = null
        NodeLog.log("NODE", "listening on port $PORT addresses=${addresses().joinToString(" ")}")
        return true
    }

    fun stop() {
        val running = server ?: return
        server = null
        running.stop()
        screen.close()
        NodeLog.log("NODE", "stopped")
    }

    /** The addresses a remote in the same network, or in a private one, can reach. */
    fun addresses(): List<String> = try {
        NetworkInterface.getNetworkInterfaces().toList()
            // The mobile network gives an address that nobody reaches from outside.
            .filter { it.isUp && !it.isLoopback && !it.name.startsWith("rmnet") && !it.name.startsWith("ccmni") }
            .flatMap { network ->
                network.inetAddresses.toList().filterIsInstance<Inet4Address>()
                    .map { "${it.hostAddress} (${kind(network.name)})" }
            }
    } catch (_: IOException) {
        emptyList()
    }

    private fun kind(network: String) = when {
        network.startsWith("wlan") -> "Wi-Fi"
        network.startsWith("tun") -> "VPN"
        network.startsWith("eth") -> "cable"
        else -> network
    }

    private fun prepare(socket: Socket) {
        // A headset that is put to sleep or leaves the network says nothing.
        // With this the system ends the connection once what was sent stays
        // unanswered for so long, and not after a quarter of an hour.
        try {
            ParcelFileDescriptor.fromSocket(socket).use {
                Os.setsockoptInt(it.fileDescriptor, OsConstants.IPPROTO_TCP, OsConstants.TCP_USER_TIMEOUT, UNANSWERED_LIMIT_MS)
            }
        } catch (e: Exception) {
            NodeLog.log("NODE", "no limit for an unanswered connection: ${e.message}")
        }
    }

    private const val UNANSWERED_LIMIT_MS = 10_000
}
