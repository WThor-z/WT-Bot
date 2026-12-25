package dev.wthor.wtbot

import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.util.UUID

class RemoteClientTest {
    // Explicitly opt in with an invite from an isolated desktop test runtime.
    @Test fun pairPersistSendWatchAndRevoke() = runBlocking<Unit> {
        val args = InstrumentationRegistry.getArguments()
        val cellular = args.getString("wtbotCellular")
        if (cellular != null) {
            check(cellular == "offline" || cellular == "live")
            CellularRoute.exercise(cellular == "live")
            return@runBlocking
        }
        val invite = args.getString("wtbotInvite")
        assumeTrue(!invite.isNullOrBlank())
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        check(context.packageName.endsWith(".debug"))
        val client = RemoteClient(context)
        check(client.load() == null) { "Use a dedicated, unpaired debug installation" }
        var paired = client.pair(requireNotNull(invite), "Android integration test")
        val list = buildJsonObject { put("command", "list") }
        try {
            val restarted = RemoteClient(context)
            assertEquals(paired, restarted.load())
            val url = readBotCatalog { restarted.request(paired, it) }.relayUrl
            if (InstrumentationRegistry.getArguments().getString("wtbotUpgradeRelay") == "true") {
                requireNotNull(url)
                assertNull(paired.relay)
                val old = paired
                val first = restarted.enableRelay(old, url)
                assertEquals(old, first.copy(relay = null))
                paired = restarted.enableRelay(first, url)
                assertEquals(paired, restarted.load())
                val rotated = runCatching { restarted.request(first.copy(host = "127.0.0.1", port = 1), list) }.exceptionOrNull()
                assertEquals("relay_denied", (rotated as? RemoteError)?.code)
                // The paired LAN endpoint is still valid even after rotating grants.
                assertTrue(restarted.request(old, list).jsonArray.contains(JsonPrimitive("reader")))
            }
            val device = if (paired.relay != null && paired.host.isNotEmpty()) paired.copy(host = "127.0.0.1", port = 1) else paired
            val bots = restarted.request(device, list).jsonArray
            assertTrue(bots.contains(JsonPrimitive("reader")))
            if (device.relay != null) {
                assertTrue(device.preferRelay)
                // Without the explicit pin, the test relay's self-signed certificate
                // must fail through the public WSS provider before any grant is sent.
                if (device.relay.pin != null) {
                    val untrusted = RelayRoute.decode(JsonObject(device.relay.encode() - "pin"), "invalid_response")
                    val rejected = runCatching { restarted.request(device.copy(relay = untrusted), list) }.exceptionOrNull()
                    assertEquals("relay_tls_error", (rejected as? RemoteError)?.code)
                }
                val badRoute = RelayRoute.decode(
                    JsonObject(device.relay.encode() + ("pin" to JsonPrimitive("0".repeat(64)))), "invalid_response",
                )
                val outer = runCatching { restarted.request(device.copy(relay = badRoute), list) }.exceptionOrNull()
                assertEquals("relay_tls_error", (outer as? RemoteError)?.code)
                val wrongPin = runCatching { restarted.request(device.copy(pin = "0".repeat(64)), list) }.exceptionOrNull()
                assertEquals("tls_error", (wrongPin as? RemoteError)?.code)
            }

            val text = "这是一条来自安卓设备的私聊测试消息。"
            val submitted = restarted.request(device, buildJsonObject {
                put("command", "send")
                put("bot", "reader")
                put("text", text)
                put("requestId", UUID.randomUUID().toString())
            }).jsonObject
            val id = submitted.getValue("workId").jsonPrimitive.content
            var finalState: JsonObject? = null
            withTimeout(60_000) {
                restarted.watch(device, id) { frame ->
                    if (frame["event"] == JsonPrimitive("state")) {
                        val work = frame.getValue("work").jsonObject
                        assertEquals(id, work.getValue("workId").jsonPrimitive.content)
                        if (work["finishedAtMs"]?.jsonPrimitive?.longOrNull != null) finalState = work
                    }
                }
            }
            val saved = restarted.request(device, buildJsonObject {
                put("command", "get")
                put("id", id)
            }).jsonObject
            assertEquals(saved, finalState)
            assertEquals("收到：$text", saved.getValue("reply").jsonObject.getValue("text").jsonPrimitive.content)
        } finally {
            try {
                val revoked = client.request(paired, buildJsonObject { put("command", "unpair") })
                assertEquals(JsonPrimitive(true), revoked.jsonObject["ok"])
                val denied = runCatching { client.request(paired, list) }.exceptionOrNull()
                assertEquals(if (paired.host.isEmpty()) "relay_denied" else "unauthorized", (denied as? RemoteError)?.code)
                if (paired.relay != null && paired.host.isNotEmpty()) {
                    val fallback = runCatching { client.request(paired.copy(host = "127.0.0.1", port = 1), list) }.exceptionOrNull()
                    assertEquals("relay_denied", (fallback as? RemoteError)?.code)
                }
            } finally {
                client.forget()
                assertNull(client.load())
            }
        }
    }
}
