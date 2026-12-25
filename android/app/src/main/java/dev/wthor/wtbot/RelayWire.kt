package dev.wthor.wtbot

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.conscrypt.Conscrypt
import org.java_websocket.client.WebSocketClient
import org.java_websocket.drafts.Draft_6455
import org.java_websocket.handshake.ServerHandshake
import java.io.Closeable
import java.io.DataInputStream
import java.io.IOException
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URI
import java.nio.ByteBuffer
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLEngineResult.HandshakeStatus
import javax.net.ssl.SSLEngineResult.Status
import javax.net.ssl.SSLException
import javax.net.ssl.SSLSocket

private const val CHUNK = 16 * 1024

// Use the same TLS implementation across Android versions for public WSS.
// Keep the platform trust store and HTTPS name checks. Never change the process
// provider list or fall back to another provider after a handshake failure.
private val publicRelayTls by lazy {
    val available = try { Conscrypt.isAvailable() } catch (_: LinkageError) { false }
    if (available) SSLContext.getInstance("TLS", Conscrypt.newProvider()).apply { init(null, null, null) }
    else SSLContext.getDefault()
}

/** The outer WSS carries one stream of ciphertext. It never sees the desktop
 * pairing secret, the authenticated request or the visible response. */
internal class RelayWire(private val route: RelayRoute) : Closeable {
    private val uri = URI(route.url)
    private val tcp = Socket()
    private val incoming = ArrayBlockingQueue<Event>(8)
    private val terminal = AtomicReference<Event.Error?>()
    private sealed interface Event {
        data object Ready : Event
        class Bytes(val value: ByteBuffer) : Event
        class Error(val code: String) : Event
    }

    private val client = object : WebSocketClient(uri, Draft_6455(emptyList(), CHUNK), null, 10_000) {
        private var ready = false

        override fun onOpen(handshake: ServerHandshake) { send(route.connect()) }
        override fun onMessage(text: String) {
            if (ready || text.length > 2048) return fail("invalid_response")
            val message = runCatching { Json.parseToJsonElement(text) as? JsonObject }.getOrNull()
            when (message?.string("op")) {
                "ready" -> {
                    ready = true
                    offer(Event.Ready)
                }
                "error" -> fail(when (message.string("code")) {
                    "host_offline" -> "host_offline"
                    "denied" -> "relay_denied"
                    "busy" -> "busy"
                    else -> "relay_error"
                })
                else -> fail("invalid_response")
            }
        }
        override fun onMessage(bytes: ByteBuffer) {
            if (!ready || bytes.remaining() !in 1..CHUNK) return fail("invalid_response")
            // The reader thread applies backpressure instead of retaining a page of frames.
            val copy = ByteBuffer.allocate(bytes.remaining())
            copy.put(bytes).flip()
            offer(Event.Bytes(copy))
        }
        override fun onClose(code: Int, reason: String?, remote: Boolean) { fail("relay_error") }
        override fun onError(error: Exception?) { fail("relay_error") }
    }

    private fun offer(event: Event) {
        if (terminal.get() == null && !incoming.offer(event, 10, TimeUnit.SECONDS)) close()
    }
    private fun fail(code: String) {
        // The WebSocket writer may close the socket before onClose runs. Always
        // wake the TLS reader, preserving any queued response and the first error.
        val error = Event.Error(code)
        if (!terminal.compareAndSet(null, error)) return
        incoming.offer(error)
        runCatching { tcp.close() }
    }
    private fun next(seconds: Long): Event {
        val end = terminal.get()
        val event = if (end == null) incoming.poll(seconds, TimeUnit.SECONDS) ?: throw SocketTimeoutException()
            else incoming.poll() ?: end // A full queue may not have had room for the sentinel.
        if (event is Event.Error) throw RemoteError(event.code)
        return event
    }

    @Suppress("DEPRECATION") // Bind the already verified socket, so cancellation closes the original TCP descriptor.
    fun open(context: SSLContext, payload: ByteArray): DataInputStream {
        val port = if (uri.port < 0) 443 else uri.port
        val outer = route.pin?.let(::pinnedContext) ?: publicRelayTls
        tcp.connect(InetSocketAddress(uri.host, port), 10_000)
        tcp.tcpNoDelay = true
        val ssl = outer.socketFactory.createSocket(tcp, uri.host, port, true) as SSLSocket
        ssl.soTimeout = 10_000
        ssl.sslParameters = ssl.sslParameters.apply { endpointIdentificationAlgorithm = "HTTPS" }
        try { ssl.startHandshake() } catch (e: SSLException) {
            throw RemoteError(if (e.isTrustFailure()) "relay_tls_error" else "relay_handshake")
        }
        ssl.soTimeout = 35_000
        client.setSocket(ssl)
        client.connectionLostTimeout = 0
        client.connect()
        if (next(15) !is Event.Ready) throw RemoteError("invalid_response")
        val input = InnerTls(context.createSSLEngine(), {
            (next(30) as? Event.Bytes)?.value ?: throw RemoteError("invalid_response")
        }, { packet ->
            try { client.send(packet) } catch (_: RuntimeException) { throw RemoteError("relay_error") }
        })
        input.start(payload)
        return DataInputStream(input)
    }

    override fun close() {
        fail("relay_error")
        incoming.clear()
        incoming.offer(checkNotNull(terminal.get()))
    }
}

/** Same trust manager and 4-byte framing as direct TLS. Record boundaries
 * and WebSocket message boundaries are independent in both directions. */
private class InnerTls(
    private val engine: SSLEngine,
    private val receive: () -> ByteBuffer,
    private val transmit: (ByteArray) -> Unit,
) : InputStream() {
    private val cipherIn = ByteBuffer.allocate(4 * CHUNK).apply { limit(0) }
    private val cipherOut = ByteBuffer.allocate(2 * CHUNK)
    private val plain = ByteBuffer.allocate(2 * CHUNK).apply { limit(0) }
    private val empty = ByteBuffer.allocate(0)

    fun start(payload: ByteArray) {
        engine.useClientMode = true
        engine.enabledProtocols = engine.supportedProtocols.filter { it == "TLSv1.2" || it == "TLSv1.3" }.toTypedArray()
        engine.beginHandshake()
        handshake()
        for (src in listOf(ByteBuffer.allocate(4).apply { putInt(payload.size); flip() }, ByteBuffer.wrap(payload))) {
            while (src.hasRemaining()) {
                wrap(src)
                handshake()
            }
        }
    }

    private fun handshake() {
        while (true) when (engine.handshakeStatus) {
            HandshakeStatus.NEED_WRAP -> wrap(empty)
            HandshakeStatus.NEED_UNWRAP -> unwrap()
            HandshakeStatus.NEED_TASK -> (engine.delegatedTask ?: throw SSLException("No delegated task")).run()
            HandshakeStatus.NOT_HANDSHAKING, HandshakeStatus.FINISHED -> return
            else -> throw SSLException("Unexpected handshake state")
        }
    }

    private fun wrap(src: ByteBuffer) {
        cipherOut.clear()
        val result = engine.wrap(src, cipherOut)
        if (result.status != Status.OK || (result.bytesConsumed() == 0 && result.bytesProduced() == 0 &&
                result.handshakeStatus == HandshakeStatus.NOT_HANDSHAKING)) throw SSLException("TLS wrap failed")
        cipherOut.flip()
        while (cipherOut.hasRemaining()) transmit(ByteArray(minOf(CHUNK, cipherOut.remaining())).also { cipherOut.get(it) })
    }

    private fun unwrap() {
        while (true) {
            plain.compact()
            val result = engine.unwrap(cipherIn, plain)
            plain.flip()
            when (result.status) {
                Status.OK -> return
                Status.BUFFER_UNDERFLOW -> {
                    cipherIn.compact()
                    val part = receive()
                    if (part.remaining() > cipherIn.remaining()) throw SSLException("Large TLS record")
                    cipherIn.put(part).flip()
                }
                Status.CLOSED -> throw IOException("TLS closed")
                else -> throw SSLException("TLS unwrap failed")
            }
        }
    }

    override fun read(): Int {
        val one = ByteArray(1)
        read(one, 0, 1)
        return one[0].toInt() and 255
    }

    override fun read(dst: ByteArray, off: Int, len: Int): Int {
        if (len == 0) return 0
        while (!plain.hasRemaining()) {
            unwrap()
            handshake()
        }
        val size = minOf(len, plain.remaining())
        plain.get(dst, off, size)
        return size
    }
}
