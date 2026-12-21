package com.videopreview.sdk.preview

import android.content.Context
import android.util.AttributeSet
import android.view.SurfaceView

/**
 * SDK 中唯一保留的自定义 View：视频预览输出 Surface。
 *
 * 它只承载 SurfaceHolder，不负责缩略图、按钮、游标等宿主 UI。
 * 宿主可以直接在布局中使用，也可以把这个类替换成普通 SurfaceView。
 */
class VideoPreviewView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : SurfaceView(context, attrs, defStyleAttr)