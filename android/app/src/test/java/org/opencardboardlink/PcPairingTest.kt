package org.opencardboardlink

import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.security.KeyStore
import java.security.MessageDigest
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket
import kotlin.concurrent.thread

class PcPairingTest {
    @get:Rule val folder = TemporaryFolder()
    private val home = byteArrayOf(127, 0, 0, 1)
    private fun pairing(certificate: ByteArray = ByteArray(32) { (it * 9).toByte() }) =
        WifiPairing(certificate, ByteArray(32) { it.toByte() }, 47810, listOf(byteArrayOf(192.toByte(), 168.toByte(), 1, 20), home), "Desk\nPC")

    @Test fun isKept() {
        val before = pairing()
        val after = WifiPairing.load(before.save())!!
        assertArrayEquals(before.certificate, after.certificate)
        assertArrayEquals(before.key, after.key)
        assertEquals(47810, after.port)
        assertEquals(before.addresses.map { it.toList() }, after.addresses.map { it.toList() })
        assertEquals("Desk\nPC", after.name)
        for (bad in listOf("", "1", before.save().replaceFirst("1", "2"), before.save().replace("47810", "99999"), before.save().replaceFirst("00", "0")))
            assertNull(bad, WifiPairing.load(bad))
    }

    @Test fun theAddressThatWorkedIsFirst() {
        val reached = pairing().reached(home, 5)
        assertEquals(5, reached.port)
        assertEquals(listOf(127, 192), reached.addresses.map { it[0].toInt() and 0xff })
    }

    @Test fun onlyTheRightPcAnswers() {
        val pairing = pairing()
        val question = pairing.question()
        assertEquals(21, question.size)
        assertEquals("OCLQ", String(question, 0, 4))
        val answer = "OCLA".toByteArray() + 1 + pairing.certificate.copyOf(16) + byteArrayOf(0xC2.toByte(), 0xBA.toByte())
        assertEquals(0xBAC2, pairing.answer(answer, answer.size))
        assertNull(pairing.answer(answer, answer.size - 1))
        assertNull(pairing.answer(question + byteArrayOf(1, 1), 23))
        assertNull(pairing(ByteArray(32)).answer(answer, answer.size))
    }

    /** A PC with its own certificate, as the PC client makes one. */
    private fun pc(name: String): Pair<SSLServerSocket, ByteArray> {
        val tool = File(System.getProperty("java.home"), "bin/keytool")
        assumeTrue("no keytool", tool.exists())
        val file = File(folder.root, "$name.p12")
        val made = ProcessBuilder(tool.path, "-genkeypair", "-alias", "pc", "-keyalg", "EC", "-groupname", "secp256r1", "-dname", "CN=$name", "-validity", "1",
            "-storetype", "PKCS12", "-storepass", "testing", "-keystore", file.path).redirectErrorStream(true).start()
        made.inputStream.readBytes()
        assertEquals(0, made.waitFor())
        val store = KeyStore.getInstance("PKCS12").apply { file.inputStream().use { load(it, "testing".toCharArray()) } }
        val keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply { init(store, "testing".toCharArray()) }
        val context = SSLContext.getInstance("TLS").apply { init(keys.keyManagers, null, null) }
        val server = context.serverSocketFactory.createServerSocket(0, 1, InetAddress.getByAddress(home)) as SSLServerSocket
        return server to MessageDigest.getInstance("SHA-256").digest(store.getCertificate("pc").encoded)
    }

    @Test fun talksToThePairedPcAlone() {
        val (server, certificate) = pc("desk")
        server.use {
            thread(isDaemon = true) {
                try {
                    while (true) (server.accept() as SSLSocket).let { socket ->
                        try { val all = ByteArray(5); var n = 0; while (n < 5) n += socket.inputStream.read(all, n, 5 - n); Thread.sleep(80); socket.outputStream.write(all) }
                        catch (_: IOException) { socket.close() }
                    }
                } catch (_: IOException) { }
            }
            val stream = WifiDial.connect(pairing(certificate), home, server.localPort)
            assertNotNull(stream.login)
            assertTrue(stream.write("hello".toByteArray(), 5))
            val buffer = ByteArray(Ocl.READ_SIZE)
            assertEquals(0, stream.read(buffer, 0, 10)) // nothing yet, and it goes on after that
            var count = 0
            while (count == 0) count = stream.read(buffer, 0, 500)
            assertEquals("hello", String(buffer, 0, count))
            thread { Thread.sleep(50); stream.close() }
            assertEquals(-1, stream.read(buffer, 0, 5000)) // closing ends a read that waits
            assertFalse(stream.open)

            try { WifiDial.connect(pairing(), home, server.localPort); fail("another PC was trusted") } catch (_: IOException) { }
        }
        try { WifiDial.connect(pairing(certificate), home, server.localPort); fail("nobody is there") } catch (_: IOException) { }
    }
}
