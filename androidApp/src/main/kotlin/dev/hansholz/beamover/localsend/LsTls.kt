package dev.hansholz.beamover.localsend

import android.annotation.SuppressLint
import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import android.util.Log
import dev.hansholz.beamover.net.socketOrPlain
import java.io.ByteArrayInputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.Principal
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.PKCS8EncodedKeySpec
import javax.net.SocketFactory
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLPeerUnverifiedException
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509ExtendedKeyManager
import javax.net.ssl.X509ExtendedTrustManager

/** The certificate's SHA-256 is the fingerprint other devices know BeamOver by, so it must survive restarts. */
internal class LsIdentity(val certificateDer: ByteArray, val privateKey: PrivateKey) {
    val certificate: X509Certificate =
        CertificateFactory.getInstance("X.509").generateCertificate(ByteArrayInputStream(certificateDer)) as X509Certificate
    val fingerprint: String = LocalSendCertificate.fingerprint(certificateDer)

    val privateKeyPkcs8: ByteArray get() = privateKey.encoded

    companion object {
        /** LocalSend never reads it. */
        private const val COMMON_NAME = "BeamOver"

        /** RSA key generation takes a moment: never call it on the main thread. */
        fun create(): LsIdentity {
            val keys = KeyPairGenerator.getInstance("RSA").apply { initialize(2048, SecureRandom()) }.generateKeyPair()
            val serial = ByteArray(16).also(SecureRandom()::nextBytes)
            val certificate = LocalSendCertificate.selfSigned(
                keys.public.encoded, COMMON_NAME, serial,
                LocalSendCertificate.RECOMMENDED_NOT_BEFORE, LocalSendCertificate.RECOMMENDED_NOT_AFTER,
            ) { tbs ->
                Signature.getInstance("SHA256withRSA").run {
                    initSign(keys.private)
                    update(tbs)
                    sign()
                }
            }
            return LsIdentity(certificate, keys.private)
        }

        fun restore(certificateDer: ByteArray, pkcs8: ByteArray): LsIdentity =
            LsIdentity(certificateDer, KeyFactory.getInstance("RSA").generatePrivate(PKCS8EncodedKeySpec(pkcs8)))
    }
}

/**
 * As LocalSend: no certificate authorities, no host names; the peer is whoever its certificate's SHA-256 says. The server
 * requests a client certificate but does not require one (LocalSend 1.17 sends none for some requests).
 */
internal class LsTls(private val identity: LsIdentity) {
    private val context: SSLContext = SSLContext.getInstance("TLS").apply {
        val password = CharArray(0)
        // Only feeds the platform's own key manager, which knows how to pick the key for every TLS version and cipher
        // suite.
        val store = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
            load(null, null)
            setKeyEntry(KEY_ALIAS, identity.privateKey, password, arrayOf(identity.certificate))
        }
        val platform = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply { init(store, password) }
            .keyManagers.filterIsInstance<X509ExtendedKeyManager>().single()
        init(arrayOf(AlwaysOurs(platform)), arrayOf(AnyCertificate), SecureRandom())
    }

    /**
     * The platform key manager only picks a client key whose issuer the server names, and LocalSend 1.18 (rustls) names
     * none that match a self-signed certificate: the handshake would fail with CERTIFICATE_REQUIRED.
     */
    private class AlwaysOurs(private val platform: X509ExtendedKeyManager) : X509ExtendedKeyManager() {
        override fun chooseClientAlias(keyType: Array<out String>?, issuers: Array<out Principal>?, socket: Socket?) = KEY_ALIAS
        override fun chooseEngineClientAlias(keyType: Array<out String>?, issuers: Array<out Principal>?, engine: SSLEngine?) = KEY_ALIAS
        override fun chooseServerAlias(keyType: String?, issuers: Array<out Principal>?, socket: Socket?) = KEY_ALIAS
        override fun chooseEngineServerAlias(keyType: String?, issuers: Array<out Principal>?, engine: SSLEngine?) = KEY_ALIAS
        override fun getClientAliases(keyType: String?, issuers: Array<out Principal>?) = arrayOf(KEY_ALIAS)
        override fun getServerAliases(keyType: String?, issuers: Array<out Principal>?) = arrayOf(KEY_ALIAS)
        override fun getCertificateChain(alias: String?): Array<X509Certificate>? = platform.getCertificateChain(alias)
        override fun getPrivateKey(alias: String?): PrivateKey? = platform.getPrivateKey(alias)
    }

    fun serverSocket(address: InetAddress?, port: Int): SSLServerSocket {
        val server = context.serverSocketFactory.createServerSocket() as SSLServerSocket
        try {
            server.reuseAddress = true
            server.wantClientAuth = true
            server.bind(InetSocketAddress(address, port), BACKLOG)
            return server
        } catch (e: Exception) {
            runCatching { server.close() }
            throw e
        }
    }

    /** Returns the fingerprint of the client certificate, or null if the client presented none. */
    fun handshakeAccepted(socket: SSLSocket): String? {
        socket.sslParameters = socket.sslParameters.apply {
            applicationProtocols = ALPN
            wantClientAuth = true
        }
        socket.startHandshake()
        return peerFingerprint(socket)
    }

    /**
     * Without [expectedFingerprint] (scan probes) any certificate is accepted and its fingerprint reported.
     * [socketFactory] binds to the LAN network: cellular may be the default. All requests of a transfer must come from
     * the same [localAddress].
     */
    fun connect(
        address: String,
        port: Int,
        https: Boolean,
        expectedFingerprint: String?,
        timeoutMillis: Int,
        socketFactory: SocketFactory,
        localAddress: InetAddress?,
    ): LsConnection {
        val plain = socketFactory.socketOrPlain()
        try {
            localAddress?.let { plain.bind(InetSocketAddress(it, 0)) }
            plain.tcpNoDelay = true
            // A literal IP address: no DNS lookup happens here.
            plain.connect(InetSocketAddress(InetAddress.getByName(address), port), timeoutMillis)
            plain.soTimeout = timeoutMillis
            noticeLoss(plain)
            if (!https) return LsConnection(plain, null)
            val ssl = context.socketFactory.createSocket(plain, address, port, true) as SSLSocket
            // No endpoint identification: certificates name no host, the fingerprint is checked below.
            ssl.sslParameters = ssl.sslParameters.apply {
                applicationProtocols = ALPN
                endpointIdentificationAlgorithm = null
            }
            ssl.startHandshake()
            val fingerprint = peerFingerprint(ssl) ?: throw SSLPeerUnverifiedException("no server certificate")
            if (expectedFingerprint != null && !LocalSendCertificate.sameFingerprint(fingerprint, expectedFingerprint)) {
                throw SSLPeerUnverifiedException("certificate of $address does not match the announced fingerprint")
            }
            return LsConnection(ssl, fingerprint, plain)
        } catch (e: Exception) {
            runCatching { plain.close() }
            throw e
        }
    }

    /**
     * A send may wait minutes for the other user's answer; without keepalive it would not notice that the device left the
     * network. Not every system lets an app set the times.
     */
    private fun noticeLoss(socket: Socket) {
        socket.keepAlive = true
        try {
            // A duplicate of the socket's descriptor: the options belong to the socket behind both.
            ParcelFileDescriptor.fromSocket(socket).use { descriptor ->
                // The last one is for data on its way, which keepalive does not watch: Linux alone goes on for a quarter
                // of an hour.
                for ((option, value) in listOf(TCP_KEEPIDLE to 10, TCP_KEEPINTVL to 5, TCP_KEEPCNT to 3, TCP_USER_TIMEOUT to 30_000)) {
                    Os.setsockoptInt(descriptor.fileDescriptor, OsConstants.IPPROTO_TCP, option, value)
                }
            }
        } catch (e: Exception) {
            Log.d(LS_TAG, "keepalive times not set: ${e.message}")
        }
    }

    private fun peerFingerprint(socket: SSLSocket): String? =
        runCatching { socket.session.peerCertificates.firstOrNull()?.encoded }.getOrNull()?.let(LocalSendCertificate::fingerprint)

    /**
     * Safe because the certificate is never taken as proof of a name: the client compares the fingerprint with the pinned
     * one before sending anything, and the server passes it on as the sender's identity.
     */
    @SuppressLint("CustomX509TrustManager", "TrustAllX509TrustManager")
    private object AnyCertificate : X509ExtendedTrustManager() {
        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?, socket: Socket?) = Unit
        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?, socket: Socket?) = Unit
        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?, engine: SSLEngine?) = Unit
        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?, engine: SSLEngine?) = Unit
        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
    }

    private companion object {
        const val KEY_ALIAS = "localsend"
        const val BACKLOG = 50

        // From linux/tcp.h, the same on every architecture; OsConstants leaves them out.
        const val TCP_KEEPIDLE = 4
        const val TCP_KEEPINTVL = 5
        const val TCP_KEEPCNT = 6
        const val TCP_USER_TIMEOUT = 18

        /** LocalSend 1.18 (rustls) offers exactly this protocol. */
        val ALPN = arrayOf("http/1.1")
    }
}
