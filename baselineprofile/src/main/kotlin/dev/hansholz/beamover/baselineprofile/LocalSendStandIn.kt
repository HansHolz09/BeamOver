package dev.hansholz.beamover.baselineprofile

import android.annotation.SuppressLint
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.URL
import java.security.SecureRandom
import java.security.cert.X509Certificate
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.X509TrustManager
import org.json.JSONObject

/** Talks to this device's own address only, so what it offers never reaches a real device on the network. */
internal class LocalSendStandIn {
    private val address: String? = NetworkInterface.getNetworkInterfaces().asSequence()
        .filter { it.isUp && it.name.startsWith("wlan") }
        .flatMap { it.inetAddresses.asSequence() }.firstOrNull { it is Inet4Address }?.hostAddress

    fun findsBeamOver(): Boolean {
        repeat(50) {
            if (runCatching { request("info", null) }.getOrNull()?.first == 200) return true
            Thread.sleep(200)
        }
        return false
    }

    fun send(vararg sizes: Int) {
        val info = JSONObject(mapOf("alias" to "Pixel 10 Pro", "version" to "2.1", "deviceType" to "mobile", "fingerprint" to "beamover-profile", "port" to 53317, "protocol" to "http"))
        val files = sizes.withIndex().associate { (i, size) ->
            "f$i" to JSONObject(mapOf("id" to "f$i", "fileName" to "$FILE_PREFIX$i.jpg", "size" to size, "fileType" to "image/jpeg"))
        }
        val (status, answer) = request("prepare-upload", JSONObject().put("info", info).put("files", JSONObject(files)).toString().encodeToByteArray())
        check(status == 200) { "offer answered $status" }
        val session = JSONObject(answer)
        sizes.forEachIndexed { i, size ->
            val token = session.getJSONObject("files").getString("f$i")
            val (uploaded) = request("upload?sessionId=${session.getString("sessionId")}&fileId=f$i&token=$token", ByteArray(size))
            check(uploaded == 200) { "upload answered $uploaded" }
        }
    }

    private fun request(path: String, body: ByteArray?): Pair<Int, String> {
        val connection = URL("https://${checkNotNull(address)}:53317/api/localsend/v2/$path").openConnection() as HttpsURLConnection
        connection.sslSocketFactory = trustAll.socketFactory
        connection.setHostnameVerifier { _, _ -> true }
        connection.readTimeout = 60_000
        if (body != null) {
            connection.doOutput = true
            connection.setFixedLengthStreamingMode(body.size)
            connection.outputStream.use { it.write(body) }
        }
        val status = connection.responseCode
        return status to if (status == 200) connection.inputStream.use { it.readBytes().decodeToString() } else ""
    }

    companion object {
        const val FILE_PREFIX = "beamover-profile-"

        /** BeamOver's certificate is self-signed. */
        @SuppressLint("CustomX509TrustManager", "TrustAllX509TrustManager")
        private val trustAll: SSLContext = SSLContext.getInstance("TLS").apply {
            init(null, arrayOf(object : X509TrustManager {
                override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) = Unit
                override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) = Unit
                override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
            }), SecureRandom())
        }
    }
}
