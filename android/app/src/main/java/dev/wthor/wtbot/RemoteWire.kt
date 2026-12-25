package dev.wthor.wtbot

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.io.Closeable
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.security.GeneralSecurityException
import java.security.KeyStore
import java.security.MessageDigest
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.Base64
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLException
import javax.net.ssl.SSLPeerUnverifiedException
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

internal class RemoteError(val code: String) : IOException(code)

// Android may report a network reset during the handshake as SSLException.
// Only an actual trust failure should disable automatic reconnection.
internal fun SSLException.isTrustFailure(): Boolean =
    generateSequence<Throwable>(this) { it.cause }.take(12).any {
        it is SSLPeerUnverifiedException || it is GeneralSecurityException
    }

// Apply only to decoded peer data. Keep transport and cancellation failures
// intact, and never include a JSON excerpt in an error message.
internal inline fun <T> remoteData(read: () -> T): T = try {
    read()
} catch (_: IllegalArgumentException) {
    throw RemoteError("invalid_response")
} catch (_: NoSuchElementException) {
    throw RemoteError("invalid_response")
}

private const val REQUEST_LIMIT = 512 * 1024
private const val REPLY_LIMIT = 8 * 1024 * 1024
private const val INVITE_PREFIX = "wtbot1."
private const val RELAY_PREFIX = "wtbot2."
private val fingerprint = Regex("[0-9a-f]{64}")
private val errorCode = Regex("[a-zA-Z0-9_-]{1,64}")

internal fun JsonObject.string(key: String) =
    (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { it.isNotBlank() }

private fun JsonObject.port() =
    (get("port") as? JsonPrimitive)?.takeIf { !it.isString }?.intOrNull?.takeIf { it in 1..65535 }

private fun JsonObject.host() = string("host")?.takeIf {
    it.length <= 253 && it.none { c -> c.isWhitespace() || c.isISOControl() || c in "/\\@?#" }
}

internal fun JsonObject.pin() = string("pin")?.takeIf { fingerprint.matches(it) }

private fun decodeObject(bytes: ByteArray, error: String): JsonObject = try {
    Json.parseToJsonElement(bytes.decodeToString(throwOnInvalidSequence = true)).jsonObject
} catch (_: Exception) {
    // JSON decoding exceptions can contain excerpts of the invite or token.
    throw RemoteError(error)
}

internal class RemoteInvite private constructor(
    val host: String,
    val port: Int,
    val pin: String,
    private val secret: String,
    val relay: RelayRoute? = null,
) {
    fun request(name: String) = buildJsonObject {
        put("command", "pair")
        put("secret", secret)
        put("name", name)
    }

    fun paired(data: JsonElement): RemoteDevice {
        val result = data as? JsonObject ?: throw RemoteError("invalid_response")
        return RemoteDevice(
            host, port, pin,
            result.string("deviceId") ?: throw RemoteError("invalid_response"),
            result.string("token") ?: throw RemoteError("invalid_response"),
            relay?.paired(result),
        )
    }

    companion object {
        fun parse(code: String): RemoteInvite {
            fun invalid(): Nothing = throw RemoteError("invalid_invite")
            val text = code.trim()
            val prefix = if (text.startsWith(RELAY_PREFIX)) RELAY_PREFIX else INVITE_PREFIX
            if (text.length > 16 * 1024 || !text.startsWith(prefix)) invalid()
            val encoded = text.removePrefix(prefix)
            val bytes = try {
                Base64.getUrlDecoder().decode(encoded)
            } catch (_: IllegalArgumentException) {
                invalid()
            }
            if (Base64.getUrlEncoder().withoutPadding().encodeToString(bytes) != encoded) invalid()
            val root = decodeObject(bytes, "invalid_invite")
            val relay = if (prefix == RELAY_PREFIX) RelayRoute.decode(root["relay"], "invalid_invite") else null
            val direct = relay == null || "host" in root || "port" in root
            val allowed = mutableSetOf("pin", "secret")
            if (direct) allowed.addAll(listOf("host", "port"))
            if (relay != null) allowed.add("relay")
            if (root.keys != allowed) invalid()
            return RemoteInvite(
                if (direct) root.host() ?: invalid() else "", if (direct) root.port() ?: invalid() else 0,
                root.pin() ?: invalid(), root.string("secret") ?: invalid(), relay,
            )
        }
    }
}

internal data class RemoteDevice(
    val host: String,
    val port: Int,
    val pin: String,
    val deviceId: String,
    private val token: String,
    val relay: RelayRoute? = null,
) {
    override fun toString() = "RemoteDevice"

    // A failed LAN probe must not delay every poll while the phone is away.
    @Volatile private var retryDirectAt: Long? = null
    val preferRelay get() = relay != null && (host.isEmpty() ||
        retryDirectAt?.let { System.nanoTime() - it < 0 } == true)
    fun directUnavailable() { retryDirectAt = System.nanoTime() + 45_000_000_000L }
    fun probeDirect() { retryDirectAt = null }

    fun authorize(request: JsonObject) = buildJsonObject {
        put("token", token)
        put("request", request)
    }

    fun encode() = buildJsonObject {
        if (host.isNotEmpty()) {
            put("host", host)
            put("port", port)
        }
        relay?.let { put("relay", it.encode()) }
        put("pin", pin)
        put("deviceId", deviceId)
        put("token", token)
    }.toString().encodeToByteArray()

    companion object {
        fun decode(bytes: ByteArray): RemoteDevice {
            fun invalid(): Nothing = throw RemoteError("credentials_error")
            val root = decodeObject(bytes, "credentials_error")
            val relay = if ("relay" in root) RelayRoute.decode(root["relay"], "credentials_error") else null
            val direct = relay == null || "host" in root || "port" in root
            return RemoteDevice(
                if (direct) root.host() ?: invalid() else "", if (direct) root.port() ?: invalid() else 0,
                root.pin() ?: invalid(), root.string("deviceId") ?: invalid(), root.string("token") ?: invalid(), relay,
            )
        }
    }
}

// The invite identifies a particular self-signed certificate, independently of the LAN address.
// Only that DER certificate can become this connection's trust anchor.
private class DesktopTrust(private val expected: ByteArray) : X509TrustManager {
    override fun checkServerTrusted(chain: Array<out X509Certificate>, authType: String) {
        val leaf = chain.singleOrNull() ?: throw CertificateException()
        val actual = MessageDigest.getInstance("SHA-256").digest(leaf.encoded)
        if (!MessageDigest.isEqual(expected, actual) || leaf.subjectX500Principal != leaf.issuerX500Principal) {
            throw CertificateException()
        }
        leaf.checkValidity()
        try {
            leaf.verify(leaf.publicKey)
            val anchors = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
                load(null, null)
                setCertificateEntry("desktop", leaf)
            }
            val factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
            factory.init(anchors)
            factory.trustManagers.filterIsInstance<X509TrustManager>().single().checkServerTrusted(chain, authType)
        } catch (_: GeneralSecurityException) {
            throw CertificateException()
        } catch (_: IOException) {
            throw CertificateException()
        }
    }

    override fun checkClientTrusted(chain: Array<out X509Certificate>, authType: String): Nothing =
        throw CertificateException()

    override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
}

internal fun pinnedContext(pin: String): SSLContext {
    if (!fingerprint.matches(pin)) throw RemoteError("invalid_invite")
    val expected = ByteArray(32) { pin.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
    return SSLContext.getInstance("TLS").apply { init(null, arrayOf(DesktopTrust(expected)), null) }
}

internal object RemoteWire {
    private fun frame(request: JsonObject): ByteArray {
        val json = request.toString()
        if (json.length > REQUEST_LIMIT) throw RemoteError("too_large")
        val bytes = try {
            json.encodeToByteArray(throwOnInvalidSequence = true)
        } catch (_: IOException) {
            throw RemoteError("invalid_request")
        }
        if (bytes.size > REQUEST_LIMIT) throw RemoteError("too_large")
        return bytes
    }

    fun read(input: DataInputStream): JsonElement {
        val length = input.readInt()
        if (length !in 1..REPLY_LIMIT) throw RemoteError("invalid_response")
        val bytes = ByteArray(length)
        input.readFully(bytes)
        val envelope = decodeObject(bytes, "invalid_response")
        if (envelope.size != 1) throw RemoteError("invalid_response")
        envelope.string("error")?.takeIf(errorCode::matches)?.let { throw RemoteError(it) }
        return envelope["data"] ?: throw RemoteError("invalid_response")
    }

    // Blocking socket reads ignore thread interruption. Close the underlying socket directly
    // when the coroutine is cancelled, including during connect and TLS negotiation.
    private suspend fun <T> Closeable.io(block: () -> T): T = suspendCancellableCoroutine { continuation ->
        continuation.invokeOnCancellation { runCatching { close() } }
        continuation.resumeWith(runCatching(block))
    }

    private suspend fun <T> exchange(
        host: String,
        port: Int,
        pin: String,
        relay: RelayRoute?,
        device: RemoteDevice?,
        request: JsonObject,
        receive: suspend (next: suspend () -> JsonElement) -> T,
    ): T = withContext(Dispatchers.IO) {
        val payload = frame(request)
        try {
            val tls = pinnedContext(pin)
            Socket().use { tcp ->
                val direct = if (host.isEmpty() || device?.preferRelay == true) false else try {
                    tcp.io { tcp.connect(InetSocketAddress(host, port), if (relay == null) 10_000 else 1_500) }
                    true
                } catch (e: IOException) {
                    ensureActive()
                    if (relay == null) throw e
                    device?.directUnavailable()
                    false
                }
                // Only a failed connect may change the route. A bad TLS handshake,
                // authorization error or lost reply is never retried on another path here.
                if (!direct) {
                    tcp.close()
                    val route = relay ?: throw RemoteError("invalid_invite")
                    return@withContext RelayWire(route).use { link ->
                        val input = link.io { link.open(tls, payload) }
                        receive { link.io { read(input) } }
                    }
                }
                val socket = tcp.io { tls.socketFactory.createSocket(tcp, host, port, true) as SSLSocket }
                socket.use {
                    val input = tcp.io {
                        socket.soTimeout = 30_000
                        socket.enabledProtocols = socket.supportedProtocols.filter {
                            it == "TLSv1.2" || it == "TLSv1.3"
                        }.toTypedArray()
                        socket.startHandshake()
                        val output = DataOutputStream(socket.outputStream)
                        output.writeInt(payload.size)
                        output.write(payload)
                        output.flush()
                        DataInputStream(socket.inputStream)
                    }
                    receive { tcp.io { read(input) } }
                }
            }
        } catch (error: RemoteError) {
            throw error
        } catch (_: SocketTimeoutException) {
            throw RemoteError("timeout")
        } catch (e: SSLException) {
            ensureActive()
            throw RemoteError(if (e.isTrustFailure()) "tls_error" else "network_error")
        } catch (_: GeneralSecurityException) {
            throw RemoteError("tls_error")
        } catch (_: IOException) {
            ensureActive()
            throw RemoteError("network_error")
        } finally {
            payload.fill(0)
        }
    }

    suspend fun pair(invite: RemoteInvite, name: String): RemoteDevice =
        exchange(invite.host, invite.port, invite.pin, invite.relay, null, invite.request(name)) { invite.paired(it()) }

    suspend fun request(device: RemoteDevice, request: JsonObject): JsonElement =
        exchange(device.host, device.port, device.pin, device.relay, device, device.authorize(request)) { it() }

    suspend fun watch(device: RemoteDevice, id: String, onFrame: suspend (JsonObject) -> Unit) {
        val request = buildJsonObject { put("command", "watch"); put("id", id) }
        exchange(device.host, device.port, device.pin, device.relay, device, device.authorize(request)) { next ->
            while (true) {
                val frame = next() as? JsonObject ?: throw RemoteError("invalid_response")
                when (frame.string("event")) {
                    "ping" -> continue
                    "progress" -> {
                        remoteData {
                            require(frame.string("workId") == id)
                            for (key in listOf("epoch", "seq")) {
                                val number = frame.getValue(key).jsonPrimitive
                                require(!number.isString && number.long > 0)
                            }
                            require(frame.getValue("text").jsonPrimitive.isString)
                        }
                        onFrame(frame)
                    }
                    "state" -> {
                        val work = frame["work"] as? JsonObject ?: throw RemoteError("invalid_response")
                        if (work.string("workId") != id) throw RemoteError("invalid_response")
                        val finished = work["finishedAtMs"] as? JsonPrimitive
                        onFrame(frame)
                        if (finished != null && !finished.isString && finished.longOrNull != null) break
                    }
                    else -> throw RemoteError("invalid_response")
                }
            }
        }
    }
}
