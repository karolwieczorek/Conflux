package hypnagogia.conflux.shared

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.math.BigInteger
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import java.util.GregorianCalendar
import java.util.TimeZone
import javax.net.ssl.KeyManager
import javax.security.auth.x500.X500Principal

/**
 * The key of this device, made on the first start and kept in the key store
 * of Android, which signs with it and never gives it out. The key store also
 * makes the certificate that names the key, signed with the key itself.
 *
 * A node knows the device by this certificate. Clearing the data of the
 * app or installing it anew makes another key, and the device then has to be
 * paired again.
 */
class KeystoreIdentity : Identity {
    override val keyManagers: Array<KeyManager>
    override val certificate: ByteArray

    init {
        val store = KeyStore.getInstance(STORE).apply { load(null) }
        if (!store.containsAlias(ALIAS)) generate()
        val key = store.getKey(ALIAS, null) as PrivateKey
        val named = store.getCertificate(ALIAS) as X509Certificate
        certificate = named.encoded
        keyManagers = arrayOf(SingleKeyManager(key, arrayOf(named)))
    }

    private fun generate() {
        val utc = TimeZone.getTimeZone("UTC")
        val spec = KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_SIGN)
            .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
            // TLS hands the key store a hash to sign, which is the digest
            // "none", and other callers hand it the message.
            .setDigests(
                KeyProperties.DIGEST_NONE,
                KeyProperties.DIGEST_SHA256,
                KeyProperties.DIGEST_SHA384,
                KeyProperties.DIGEST_SHA512,
            )
            .setCertificateSubject(X500Principal("CN=Conflux device"))
            .setCertificateSerialNumber(BigInteger.ONE)
            // Nobody checks these dates: a device is trusted for the week of
            // its pairing, and not for as long as its certificate says.
            .setCertificateNotBefore(GregorianCalendar(2020, 0, 1).apply { timeZone = utc }.time)
            .setCertificateNotAfter(GregorianCalendar(2049, 11, 31).apply { timeZone = utc }.time)
            .build()
        KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, STORE).apply { initialize(spec) }.generateKeyPair()
    }

    private companion object {
        const val STORE = "AndroidKeyStore"
        const val ALIAS = "conflux-device"
    }
}

/** The nodes this device is paired with, kept in the preferences of the app. */
class StoredNodes(private val prefs: SharedPreferences) : PairedNodes {
    override fun endOf(fingerprint: String): Long? =
        if (prefs.contains(key(fingerprint))) prefs.getLong(key(fingerprint), 0L) else null

    override fun put(fingerprint: String, endsAt: Long) {
        prefs.edit().putLong(key(fingerprint), endsAt).apply()
    }

    override fun remove(fingerprint: String) {
        prefs.edit().remove(key(fingerprint)).apply()
    }

    private fun key(fingerprint: String) = "ends@$fingerprint"
}

/** Gets the protection of the connections ready. Called once, before the first PC is joined. */
object Protection {
    /** Named before the receiver became the node. Another name would lose every pairing. */
    private const val PREFS = "paired_receivers"

    /**
     * [client] is `phone` or `quest`, and [kind] what a user calls the app,
     * which a node shows next to the model of the device.
     */
    fun init(context: Context, appVersion: String, client: String, kind: String) {
        SecureLink.log = RemoteLog::log
        try {
            SecureLink.init(
                KeystoreIdentity(),
                StoredNodes(context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)),
                appVersion,
                client,
                "${Build.MODEL}, $kind",
            )
            RemoteLog.log("PAIR", "key ready")
        } catch (e: Exception) {
            // Without a key nothing can connect. The reason is shown wherever
            // a connection says why it failed, and goes to the log file.
            val reason = "${e.javaClass.simpleName}: ${e.message}"
            SecureLink.unavailable("this device could not make its key ($reason)")
            RemoteLog.log("PAIR", "key failed reason=\"$reason\"")
        }
    }
}
