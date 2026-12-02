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
 * 首页：Google 原生 Photo Picker，最多选择两个视频。
 * 选择结果交给 CompositionActivity 做双轨裁剪和合成导出。
 */
class MainActivity : AppCompatActivity() {

    companion object {
        private const val TAG = "MainActivity"
        private const val MAX_VIDEO_COUNT = 2
    }

    private lateinit var pickVideosLauncher: ActivityResultLauncher<PickVisualMediaRequest>

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        pickVideosLauncher = registerForActivityResult(
            ActivityResultContracts.PickMultipleVisualMedia(MAX_VIDEO_COUNT)
        ) { uris: List<Uri> ->
            if (uris.isEmpty()) {
                Log.i(TAG, "用户取消了选择")
                return@registerForActivityResult
            }

            val selected = uris.take(MAX_VIDEO_COUNT)
            val names = ArrayList<String>()
            selected.forEach { uri ->
                names.add(queryDisplayName(uri))
            }
            Log.i(TAG, "选中视频：$selected")

            startActivity(
                Intent(this, CompositionActivity::class.java).apply {
                    putStringArrayListExtra(
                        CompositionActivity.EXTRA_VIDEO_URIS,
                        ArrayList(selected.map(Uri::toString)),
                    )
                    putStringArrayListExtra(
                        CompositionActivity.EXTRA_VIDEO_NAMES,
                        names,
                    )
                }
            )
        }

        setContentView(R.layout.activity_main)

        findViewById<Button>(R.id.btnPickVideo).setOnClickListener {
            pickVideosLauncher.launch(
                PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.VideoOnly)
            )
        }
    }

    private fun queryDisplayName(uri: Uri): String {
        try {
            contentResolver.query(
                uri,
                arrayOf(OpenableColumns.DISPLAY_NAME),
                null,
                null,
                null,
            )?.use { cursor ->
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