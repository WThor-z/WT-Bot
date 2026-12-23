package dev.wthor.wtbot

import android.Manifest
import android.content.ActivityNotFoundException
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts.RequestPermission
import androidx.compose.runtime.Composable
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions

internal fun previewInvite(code: String): RemoteInvite? =
    if (code.isBlank() || code.length > 2048) null
    else try { RemoteInvite.parse(code) } catch (_: RemoteError) { null }

@Composable
internal fun PairScanner(enabled: Boolean, onCode: (String) -> Unit) {
    val model = LocalNav.current.model
    val scanner = rememberLauncherForActivityResult(ScanContract()) { result ->
        val code = result.contents?.trim() ?: return@rememberLauncherForActivityResult
        // Never open URLs or submit the secret automatically. Show the peer for confirmation.
        if (previewInvite(code) == null) {
            onCode("")
            model.notice = "这不是有效的 WT-Bot 配对码，请重新扫码或粘贴配对码。"
        } else onCode(code)
    }
    val access = rememberLauncherForActivityResult(RequestPermission()) { granted ->
        if (!granted) {
            model.notice = "没有相机权限，仍可以粘贴配对码。"
        } else try {
            scanner.launch(ScanOptions().setDesiredBarcodeFormats(ScanOptions.QR_CODE)
                .setPrompt("扫描电脑显示的 WT-Bot 配对码")
                .setBeepEnabled(false).setOrientationLocked(false))
        } catch (_: ActivityNotFoundException) {
            model.notice = "无法启动相机，请粘贴配对码。"
        } catch (_: SecurityException) {
            model.notice = "相机不可用，请粘贴配对码。"
        }
    }
    Pill("扫描二维码", G.Camera, main = true, enabled = enabled) { access.launch(Manifest.permission.CAMERA) }
}
