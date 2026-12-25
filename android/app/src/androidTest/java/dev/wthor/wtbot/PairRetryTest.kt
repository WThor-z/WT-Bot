package dev.wthor.wtbot

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket
import java.util.Base64

class PairRetryTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    @Test fun interruptedRelayHandshakeKeepsTheCodeForManualRetry() {
        val model = ui.activity.model
        check(ui.activity.packageName.endsWith(".debug"))
        ui.waitUntil(10_000) { model.workspace.value != null && !model.desktop.busy }
        check(model.desktop.device == null)
        ui.onNodeWithContentDescription("打开侧栏").performClick()
        ui.onNodeWithText("设置").performClick()
        ui.onNodeWithText("桌面 Runtime").performClick()
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            server.soTimeout = 5000
            val data = """
                {
                    "pin":"${"0".repeat(64)}",
                    "secret":"sample",
                    "relay":{
                        "url":"wss://127.0.0.1:${server.localPort}/",
                        "route":"${"R".repeat(43)}",
                        "access":"${"A".repeat(43)}"
                    }
                }
            """.trimIndent()
            val code = "wtbot2." + Base64.getUrlEncoder().withoutPadding().encodeToString(data.toByteArray())
            ui.onNode(hasSetTextAction()).performTextReplacement(code)
            val pair = ui.onNodeWithText("配对电脑")
            repeat(2) {
                pair.performScrollTo().assertIsEnabled().performClick()
                server.accept().use { peer ->
                    peer.soTimeout = 5000
                    assertTrue(peer.getInputStream().read(ByteArray(4096)) > 0)
                }
                ui.waitUntil(10_000) { model.desktop.problem != null && !model.desktop.busy }
                assertNull(model.desktop.device)
                assertFalse(model.desktop.problem!!.contains("正在重试"))
                assertTrue(model.desktop.problem!!.contains("配对电脑"))
                pair.assertIsEnabled()
            }
        }
    }
}
