package dev.wthor.wtbot

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.IntentFilter
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.Handler
import android.os.Looper
import androidx.core.content.ContextCompat
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.edit

private const val CHANNEL = "desktop-messages"
private const val NOTIFICATION = 1
private const val STOP = "dev.wthor.wtbot.STOP_BACKGROUND"

private fun Context.notificationsAvailable(): Boolean {
    val manager = getSystemService(NotificationManager::class.java) ?: return false
    return manager.areNotificationsEnabled() &&
        manager.getNotificationChannel(CHANNEL)?.importance != NotificationManager.IMPORTANCE_NONE
}

/** Only a visible Activity may request a start. The service never opens its own sockets. */
internal class DesktopBackground(private val app: Context, private val model: ChatModel) {
    private val preferences by lazy { app.getSharedPreferences("desktop-sync", Context.MODE_PRIVATE) }
    private val RemoteDevice.identity get() = "$pin/$deviceId"
    var enabled by mutableStateOf(false)
        private set
    var requested by mutableStateOf(false)
        private set
    private var service by mutableStateOf<DesktopConnectionService?>(null)
    val running get() = service != null
    var needsNotifications by mutableStateOf(false)
        private set

    fun restore(device: RemoteDevice) {
        enabled = preferences.getString("enabledFor", null) == device.identity
        checkNotifications()
    }

    fun checkNotifications() {
        if (!enabled && !needsNotifications) return
        needsNotifications = !app.notificationsAvailable()
        if (enabled && needsNotifications) changeEnabled(false)
    }

    fun changeEnabled(value: Boolean) {
        if (value) {
            val device = model.desktop.device ?: return
            if (model.desktop.revoked || model.desktop.paused) return
            needsNotifications = !app.notificationsAvailable()
            if (needsNotifications) return
            preferences.edit { putString("enabledFor", device.identity) }
            enabled = true
        } else disable()
        model.desktop.reconcile()
    }

    fun disable() {
        if (enabled) preferences.edit { remove("enabledFor") }
        enabled = false
        stop()
    }

    fun startIfEnabled() {
        if (!enabled || requested) return
        requested = true
        try {
            checkNotNull(app.startForegroundService(Intent(app, DesktopConnectionService::class.java)))
        } catch (_: IllegalStateException) {
            startFailed()
        } catch (_: SecurityException) {
            startFailed()
        }
    }

    fun startFailed() {
        disable()
        model.notice = "系统未允许后台连接，仍可在前台收发消息。"
    }

    fun attach(owner: DesktopConnectionService) {
        if (requested) service = owner else owner.stopSelf()
    }

    fun detach(owner: DesktopConnectionService) {
        if (service !== owner) return
        service = null
        requested = false
        model.desktop.reconcile()
    }

    fun stop() {
        requested = false
        service?.stopSelf()
        service = null
    }
}

class DesktopConnectionService : Service() {
    private lateinit var model: ChatModel
    private val main = Handler(Looper.getMainLooper())
    private val notificationChange = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) = model.desktop.background.checkNotifications()
    }
    private val recheck = object : Runnable {
        override fun run() {
            val background = model.desktop.background
            background.checkNotifications()
            if (background.running) main.postDelayed(this, 60_000)
        }
    }

    override fun onCreate() {
        super.onCreate()
        model = ChatModel.acquire(application)
        ContextCompat.registerReceiver(this, notificationChange, IntentFilter().apply {
            addAction(NotificationManager.ACTION_NOTIFICATION_CHANNEL_BLOCK_STATE_CHANGED)
            addAction(NotificationManager.ACTION_APP_BLOCK_STATE_CHANGED)
        }, ContextCompat.RECEIVER_NOT_EXPORTED)
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val background = model.desktop.background
        if (intent?.action == STOP) {
            background.changeEnabled(false)
            stopSelf(startId)
            return START_NOT_STICKY
        }
        // Promote before touching the network, including when a rapid toggle
        // has already cancelled the request while the service was starting.
        try {
            val notification = notification()
            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(NOTIFICATION, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_REMOTE_MESSAGING)
            } else {
                startForeground(NOTIFICATION, notification)
            }
            background.attach(this)
            main.removeCallbacks(recheck)
            main.post(recheck)
        } catch (_: RuntimeException) {
            background.startFailed()
            model.desktop.reconcile()
            stopSelf(startId)
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        main.removeCallbacks(recheck)
        unregisterReceiver(notificationChange)
        model.desktop.background.detach(this)
        stopForeground(STOP_FOREGROUND_REMOVE)
        model.release()
        super.onDestroy()
    }

    private fun notification(): Notification {
        val manager = checkNotNull(getSystemService(NotificationManager::class.java))
        manager.createNotificationChannel(NotificationChannel(CHANNEL, "桌面私聊", NotificationManager.IMPORTANCE_LOW).apply {
            setShowBadge(false)
        })
        check(notificationsAvailable())
        val open = PendingIntent.getActivity(this, 0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(this, 0,
            Intent(this, DesktopConnectionService::class.java).setAction(STOP), PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_desktop_sync)
            .setContentTitle("桌面私聊后台同步")
            .setContentText("网络中断后会自动重连，点按返回聊天。")
            .setContentIntent(open)
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(Notification.CATEGORY_SERVICE)
            .addAction(Notification.Action.Builder(null, "停止后台连接", stop).build())
            .apply {
                if (Build.VERSION.SDK_INT >= 31) setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
            }.build()
    }
}
