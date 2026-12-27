package me.rerere.rikkahub.ui.activity

import android.Manifest
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.FileProvider
import me.rerere.rikkahub.BuildConfig
import me.rerere.rikkahub.RouteActivity
import me.rerere.rikkahub.utils.SharedFileGrants
import java.io.File
import java.util.UUID

private const val CAPTURE_PREFIX = "shortcut_camera_"

class ShortcutHandlerActivity : ComponentActivity() {
    private var photoURI: Uri? = null

    private val requestPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { isGranted ->
            if (isGranted) {
                launchCamera()
            } else {
                finish()
            }
        }

    private val takePictureLauncher = registerForActivityResult(ActivityResultContracts.TakePicture()) { success ->
        if (success) {
            photoURI?.let {
                // MOD: 照片在本应用自己的 provider 下，分享过滤会拒绝；在进程内登记这个随机文件名的 URI 才放行，
                // 外部应用伪造不了（见 SharedFileGrants）
                SharedFileGrants.process.grant(it.toString())
                val intent = Intent(this, RouteActivity::class.java).apply {
                    action = Intent.ACTION_SEND
                    putExtra(Intent.EXTRA_STREAM, it.toString())
                }
                startActivity(intent)
            }
        }
        finish()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestPermissionLauncher.launch(Manifest.permission.CAMERA)
    }

    private fun launchCamera() {
        // 文件名带随机 UUID，放行的 URI 才无法被外部应用猜到；上次没用掉的照片顺手清掉
        cacheDir.listFiles { file -> file.name.startsWith(CAPTURE_PREFIX) }?.forEach { it.delete() }
        val imageFile = File(cacheDir, "$CAPTURE_PREFIX${UUID.randomUUID()}.jpg")
        photoURI = FileProvider.getUriForFile(this, "${BuildConfig.APPLICATION_ID}.fileprovider", imageFile)
        photoURI?.let {
            takePictureLauncher.launch(it)
        } ?: finish()
    }
}
