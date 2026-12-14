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
import androidx.core.content.IntentCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File

class MainActivity : ComponentActivity() {
    private val model: ChatModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        if (savedInstanceState == null) receive(intent)
        setContent { BotApp(model) }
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

class ChatModel(app: Application) : AndroidViewModel(app) {
    private val file = AtomicFile(File(app.filesDir, "conversations.json"))
    private val _workspace = MutableStateFlow<Workspace?>(null)
    val workspace = _workspace.asStateFlow()
    private val saves = Channel<Workspace>(Channel.CONFLATED)
    private val ready = CompletableDeferred<Unit>()
    private var wake: Job? = null
    private var editing: String? = null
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
        viewModelScope.launch(Dispatchers.IO) {
            var committed = files.privateCopies()
            for (snapshot in saves) {
                try {
                    val data = WorkspaceStorage.encode(snapshot).toByteArray()
                    val output = file.startWrite()
                    try {
                        output.write(data)
                        file.finishWrite(output)
                    } catch (e: Exception) {
                        file.failWrite(output)
                        throw e
                    }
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
        viewModelScope.launch {
            val state = try {
                withContext(Dispatchers.IO) {
                    cover = getApplication<Application>().resources.openRawResource(R.raw.lighthouse).use {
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
        }
    }

    fun retrySave() {
        issue = null
        _workspace.value?.let { saves.trySend(it) }
    }

    private fun publish(state: Workspace) {
        val old = _workspace.value
        _workspace.value = state
        saves.trySend(state)
        if (old == null || old.offline != state.offline ||
            old.chats.values.map { it.playing } != state.chats.values.map { it.playing }) {
            wake?.cancel()
            if (!state.offline) {
                val next = state.chats.values.mapNotNull { it.playing }.minOfOrNull { it.started + it.duration }
                if (next != null) wake = viewModelScope.launch {
                    delay((next - now()).coerceAtLeast(1))
                    wake = null
                    change { it }
                }
            }
        }
    }

    fun change(transform: (Workspace) -> Workspace) {
        val next = transform(_workspace.value ?: return).advance(now(), editing)
        if (_workspace.value != next) publish(next)
    }

    fun update(id: String = current, action: (Conversation) -> Conversation) = change { it.update(id, action) }

    fun draft(id: String, action: (Draft) -> Draft) = update(id) { it.copy(draft = action(it.draft)) }

    fun open(contact: String) {
        require(contact in contacts)
        current = contact
    }

    fun hold(id: String?) {
        editing = id
        change { it }
    }

    fun send(id: String = current, fromShare: Boolean = false) {
        change { it.submit(id, now(), fromShare) }
        if (fromShare) shareRequested = false
        current = id
        scrollRequest++
    }

    fun receive(text: String, uris: List<Uri>) {
        viewModelScope.launch {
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
        viewModelScope.launch {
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
