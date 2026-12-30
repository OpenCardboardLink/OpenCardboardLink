package org.opencardboardlink

import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.security.MessageDigest
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509TrustManager

/* PC VR over Wi-Fi: what the cable set up, and connecting with it. No Android dependencies, so it is unit tested. docs/PROTOCOL.md */

/**
 * What a PC gave this phone over the cable, so that both know each other over Wi-Fi: the phone knows the PC by its [certificate], and
 * the PC knows the phone by the [key]. The key is a secret.
 *
 * @param certificate SHA-256 of it
 * @param addresses IPv4, the most promising first
 */
class WifiPairing(val certificate: ByteArray, val key: ByteArray, val port: Int, val addresses: List<ByteArray>, val name: String) {
    /** The same PC, after it was reached at an address. */
    fun reached(address: ByteArray, port: Int) = WifiPairing(certificate, key, port,
        (listOf(address) + addresses.filter { !it.contentEquals(address) }).take(MOST), name)

    /** To keep in a file that only this app can read. */
    fun save() = (listOf("1", hex(certificate), hex(key), port.toString(), addresses.joinToString(" ") { hex(it) }, name)).joinToString("\n")

    /** The question that is broadcast to find the PC. */
    fun question() = "OCLQ".toByteArray() + 1 + certificate.copyOf(16)

    /** The port in a PC's answer to [question], or null if it is something else. */
    fun answer(bytes: ByteArray, size: Int): Int? {
        val start = "OCLA".toByteArray() + 1 + certificate.copyOf(16)
        if (size < start.size + 2 || start.indices.any { bytes[it] != start[it] }) return null
        return ((bytes[start.size].toInt() and 0xff) or (bytes[start.size + 1].toInt() and 0xff shl 8)).takeIf { it > 0 }
    }

    companion object {
        private const val MOST = 8

        /** Null if it is damaged. */
        fun load(text: String): WifiPairing? {
            val lines = text.split("\n", limit = 6)
            if (lines.size < 6 || lines[0] != "1") return null
            val certificate = bytes(lines[1])
            val key = bytes(lines[2])
            val port = lines[3].toIntOrNull()
            val addresses = lines[4].split(" ").filter { it.isNotEmpty() }.map { bytes(it) }
            if (certificate?.size != 32 || key?.size != 32 || port !in 1..65535 || addresses.any { it?.size != 4 }) return null
            return WifiPairing(certificate, key, port!!, addresses.filterNotNull(), lines[5])
        }

        private fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it.toInt() and 0xff) }

        private fun bytes(hex: String): ByteArray? {
            if (hex.length % 2 != 0 || hex.any { Character.digit(it, 16) < 0 }) return null
            return ByteArray(hex.length / 2) { hex.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
        }
    }
}

/** The PC's answer to being asked for Wi-Fi: the pairing, or null and the reason in [text]. */
class WifiOffer(val pairing: WifiPairing?, val text: String)

/**
 * Trusts one certificate and nothing else, whoever signed it and whatever name or date it has. TLS then proves that the
 * other side has the key that belongs to it.
 */
private class OnlyCertificate(private val sha256: ByteArray) : X509TrustManager {
    override fun checkServerTrusted(chain: Array<out X509Certificate>?, type: String?) {
        val first = chain?.firstOrNull() ?: throw CertificateException("no certificate")
        if (!MessageDigest.isEqual(MessageDigest.getInstance("SHA-256").digest(first.encoded), sha256)) throw CertificateException("another PC")
    }
    override fun checkClientTrusted(chain: Array<out X509Certificate>?, type: String?) = throw CertificateException("not a server")
    override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
}

object WifiDial {
    /**
     * Connects to the paired PC with TLS. Blocks for a few seconds at most. [prepare] gets the socket before it is connected.
     *
     * @throws IOException also if another PC answers
     */
    fun connect(pairing: WifiPairing, address: ByteArray, port: Int, prepare: (Socket) -> Unit = {}): PcStream {
        val raw = Socket()
        try {
            prepare(raw)
            raw.tcpNoDelay = true
            raw.connect(InetSocketAddress(InetAddress.getByAddress(address), port), CONNECT_MILLIS)
            raw.soTimeout = HANDSHAKE_MILLIS
            val context = SSLContext.getInstance("TLS")
            context.init(null, arrayOf(OnlyCertificate(pairing.certificate)), null)
            val secure = context.socketFactory.createSocket(raw, InetAddress.getByAddress(address).hostAddress, port, true) as SSLSocket
            secure.enabledProtocols = secure.supportedProtocols.filter { it == "TLSv1.2" || it == "TLSv1.3" }.toTypedArray()
            secure.soTimeout = HANDSHAKE_MILLIS
            secure.startHandshake()
            return SocketStream(secure, raw, pairing.key)
        } catch (e: Exception) {
            try { raw.close() } catch (_: IOException) { }
            throw if (e is IOException) e else IOException(e)
        }
    }

    private const val CONNECT_MILLIS = 1500
    private const val HANDSHAKE_MILLIS = 4000
}
