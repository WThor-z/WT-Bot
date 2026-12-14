package dev.wthor.wtbot

import android.media.MediaPlayer
import androidx.compose.runtime.*
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import kotlinx.coroutines.delay
import java.io.File

@Composable
fun AudioPlayer(file: File) {
    var ready by remember(file) { mutableStateOf(false) }
    var playing by remember(file) { mutableStateOf(false) }
    var error by remember(file) { mutableStateOf(false) }
    var time by remember(file) { mutableIntStateOf(0) }
    val player = remember(file) { MediaPlayer() }
    DisposableEffect(player) {
        try {
            player.setDataSource(file.absolutePath)
            player.setOnPreparedListener { ready = true }
            player.setOnErrorListener { _, _, _ -> error = true; playing = false; true }
            player.setOnCompletionListener { playing = false; time = 0 }
            player.prepareAsync()
        } catch (_: Exception) { error = true }
        onDispose { player.release() }
    }
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) {
        if (playing) {
            player.pause()
            playing = false
        }
    }
    LaunchedEffect(playing) {
        while (playing) {
            time = player.currentPosition / 1000
            delay(200)
        }
    }
    if (error) Label("无法播放这段录音", color = Danger)
    else Pill(if (!ready) "正在加载…" else if (playing) "暂停 · ${time}s" else "播放 · ${(player.duration / 1000).coerceAtLeast(1)}s",
        if (playing) G.Stop else G.Play, enabled = ready) {
        if (playing) player.pause() else player.start()
        playing = !playing
    }
}
