package dev.wthor.wtbot

import android.app.Application
import android.graphics.BitmapFactory
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.util.AtomicFile
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.core.content.IntentCompat
import androidx.lifecycle.AndroidViewModel
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import java.io.File

class MainActivity : ComponentActivity() {
    private val owner: ChatOwner by viewModels()
    internal val model get() = owner.model

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        if (savedInstanceState == null) receive(intent)
        setContent { BotApp(model) }
    }

    override fun onStart() {
        super.onStart()
        model.desktop.foreground(true)
    }

    override fun onResume() {
        super.onResume()
        model.desktop.background.checkNotifications()
    }

    override fun onStop() {
        model.desktop.foreground(false)
        super.onStop()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        receive(intent)
    }

    private fun receive(intent: Intent) {
        if (intent.action != Intent.ACTION_SEND && intent.action != Intent.ACTION_SEND_MULTIPLE) return
        val text = intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString().orEmpty()
        val streams = if (intent.action == Intent.ACTION_SEND_MULTIPLE) {
            IntentCompat.getParcelableArrayListExtra(intent, Intent.EXTRA_STREAM, Uri::class.java).orEmpty()
        } else listOfNotNull(IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java))
        val uris = streams.ifEmpty {
            val clip = intent.clipData
            if (clip == null) emptyList() else (0 until clip.itemCount).mapNotNull { clip.getItemAt(it).uri }
        }
        model.receive(text, uris.distinct())
    }
}

// Configuration changes keep this lease. The service has an independent lease,
// so closing the last Activity cannot cancel a reply or create a second writer.
internal class ChatOwner(app: Application) : AndroidViewModel(app) {
    val model = ChatModel.acquire(app)
    override fun onCleared() = model.release()
}

class ChatModel private constructor(private val app: Application) {
    private var owners = 0
    private var releasing: Job? = null
    internal val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    companion object {
        // Activity and Service lifecycle callbacks run on the main thread.
        private var shared: ChatModel? = null

        internal fun acquire(app: Application): ChatModel {
            val model = shared ?: ChatModel(app).also { shared = it }
            model.releasing?.cancel()
            model.owners++
            return model
        }
    }

    internal fun release() {
        check(owners > 0)
        if (--owners != 0) return
        releasing = scope.launch {
            // Drain the last conflated save, including a terminal background
            // receipt. Never retain the workspace indefinitely on a disk error.
            withTimeoutOrNull(5_000) {
                // A pending start may still be between startForegroundService and onCreate.
                snapshotFlow { !desktop.background.requested || desktop.background.running }.first { it }
                awaitSaved()
            }
            if (owners == 0 && shared === this@ChatModel) {
                shared = null
                scope.cancel()
            }
        }
    }

    private val file = AtomicFile(File(app.filesDir, "conversations.json"))
    private val _workspace = MutableStateFlow<Workspace?>(null)
    val workspace = _workspace.asStateFlow()
    private data class Save(val version: Long, val snapshot: Workspace)
    private val saves = Channel<Save>(Channel.CONFLATED)
    private var version = 0L
    private val saved = MutableStateFlow(0L)
    internal val desktop = DesktopSync(this, app)
    private val ready = CompletableDeferred<Unit>()
    private var wake: Job? = null
    // Only retain this data-only editor across Activity recreation. Other
    // sheets can hold callbacks tied to the old Activity.
    internal var queueEditor by mutableStateOf<Sheet.EditQueued?>(null)
    private val files = LocalFiles(app)
    lateinit var cover: ImageBitmap
        private set
    var pages by mutableStateOf(emptyList<Page>())
    var visits by mutableStateOf(emptyList<ChatLocation>())
    var jump by mutableStateOf<ChatJump?>(null)
    var issue by mutableStateOf<String?>(null)
        private set
    var notice by mutableStateOf<String?>(null)
    var importing by mutableStateOf(false)
        private set
    var current by mutableStateOf("")
        private set
    var shareRequested by mutableStateOf(false)
    var scrollRequest by mutableIntStateOf(0)
        private set

    init {
        scope.launch(Dispatchers.IO) {
            var committed = files.privateCopies()
            for ((revision, snapshot) in saves) {
                try {
                    val data = WorkspaceStorage.encode(snapshot).toByteArray()
                    val output = file.startWrite()
                    try {
                        output.write(data)
                        output.fd.sync()
                        file.finishWrite(output)
                        check(file.baseFile.length() == data.size.toLong() && !File(file.baseFile.path + ".new").exists())
                    } catch (e: Exception) {
                        file.failWrite(output)
                        throw e
                    }
                    saved.value = revision
                    val retained = snapshot.attachmentKeys()
                    files.prune(committed - retained)
                    committed = retained
                } catch (_: Exception) {
                    withContext(Dispatchers.Main) { issue = "保存失败，请检查手机剩余空间后重试。" }
                }
            }
        }
        load()
    }

    fun load() {
        issue = null
        scope.launch {
            val state = try {
                withContext(Dispatchers.IO) {
                    cover = app.resources.openRawResource(R.raw.lighthouse).use {
                        BitmapFactory.decodeStream(it).asImageBitmap()
                    }
                    if (file.baseFile.exists() || File(file.baseFile.path + ".bak").exists()) WorkspaceStorage.decode(file.readFully().decodeToString())
                    else SampleContent.initial()
                }
            } catch (_: Exception) {
                issue = "无法读取本机聊天记录，原文件已保留。"
                return@launch
            }
            current = state.active
            shareRequested = state.shared != null
            publish(state.advance(now()))
            ready.complete(Unit)
            desktop.restore()
        }
    }

    fun retrySave() {
        issue = null
        _workspace.value?.let { saves.trySend(Save(version, it)) }
    }

    // A conflated later snapshot includes the same frozen request until a host receipt arrives.
    internal suspend fun awaitSaved() {
        val expected = version
        saved.first { it >= expected }
    }

    private fun publish(state: Workspace) {
        val old = _workspace.value
        _workspace.value = state
        saves.trySend(Save(++version, state))
        desktop.reconcile()
        if (old == null || old.offline != state.offline ||
            old.chats.values.map { it.playing } != state.chats.values.map { it.playing }) {
            wake?.cancel()
            if (!state.offline) {
                val next = state.chats.values.mapNotNull { it.playing }.minOfOrNull { it.started + it.duration }
                if (next != null) wake = scope.launch {
                    delay((next - now()).coerceAtLeast(1))
                    wake = null
                    change { it }
                }
            }
        }
    }

    fun change(transform: (Workspace) -> Workspace) {
        val next = transform(_workspace.value ?: return).advance(now())
        if (_workspace.value != next) publish(next)
    }

    fun update(id: String = current, action: (Conversation) -> Conversation) = change { it.update(id, action) }

    fun draft(id: String, action: (Draft) -> Draft) = update(id) { it.copy(draft = action(it.draft)) }

    fun open(contact: String) {
        require(workspace.value?.chats?.containsKey(contact) == true)
        current = contact
        if (workspace.value?.chats?.get(contact)?.desktop != null) desktop.retryIfNeeded()
        desktop.reconcile()
    }

    fun finishQueueEdit(editor: Sheet.EditQueued, text: String?): Boolean {
        if (queueEditor !== editor) return false
        val pending = editor.pending
        val draft = if (text == null) pending.draft else pending.draft.copy(text = text)
        val chat = workspace.value?.chats?.get(editor.contact) ?: return false
        if (text != null && chat.desktop != null && !draft.desktopReady) return false
        update(editor.contact) {
            it.editQueued(pending.copy(draft = draft, held = false))
        }
        queueEditor = null
        desktop.wake(editor.contact)
        return true
    }

    fun send(id: String = current, fromShare: Boolean = false) {
        val state = workspace.value ?: return
        val target = state[id]
        target.desktop?.let {
            if (desktop.device?.pin != it.pin || desktop.revoked) {
                notice = "请先在设置中连接对应的桌面"
                return
            }
            val content = if (fromShare) state.shared else target.draft
            if (content?.desktopReady != true) {
                notice = "桌面私聊仅支持 256 KiB 以内的纯文本，请移除附件或引用。"
                return
            }
            if (target.queue.size >= DESKTOP_QUEUE_LIMIT) {
                notice = "待发消息已满，请先处理排队内容。"
                return
            }
        }
        change { current ->
            val submitted = current.submit(id, now(), fromShare)
            val device = desktop.device
            // The first online message goes straight to the durable outbox.
            // Publish an editable queue only when a send really has to wait.
            if (submitted !== current && device != null && desktop.connected && !current.offline &&
                target.desktop?.initialized == true && target.queue.isEmpty()
            ) submitted.update(id) { it.freezeDesktop(device.deviceId) }
            else submitted
        }
        if (fromShare) shareRequested = false
        open(id)
        desktop.wake(id)
        scrollRequest++
    }

    fun receive(text: String, uris: List<Uri>) {
        scope.launch {
            ready.await()
            if (_workspace.value?.shared != null) {
                shareRequested = true
                notice = "还有一份分享未处理，处理后请重新分享。"
                return@launch
            }
            import(uris) { attachments ->
                val draft = Draft(text, attachments)
                if (!draft.ready) {
                    notice = "没有可以分享的内容"
                    return@import
                }
                change { it.copy(shared = draft, shareTarget = null) }
                shareRequested = true
            }
        }
    }

    fun attach(id: String, uris: List<Uri>) {
        if (uris.isEmpty()) return
        import(uris) { added -> draft(id) { it.copy(files = it.files + added) } }
    }

    private fun import(uris: List<Uri>, onDone: (List<Attachment>) -> Unit) {
        if (importing) {
            notice = "正在处理上一份材料，请稍后重试。"
            return
        }
        importing = true
        scope.launch {
            try {
                val attached = withContext(Dispatchers.IO) { files.import(uris) }
                onDone(attached)
            } catch (e: Exception) {
                notice = if (e is IllegalArgumentException) "请选择不超过 9 个文件，每个最大 100 MB。" else "读取失败，请重新选择可访问的文件。"
            } finally {
                importing = false
            }
        }
    }
}
