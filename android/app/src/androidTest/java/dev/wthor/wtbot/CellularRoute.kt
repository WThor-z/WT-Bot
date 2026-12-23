package dev.wthor.wtbot

import android.app.Application
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Bundle
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import kotlinx.coroutines.*
import java.io.File
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit

/** Bind only the debug app. ADB and the user's other apps keep their original route. */
internal object CellularRoute {
    private fun cellular(caps: NetworkCapabilities?) = caps != null &&
        caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) &&
        !caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
        !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) &&
        caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
        caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)

    private fun report(text: String) {
        InstrumentationRegistry.getInstrumentation().sendStatus(2, Bundle().apply {
            putString("stream", "WT cellular | $text\n")
        })
    }

    suspend fun exercise(live: Boolean) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as Application
        check(context.packageName.endsWith(".debug"))
        check(RemoteClient(context).load() == null) { "Use an unpaired test installation" }
        val input = File(context.cacheDir, "wtbot-cellular.invite")
        val code = try {
            check(input.length() in 1L..2048L) { "Missing cellular test invitation" }
            input.readText().trim()
        } finally {
            input.delete()
        }
        val invite = RemoteInvite.parse(code)
        check(invite.host.isEmpty() && invite.relay != null) { "Use a relay-only invitation" }
        val manager = checkNotNull(context.getSystemService(ConnectivityManager::class.java))
        val original = manager.boundNetworkForProcess
        val ready = ArrayBlockingQueue<Network>(1)
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                if (cellular(caps)) ready.offer(network)
            }
        }
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_CELLULAR)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            .build()
        manager.requestNetwork(request, callback)
        try {
            val mobile = checkNotNull(ready.poll(25, TimeUnit.SECONDS)) { "No validated cellular network" }
            check(manager.bindProcessToNetwork(mobile)) { "Cellular binding refused" }
            fun verify() {
                check(manager.boundNetworkForProcess == mobile && cellular(manager.getNetworkCapabilities(mobile))) {
                    "Cellular network lost or process binding changed"
                }
            }
            verify()
            report("Bound to validated cellular network")
            withContext(Dispatchers.Main) {
                // Launch the debug activity from the device or adb while the
                // runner waits. Some phones freeze background test processes.
                val monitor = ActivityLifecycleMonitorRegistry.getInstance()
                val activity = withTimeout(40_000) {
                    var current: MainActivity? = null
                    while (current == null) {
                        current = monitor.getActivitiesInStage(Stage.RESUMED).filterIsInstance<MainActivity>().firstOrNull()
                        if (current == null) delay(50)
                    }
                    current
                }
                chat(activity.model, code, live)
            }
            verify()
            report("Finished on validated cellular network")
        } finally {
            manager.bindProcessToNetwork(original)
            manager.unregisterNetworkCallback(callback)
        }
    }

    private suspend fun chat(model: ChatModel, code: String, live: Boolean) {
        val sync = model.desktop
        fun state() = checkNotNull(model.workspace.value)
        suspend fun until(timeout: Long = 40_000, ready: () -> Boolean) {
            withTimeout(timeout) {
                while (!ready()) {
                    check(model.issue == null) { model.issue.orEmpty() }
                    check(sync.problem == null) { sync.problem.orEmpty() }
                    delay(30)
                }
            }
        }
        try {
            until { model.workspace.value != null && !sync.busy }
            sync.pair(code)
            until { sync.connected && !sync.busy }
            val device = checkNotNull(sync.device)
            check(device.preferRelay && device.host.isEmpty() && !sync.canManage)
            check(RemoteClient(InstrumentationRegistry.getInstrumentation().targetContext).load() == device)
            val id = desktopContact(device.pin, if (live) "android-live" else "reader")
            model.open(id)
            fun chat() = state()[id]
            fun works() = checkNotNull(chat().desktop).works
            until { chat().desktop?.initialized == true }
            report("Relay paired and history loaded")
            val before = works().size
            val message = if (live) "请仅原样输出这一行测试代号，不要解释：青松-7284"
                else "这是一条只用手机移动数据发送的消息，等中继重新连接后只收一次。"
            model.change { it.setOffline(true, now()) }
            model.draft(id) { Draft(text = message) }
            model.send()
            model.awaitSaved()
            val request = chat().queue.single().id
            model.change { it.setOffline(false, now()) }
            var observed = false
            until(if (live) 130_000 else 60_000) {
                if (!observed && sync.issue(id) != null) {
                    report("Connection interrupted, waiting for automatic recovery")
                    observed = true
                }
                works().any { it.requestId == request && it.finished }
            }
            val result = works().single { it.requestId == request }
            check(result.state == "done") { "Unexpected final state: ${result.state}" }
            check(result.reply?.text?.trim() == if (live) "青松-7284" else "收到：$message")
            check(works().size == before + 1 && chat().queue.isEmpty())
            report("Reply verified, one work, empty send queue, observed interruption=$observed")
            if (!live) {
                model.draft(id) { Draft(text = "逐字处理这段较长的消息".repeat(12)) }
                model.send()
                until { works().last().state == "admitted" }
                val draft = "保留这个草稿"
                model.draft(id) { Draft(text = draft) }
                sync.stop(chat())
                until { works().last().finished }
                check(works().last().state == "stopped" && chat().draft.text == draft)
                report("Stop verified and draft retained")
            }
            model.awaitSaved()
        } finally {
            if (sync.device != null && !sync.busy) {
                sync.forget()
                withTimeout(8_000) { while (sync.busy) delay(25) }
                check(sync.device == null)
            }
        }
    }
}
