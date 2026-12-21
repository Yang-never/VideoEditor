package com.videopreview

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.util.Log
import android.widget.Button
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity

/**
 * 职责：
 * 首页 —— 说明文案 + “选择视频”按钮。
 * 用 Google 原生 Photo Picker（ActivityResultContracts.PickVisualMedia）选取视频，
 * 系统进程负责读媒体库并把 content:// URI 的临时读权限授予本应用，因此**不需要任何存储权限**。
 *
 * 版本兼容：
 * Activity 1.8.2 的 PickVisualMedia 会在系统支持时走 Photo Picker
 * （MediaStore.ACTION_PICK_IMAGES / ACTION_SYSTEM_FALLBACK_PICK_IMAGES），
 * 不支持时自动回退到 ACTION_OPEN_DOCUMENT（等价于规格里的原生 Intent 备选方案），
 * 所以这里一份代码即可覆盖全部 API 24+ 设备。
 */
class MainActivity : AppCompatActivity() {

    companion object {
        private const val TAG = "MainActivity"
    }

    private lateinit var pickVideoLauncher: ActivityResultLauncher<PickVisualMediaRequest>

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // 必须在 STARTED 之前注册，否则 launch 会抛 IllegalStateException
        pickVideoLauncher = registerForActivityResult(
            ActivityResultContracts.PickVisualMedia()
        ) { uri: Uri? ->
            if (uri == null) {
                Log.i(TAG, "用户取消了选择")
                return@registerForActivityResult
            }
            // 产物：一个 content:// URI（系统已授予本应用读取权限）+ 显示名
            val displayName = queryDisplayName(uri)
            val isImage = contentResolver.getType(uri)?.startsWith("image/") == true ||
                displayName.endsWith(".jpg", ignoreCase = true) ||
                displayName.endsWith(".jpeg", ignoreCase = true)
            Log.i(TAG, "选中视频：uri=$uri, name=$displayName")
            startActivity(
                Intent(this, PreviewActivity::class.java).apply {
                    putExtra(PreviewActivity.EXTRA_VIDEO_URI, uri.toString())
                    putExtra(PreviewActivity.EXTRA_VIDEO_NAME, displayName)
                    putExtra(PreviewActivity.EXTRA_LIVE_PHOTO, isImage)
                }
            )
        }

        setContentView(R.layout.activity_main)

        // 自动化/调试入口：带 extra_video_uri 启动时直接转发到预览页
        val forwardedUri = intent.getStringExtra(PreviewActivity.EXTRA_VIDEO_URI)
        if (!forwardedUri.isNullOrEmpty()) {
            startActivity(
                Intent(this, PreviewActivity::class.java).apply {
                    putExtra(PreviewActivity.EXTRA_VIDEO_URI, forwardedUri)
                    putExtra(
                        PreviewActivity.EXTRA_VIDEO_NAME,
                        intent.getStringExtra(PreviewActivity.EXTRA_VIDEO_NAME).orEmpty(),
                    )
                    putExtra(
                        PreviewActivity.EXTRA_AUTO_EXPORT,
                        intent.getBooleanExtra(PreviewActivity.EXTRA_AUTO_EXPORT, false),
                    )
                    putExtra(
                        PreviewActivity.EXTRA_LIVE_PHOTO,
                        intent.getBooleanExtra(PreviewActivity.EXTRA_LIVE_PHOTO, false),
                    )
                }
            )
            finish()
            return
        }

        findViewById<Button>(R.id.btnPickVideo).setOnClickListener {
            pickVideoLauncher.launch(
                PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageAndVideo)
            )
        }
    }

    /** 通过 ContentResolver 查 OpenableColumns.DISPLAY_NAME；失败就用 URI 末段兜底 */
    private fun queryDisplayName(uri: Uri): String {
        try {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        val index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                        if (index >= 0) {
                            val name = cursor.getString(index)
                            if (!name.isNullOrEmpty()) return name
                        }
                    }
                }
        } catch (exception: Throwable) {
            Log.w(TAG, "查询 displayName 失败，改用 URI 末段", exception)
        }
        return uri.lastPathSegment ?: uri.toString()
    }
}
