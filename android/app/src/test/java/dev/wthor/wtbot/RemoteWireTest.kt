package dev.wthor.wtbot

import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.nio.file.Files
import java.security.KeyStore
import java.security.MessageDigest
import java.util.Base64
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket

class RemoteWireTest {
    private fun invite(pin: String = "0".repeat(64), port: Int = 9000, host: String = "127.0.0.1"): String {
        val payload = buildJsonObject {
            put("host", host)
            put("port", port)
            put("pin", pin)
            put("secret", "test-secret")
        }.toString().encodeToByteArray()
        return "wtbot1." + Base64.getUrlEncoder().withoutPadding().encodeToString(payload)
    }

    @Test fun scannerOnlyAcceptsBoundedPairingCodes() {
        assertEquals(9000, previewInvite(invite())?.port)
        for (invalid in listOf("", "https://example.invalid", "wtbot1.invalid", invite() + "A".repeat(2048)))
            assertNull(previewInvite(invalid))
    }

    @Test fun strictInvitationAndPrivateCredentials() {
        val valid = RemoteInvite.parse(invite())
        assertEquals(9000, valid.port)
        assertEquals("127.0.0.1", valid.host)
        assertFalse(valid.toString().contains("test-secret"))
        for (bad in listOf(
            invite("A".repeat(64)), invite("0".repeat(63)), invite(port = 0), invite(port = 65536),
            invite(host = "https://host/a"), "wtbot2." + invite().substringAfter("."), invite() + "=",
            "wtbot1.!", "wtbot1.e30",
        )) {
            val error = assertThrows(RemoteError::class.java) { RemoteInvite.parse(bad) }
            assertEquals("invalid_invite", error.code)
            assertFalse(error.toString().contains("test-secret"))
        }
        val d = valid.paired(buildJsonObject { put("token", "private-token"); put("deviceId", "test") })
        assertFalse(d.toString().contains("private-token"))
        assertEquals(d, RemoteDevice.decode(d.encode()))
    }

    private fun relayCode(url: String = "wss://relay.example.org/phone", port: Int? = null): String {
        val data = buildJsonObject {
            if (port != null) {
                put("host", "127.0.0.1")
                put("port", port)
            }
            put("pin", "0".repeat(64))
            put("secret", "test-secret")
            putJsonObject("relay") {
                put("url", url)
                put("route", "R".repeat(43))
                put("access", "A".repeat(43))
            }
        }
        return "wtbot2." + Base64.getUrlEncoder().withoutPadding().encodeToString(data.toString().encodeToByteArray())
    }

    @Test fun relayRouteRequiresWssAndSeparateGrantAfterPairing() {
        for (url in listOf("ws://example.org", "https://example.org", "wss://u@example.org",
            "wss://example.org/?token=x", "wss://example.org/#x", "wss://example.org:0", "wss://example.org:65536")) {
            assertNull(previewInvite(relayCode(url)))
        }
        assertNull(previewInvite(relayCode(port = -1)))
        val invite = RemoteInvite.parse(relayCode())
        assertTrue(invite.host.isEmpty())
        assertFalse(invite.relay.toString().contains("A".repeat(43)))
        val reply = buildJsonObject {
            put("deviceId", "test")
            put("token", "private")
            put("relayAccess", "B".repeat(43))
        }
        for (bad in listOf(JsonObject(reply - "relayAccess"), JsonObject(reply + ("relayAccess" to JsonPrimitive("A".repeat(43)))))) {
            assertThrows(RemoteError::class.java) { invite.paired(bad) }
        }
        val device = invite.paired(reply)
        assertTrue(device.preferRelay)
        assertEquals(device, RemoteDevice.decode(device.encode()))
        assertFalse(device.encode().decodeToString().contains("A".repeat(43)))
        val dual = RemoteInvite.parse(relayCode(port = 9000)).paired(reply)
        assertFalse(dual.preferRelay)
        dual.directUnavailable()
        assertTrue(dual.preferRelay)
        dual.probeDirect()
        assertFalse(dual.preferRelay)
    }

    @Test fun boundedStrictUtf8Frames() {
        fun read(bytes: ByteArray, length: Int = bytes.size): JsonElement {
            val frame = ByteArrayOutputStream()
            DataOutputStream(frame).apply { writeInt(length); write(bytes) }
            return RemoteWire.read(DataInputStream(frame.toByteArray().inputStream()))
        }
        assertEquals(JsonPrimitive("消息"), read("""{"data":"消息"}""".encodeToByteArray()))
        for (size in listOf(-1, 0, 8 * 1024 * 1024 + 1)) {
            assertThrows(RemoteError::class.java) { read(byteArrayOf(), size) }
        }
        for (invalid in listOf("{}", "{", "[]", """{"data":[],"error":"busy"}""", """{"error":"raw message"}""")) {
            assertThrows(RemoteError::class.java) { read(invalid.encodeToByteArray()) }
        }
        assertThrows(RemoteError::class.java) {
            read("""{"data":"""".encodeToByteArray() + byteArrayOf(-1) + """"}""".encodeToByteArray())
        }
        val error = assertThrows(RemoteError::class.java) { read("""{"error":"unauthorized"}""".encodeToByteArray()) }
        assertEquals("unauthorized", error.code)
        val large = assertThrows(RemoteError::class.java) {
            runBlocking {
                val d = RemoteDevice("127.0.0.1", 1, "0".repeat(64), "test", "private")
                RemoteWire.request(d, buildJsonObject { put("text", "中".repeat(180_000)) })
            }
        }
        assertEquals("too_large", large.code)
    }

    @Test fun handshakePinsOneSelfSignedCertificateBeforePairing() = runBlocking {
        server({ socket ->
            val request = socket.request()
            assertEquals("pair", request["command"]?.jsonPrimitive?.content)
            assertEquals("test-secret", request["secret"]?.jsonPrimitive?.content)
            assertEquals("安卓", request["name"]?.jsonPrimitive?.content)
            socket.reply("""{"deviceId":"phone","token":"private"}""")
        }) { port ->
            val device = RemoteWire.pair(RemoteInvite.parse(invite(identity.pin, port)), "安卓")
            assertEquals("phone", device.deviceId)
            assertEquals(port, device.port)
        }

        server({ socket ->
            val received = try {
                socket.inputStream.read()
            } catch (failure: SocketTimeoutException) {
                throw failure
            } catch (_: IOException) {
                -1
            }
            assertEquals("application data was sent to an untrusted certificate", -1, received)
        }) { port ->
            val failure = runCatching { RemoteWire.pair(RemoteInvite.parse(relayCode(port = port)), "安卓") }
                .exceptionOrNull()
            assertEquals("tls_error", (failure as? RemoteError)?.code)
        }
    }

    @Test fun interruptedHandshakeDoesNotPermanentlyBlockReconnect() = runBlocking {
        server({ it.close() }) { port ->
            val failure = runCatching { RemoteWire.pair(RemoteInvite.parse(relayCode(port = port)), "安卓") }
                .exceptionOrNull()
            assertEquals("network_error", (failure as? RemoteError)?.code)
        }
    }

    @Test fun authenticatedWatchSkipsPingsAndEndsWithFinalState() = runBlocking {
        server({ socket ->
            val envelope = socket.request()
            assertEquals("private", envelope["token"]?.jsonPrimitive?.content)
            val request = envelope.getValue("request").jsonObject
            assertEquals("watch", request.getValue("command").jsonPrimitive.content)
            assertEquals("first", request.getValue("id").jsonPrimitive.content)
            socket.reply("""{"event":"ping"}""")
            socket.reply("""{"event":"state","work":{"workId":"first","finishedAtMs":null}}""")
            socket.reply("""{"event":"progress","workId":"first","epoch":1,"seq":1,"text":"正"}""")
            socket.reply("""{"event":"state","work":{"workId":"first","finishedAtMs":123}}""")
        }) { port ->
            val events = mutableListOf<String>()
            val device = RemoteDevice("127.0.0.1", port, identity.pin, "phone", "private")
            RemoteWire.watch(device, "first") { events.add(it.getValue("event").jsonPrimitive.content) }
            assertEquals(listOf("state", "progress", "state"), events)
        }
    }

    @Test fun cancellationInterruptsBlockedWatchRead() = runBlocking {
        val ready = CompletableDeferred<Unit>()
        server({ socket ->
            socket.request()
            ready.complete(Unit)
            try {
                assertEquals(-1, socket.inputStream.read())
            } catch (failure: SocketTimeoutException) {
                throw failure
            } catch (_: IOException) {
                // Immediate close may also terminate TLS without a close_notify alert.
            }
        }) { port ->
            val device = RemoteDevice("127.0.0.1", port, identity.pin, "phone", "private")
            val job = launch { RemoteWire.watch(device, "first") {} }
            withTimeout(5_000) { ready.await() }
            withTimeout(2_000) { job.cancelAndJoin() }
        }
    }

    private suspend fun server(serve: (SSLSocket) -> Unit, run: suspend (Int) -> Unit) = coroutineScope {
        val address = InetAddress.getByName("127.0.0.1")
        identity.context.serverSocketFactory.createServerSocket(0, 1, address).use { listener ->
            listener.soTimeout = 5_000
            val task = async(Dispatchers.IO) {
                (listener.accept() as SSLSocket).use {
                    it.soTimeout = 5_000
                    serve(it)
                }
            }
            run(listener.localPort)
            task.await()
        }
    }

    private fun SSLSocket.request(): JsonObject {
        val input = DataInputStream(inputStream)
        val size = input.readInt()
        assertTrue(size in 1..512 * 1024)
        val bytes = ByteArray(size)
        input.readFully(bytes)
        return Json.parseToJsonElement(bytes.decodeToString()).jsonObject
    }

    private fun SSLSocket.reply(data: String) {
        val bytes = """{"data":$data}""".encodeToByteArray()
        DataOutputStream(outputStream).apply { writeInt(bytes.size); write(bytes); flush() }
    }

    private class Identity(val context: SSLContext, val pin: String)

    companion object {
        // Generate a disposable ECDSA identity with a SAN unrelated to the loopback address.
        private val identity by lazy {
            val dir = Files.createTempDirectory("wtbot-tls-").toFile()
            try {
                val path = File(dir, "test.p12")
                val tool = File(System.getProperty("java.home"), "bin/keytool")
                val password = "temporary"
                val keytool = ProcessBuilder(
                    tool.absolutePath, "-genkeypair", "-alias", "test", "-keyalg", "EC", "-groupname", "secp256r1",
                    "-dname", "CN=wtbot.local", "-ext", "SAN=dns:wtbot.local", "-validity", "1",
                    "-storetype", "PKCS12", "-keystore", path.absolutePath, "-storepass", password,
                ).redirectErrorStream(true).start()
                val output = keytool.inputStream.bufferedReader().readText()
                check(keytool.waitFor() == 0) { output }
                val store = KeyStore.getInstance("PKCS12")
                path.inputStream().use { store.load(it, password.toCharArray()) }
                val managers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
                managers.init(store, password.toCharArray())
                val context = SSLContext.getInstance("TLS").apply { init(managers.keyManagers, null, null) }
                val digest = MessageDigest.getInstance("SHA-256").digest(store.getCertificate("test").encoded)
                Identity(context, digest.joinToString("") { "%02x".format(it) })
            } finally {
                dir.deleteRecursively()
            }
        }
    }
}
