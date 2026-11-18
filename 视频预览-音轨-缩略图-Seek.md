# 视频预览（视频轨道 + 音轨轨道 + 视频缩略图轨道精确 Seek 同步预览）

> 分支：`videoThumbnail`  
> 基线：`video+audio+preview`  
> 技术栈：`MediaExtractor` + `MediaCodec` + `Surface` + `SurfaceTexture` + `AudioTrack` + `SurfaceView`  
> 本文按业务阶段讲原理，再附完整源代码；不包含 Gradle 和 AndroidManifest。

---

# 一、原理

## 1. 三条轨、两条解码链、一个主时钟

这个 Demo 处理的是同一个视频文件里的三部分内容：

```text
content:// URI
      │
      ├── 视频轨 ──→ MediaExtractor ──→ MediaCodec ──→ Surface ①
      │                                                │
      │                                                ▼
      │                                      SurfaceTexture
      │                                                │
      │                                                ▼
      │                                      ES3 + VAO 绘制
      │                                                │
      │                                                ▼
      │                                      Surface ② → 屏幕
      │
      ├── 音频轨 ──→ MediaExtractor ──→ MediaCodec ──→ PCM
      │                                                │
      │                                                ▼
      │                                           AudioTrack
      │                                                │
      │                                                ▼
      │                                       AudioFlinger → 扬声器
      │
      └── 缩略图 ──→ MediaMetadataRetriever ──→ 正方形 Bitmap
                                                       │
                                                       ▼
                                              ThumbnailTrackView
```

三条轨共享同一条时间轴，但职责不同：

| 轨道 | 数据 | 输出 | 时钟角色 |
|---|---|---|---|
| 视频轨 | 压缩视频帧 | Surface ① / 屏幕 | 从时钟，等待音频 |
| 音频轨 | 压缩音频帧 | PCM / 扬声器 | 主时钟 |
| 缩略图轨 | 抽帧图片 | 时间轴小图 + 游标 | 仅 UI，不参与播放时钟 |

核心同步原则：

```text
音频是主时钟
视频是跟随者
缩略图游标只是音频/视频时间的可视化
```

---

## 2. 总体结构

```mermaid
flowchart TB
    subgraph UI["主线程 / UI"]
        ACT["PreviewActivity"]
        TRACK["ThumbnailTrackView"]
        BTN["播放 / 暂停 / 循环"]
    end

    subgraph LOAD["缩略图线程"]
        CALC["ThumbnailTimelineCalculator"]
        LOADER["ThumbnailLoader"]
        MMR["MediaMetadataRetriever"]
    end

    subgraph PIPE["预览管线"]
        P["PreviewPipeline"]
        A["AudioPlayer"]
        V["VideoDecoder"]
    end

    subgraph RENDER["渲染线程"]
        EGLC["EglCore"]
        TR["TextureRenderer"]
        ST["SurfaceTexture"]
    end

    ACT --> TRACK
    ACT --> BTN
    ACT --> P
    ACT --> LOADER
    LOADER --> CALC
    LOADER --> MMR
    MMR --> LOADER
    LOADER --> TRACK
    P --> A
    P --> V
    V --> ST
    ST --> TR
    TR --> EGLC
```

线程分工：

| 线程 | 主要工作 |
|---|---|
| 主线程 | Activity、按钮、轨道触摸、游标 vsync |
| `VideoPreviewRender` | EGL/GL、`updateTexImage`、绘制、`swapBuffers` |
| `VideoDecoder` | 视频 dequeue/queue、PTS 等待、精确 seek |
| `AudioDecoder` | 音频 dequeue/queue、`AudioTrack.write`、seek |
| `thumbnail` | 后台取帧、centerCrop、Bitmap 回调 |

---

## 3. 业务阶段总表

| 阶段 | 做什么 | 线程 | 关键产物 |
|---|---|---|---|
| 0 选择视频 | Photo Picker 选 URI | 系统/主线程 | `content://` URI |
| 1 构造管线 | 创建 Surface 回调、渲染线程 | 主线程 | `PreviewPipeline` |
| 2 EGL/渲染器 | ES3、VAO/VBO、Surface ① | 渲染线程 | GL 资源、`SurfaceTexture` |
| 3 音频准备 | 选音轨、建 AudioTrack | 渲染线程 | `AudioInfo`、`AudioTrack` |
| 4 视频准备 | 选视频轨、configure codec | 渲染线程 | `VideoInfo`、codec |
| 5 默认暂停 | 音频不 play、视频只解首帧 | 音频/视频线程 | 首帧 + 暂停状态 |
| 6 缩略图计算 | 算张数、算抽帧时间 | 主线程 | `ThumbnailPlan` |
| 7 缩略图加载 | 后台取帧、centerCrop | 缩略图线程 | `List<Bitmap>` |
| 8 轨道 UI | 正方形小图、游标、触摸 | 主线程 | 时间轴交互 |
| 9 播放 | 音频主时钟、视频等待 | 音视频线程 | 同步播放 |
| 10 精确 Seek | 暂停、音频 seek、视频丢帧 | 音视频线程 | 目标帧 |
| 11 暂停/循环/重播 | 双端标志、generation | 主线程 + 解码线程 | 状态切换 |
| 12 释放 | 逆序释放生产者/EGL | 渲染线程 | 资源归还 |

---

## 4. 阶段 0：选择视频

Photo Picker 返回：

```text
content:// URI
displayName
```

产物交给 `PreviewActivity`：

```text
EXTRA_VIDEO_URI
EXTRA_VIDEO_NAME
```

要点：

- 使用系统 Photo Picker，不需要存储权限；
- `VideoOnly` 只展示视频；
- URI 的读取权限由系统临时授予。

---

## 5. 阶段 1：构造预览管线

`PreviewActivity.onCreate()`：

```kotlin
val pipeline = PreviewPipeline(this, surfaceView.holder)
pipeline.listener = this
previewPipeline = pipeline
pipeline.start(videoUri, autoPlay = false)
```

`PreviewPipeline` 做：

```text
1. 注册 SurfaceHolder.Callback
2. 创建 HandlerThread("VideoPreviewRender")
3. 创建 renderHandler
4. post startInternal
```

此时还没有 EGL、音频、视频解码器。

---

## 6. 阶段 2：EGL 与渲染器

渲染线程执行：

```mermaid
flowchart LR
    A["EglCore"] --> B["ES3 Context"]
    B --> C["TextureRenderer"]
    C --> D["SurfaceTexture"]
    D --> E["Surface ①"]
    C --> F["OES texture + VAO/VBO"]
    C --> G["窗口 EGLSurface"]
```

关键点：

- 固定使用 ES3 上下文；
- 1×1 pbuffer 保证没有窗口时也有 current surface；
- `SurfaceTexture` 是视频帧进入 GL 的入口；
- `Surface ①` 给 `MediaCodec` 作为输出目标；
- `onFrameAvailable` 回调注册到 `renderHandler`，保证 GL 在渲染线程执行。

---

## 7. 阶段 3：音频轨解析与 AudioTrack

`AudioPlayer.prepare()`：

```text
openAssetFileDescriptor
    → MediaExtractor.setDataSource
    → 遍历 track
    → 找 audio/*
    → selectTrack
    → 读 sampleRate / channelCount / pcmEncoding
    → 选音频解码器
    → configure
    → 创建 AudioTrack(MODE_STREAM)
```

`AudioTrack` 关键参数：

```text
USAGE_MEDIA
CONTENT_TYPE_MOVIE
sampleRate
channelMask
PCM_16BIT / PCM_FLOAT
MODE_STREAM
```

没有音频轨时：

```text
prepare() 返回 null
→ PreviewPipeline 不创建音频时钟
→ 视频回退系统墙钟
```

---

## 8. 阶段 4：视频轨解析与解码器

`VideoDecoder.prepare()`：

```text
MediaExtractor 选 video/*
    → 读 width / height / rotation / duration
    → 枚解码器
    → 硬解优先、软解兜底
    → configure(format, Surface ①)
```

视频输出：

```text
MediaCodec
    → releaseOutputBuffer(index, true)
    → Surface ①
    → SurfaceTexture
    → OES texture
    → ES3
    → Surface ②
```

---

## 9. 阶段 5：导入后默认暂停

`PreviewActivity` 初始：

```kotlin
private var isPlaying = false
```

`PreviewPipeline`：

```kotlin
audio.start(startPaused = true)
decoder.start(startPaused = true)
```

### 音频

```text
isPaused = true
不调用 AudioTrack.play()
音频线程循环睡眠
```

### 视频

```text
isPaused = true
needsFrameAfterSeek = true
```

`needsFrameAfterSeek=true` 让视频线程在暂停状态下仍然解出第一帧：

```text
解码第一帧
→ releaseOutputBuffer(true)
→ 显示首帧
→ needsFrameAfterSeek=false
→ 下一轮睡眠
```

导入后的状态：

```text
┌────────────────────────────┐
│ 首帧已显示                  │
│ 音频静音                    │
│ 游标 0                     │
│ 缩略图后台加载              │
│ 按钮显示“播放”              │
└────────────────────────────┘
```

---

## 10. 阶段 6：缩略图张数计算

核心公式：

```text
durationSeconds = durationUs / 1_000_000
trackWidthPx = durationSeconds × pxPerSecond

count = clamp(
    ceil(trackWidthPx / thumbnailSizePx),
    3,
    40
)

timeUs = durationUs × (index + 0.5) / count
```

Demo 的时间轴宽度固定为屏幕可用宽度，所以：

```text
pxPerSecond = trackWidthPx / durationSeconds
```

缩略图设计边长为 `40dp`。

以 `1910.mp4` 为例：

```text
durationUs = 4_025_000
trackWidth = 1136px
thumbnailSizePx = 120px

count = clamp(ceil(1136 / 120), 3, 40)
      = 10
```

每个格子的取帧时间：

```text
第 0 张：duration × 0.5 / 10
第 1 张：duration × 1.5 / 10
...
第 9 张：duration × 9.5 / 10
```

```mermaid
flowchart TD
    A["durationUs + trackWidth"] --> B["durationSeconds"]
    B --> C["pxPerSecond = trackWidth / durationSeconds"]
    C --> D["trackWidthPx = durationSeconds × pxPerSecond"]
    D --> E["count = ceil(trackWidthPx / thumbnailSizePx)"]
    E --> F["clamp 3..40"]
    F --> G["samples: duration × (i+0.5) / count"]
```

---

## 11. 阶段 7：缩略图加载与正方形 centerCrop

`ThumbnailLoader` 在后台单线程执行：

```mermaid
sequenceDiagram
    participant UI as PreviewActivity
    participant L as ThumbnailLoader
    participant C as Calculator
    participant R as MediaMetadataRetriever
    participant V as ThumbnailTrackView

    UI->>C: duration + trackWidth + 40dp
    C-->>UI: count + samples
    UI->>L: load(plan)
    L->>R: setDataSource
    loop 每个 sample
        R->>R: getScaledFrameAtTime(OPTION_CLOSEST)
    end
    L->>L: centerCropToSquare
    L-->>UI: List<Bitmap>
    UI->>V: setThumbnails
    V->>V: rebuildStripCache
```

正方形裁剪分两步：

```text
1. 按视频比例取 cover
2. 从 cover 中心裁出 squareSize × squareSize
```

16:9：

```text
cover = 208 × 117
centerCrop = 117 × 117
```

9:16：

```text
cover = 117 × 208
centerCrop = 117 × 117
```

这样不会把 16:9 直接压成 1:1 导致变形。

失败时补同尺寸占位图，保证槽位数量不变，避免后续时间点错位。

---

## 12. 阶段 8：缩略图轨道与游标

布局：

```text
┌─────────────────────────────────────┐
│ 顶部信息条                           │
├─────────────────────────────────────┤
│                                     │
│        SurfaceView  80%             │
│                                     │
├─────────────────────────────────────┤
│            留白 5%                  │
├─────────────────────────────────────┤
│ □ □ □ □ □ □ □ □ □ □      │ 游标     │ 15%
├─────────────────────────────────────┤
│ 播放/暂停             循环           │
└─────────────────────────────────────┘
```

`ThumbnailTrackView` 负责：

- 画正方形缩略图；
- 画游标；
- 处理拖动/点击；
- 静态轨道缓存 `stripCache`；
- 游标单独绘制，每帧只重绘游标。

触摸：

```text
拖动：progress = x / width，连续 seek
轻点：吸附到 (index + 0.5) / count
```

轨道缓存：

```text
stripCache = 背景 + 所有缩略图
onDraw = drawBitmap(stripCache) + drawCursor
```

播放时：

```text
AudioPlayer.positionUs()
    → pipeline.currentPositionUs()
    → thumbnailTrack.setProgress()
    → postOnAnimation
```

游标跟随屏幕刷新率，不再用固定 100ms 定时器。

---

## 13. 阶段 9：音画同步播放

音频位置：

```text
positionUs =
    basePtsUs
    + playbackHeadPosition × 1_000_000 / sampleRate
```

视频等待：

```mermaid
sequenceDiagram
    participant V as VideoDecoder
    participant C as AudioPlayer
    participant AT as AudioTrack

    V->>V: 解出一帧 PTS=targetUs
    V->>C: positionUs()
    alt 音频 < target
        V->>V: sleep 1~10ms 再查
    else 音频 >= target
        V->>V: releaseOutputBuffer(true)
    end
    AT-->>C: playbackHeadPosition 前进
```

关键点：

- 音频连续、稳定，做主时钟；
- 视频离散，可以等待；
- 视频帧在 `releaseOutputBuffer(true)` 前等待音频播放头；
- 没有音频时回退系统墙钟 PTS 节流。

---

## 14. 阶段 10：精确 Seek 同步

拖动游标：

```mermaid
sequenceDiagram
    participant U as 用户
    participant T as ThumbnailTrackView
    participant A as PreviewActivity
    participant P as PreviewPipeline
    participant AP as AudioPlayer
    participant V as VideoDecoder

    U->>T: 拖动/点击
    T->>A: progress
    A->>A: 如果正在播放，先 pause
    A->>P: seekTo(targetUs)
    P->>AP: seekTo(targetUs)
    AP->>AP: pendingSeek + generation++
    AP->>V: generation 变化
    V->>V: seekToInternal(targetUs)
    U->>T: 松手
    T->>A: 最终 progress
```

### 音频

```text
track.pause
track.flush
extractor.seekTo(target, PREVIOUS_SYNC)
codec.flush

basePtsUs = target
hasBasePts = false
discardAudioUntilUs = target
clockSeekTargetUs = target
clockGeneration++
```

音频输出：

```text
PTS < target  → 不写 AudioTrack
PTS >= target → 写 AudioTrack
```

### 视频

```text
extractor.seekTo(target, PREVIOUS_SYNC)
codec.flush
discardUntilUs = target
needsFrameAfterSeek = true
```

视频输出：

```text
PTS < target  → releaseOutputBuffer(false)
PTS >= target → releaseOutputBuffer(true)
```

暂停时：

```text
needsFrameAfterSeek = true
→ 暂停线程也允许解一帧
→ 预览刷新到目标附近
```

恢复后：

```text
音频时钟以第一段真正写入的 PCM PTS 为基准
视频以音频播放头为主时钟继续
```

---

## 15. 阶段 11：播放、暂停、循环、重播

```mermaid
stateDiagram-v2
    [*] --> Paused: 导入 autoPlay=false
    Paused --> Playing: 点击播放
    Playing --> Paused: 点击暂停
    Paused --> Playing: 继续播放
    Playing --> Playing: EOS + 循环开
    Playing --> Ended: EOS + 循环关
    Ended --> Playing: 重播
```

- 播放：`audio.resume + video.resume + postOnAnimation`
- 暂停：`audio.pause + video.pause + stopProgressUpdates`
- 循环：音频 `generation++`，视频 Seek 0
- 重播：两端 restart 到 0，游标回 0
- 退后台：`onStop` 暂停，`isPlaying` 不变；回前台恢复

---

## 16. 阶段 12：生命周期与释放

```mermaid
flowchart TD
    A["onDestroy"] --> B["thumbnailLoader.release"]
    B --> C["thumbnailTrack.release"]
    C --> D["pipeline.release"]
    D --> E["audioPlayer.release"]
    E --> F["videoDecoder.release"]
    F --> G["makeCurrentOffscreen"]
    G --> H["renderer.release"]
    H --> I["destroy EGLSurface"]
    I --> J["eglCore.release"]
    J --> K["quitSafely"]
```

释放顺序原则：

```text
先停生产者（音频/视频）
再释放解码器/Extractor
再释放 SurfaceTexture/GL
最后 EGL/线程
```

---

## 17. 兼容性与边界

| 问题 | 处理 |
|---|---|
| 没有音频轨 | 视频回退系统墙钟，静音预览 |
| 音频格式变化 | 记录日志，继续按配置播放 |
| 4K 软解 | 可能低于实时帧率 |
| 音频焦点 | 未处理 |
| 音频漂移 | 未做长期漂移校正 |
| Seek 精度 | 从同步帧解码，丢帧到目标 |
| 长 GOP | Seek 首帧稍慢 |
| 缩略图取帧失败 | 补占位图，保持槽位 |
| 旋转屏幕 | Activity 重建，缩略图/管线重新初始化 |

---

## 18. 真机验证

- `1910.mp4`：1920×1080，rotation 0，4.025s，AAC 48kHz 2 声道；
- 导入后暂停，首帧显示，游标 0；
- 缩略图 10 张，每张 `117×117` 正方形；
- 点击第 5 张，游标吸附 45%，Seek 约 1.8s；
- 播放中拖动先暂停，松手后保持暂停；
- 循环/重播游标联动；
- 游标 `postOnAnimation`，`gfxinfo` 约 0.8% janky frames；
- 无 `AndroidRuntime` 崩溃，无 EGL/Shader 错误。

---

# 二、源代码

> 只附 `app/src/main` 下的 Kotlin 和 XML 源码，不包含 Gradle 与 AndroidManifest。  
> 包名：`com.transsion.videopreview`。
## 1. MainActivity.kt

> 路径：`app/src/main/java/com/transsion/videopreview/MainActivity.kt`

```kotlin
package com.transsion.videopreview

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
            Log.i(TAG, "选中视频：uri=$uri, name=$displayName")
            startActivity(
                Intent(this, PreviewActivity::class.java).apply {
                    putExtra(PreviewActivity.EXTRA_VIDEO_URI, uri.toString())
                    putExtra(PreviewActivity.EXTRA_VIDEO_NAME, displayName)
                }
            )
        }

        setContentView(R.layout.activity_main)

        findViewById<Button>(R.id.btnPickVideo).setOnClickListener {
            // VideoOnly：Photo Picker 只展示视频，避免用户选到图片
            pickVideoLauncher.launch(
                PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.VideoOnly)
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
```

## 2. PreviewActivity.kt

> 路径：`app/src/main/java/com/transsion/videopreview/PreviewActivity.kt`

```kotlin
package com.transsion.videopreview

import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import android.view.SurfaceView
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.transsion.videopreview.media.AudioInfo
import com.transsion.videopreview.media.ThumbnailLoader
import com.transsion.videopreview.media.VideoInfo
import com.transsion.videopreview.ui.ThumbnailTrackView
import java.util.Locale

/**
 * 预览页。
 *
 * 负责：
 * - 80/5/15 布局：视频预览 / 留白 / 正方形缩略图轨道；
 * - 缩略图后台加载与轨道刷新；
 * - 播放 / 暂停、循环、重播；
 * - 拖动游标：先暂停，再按音频主时钟精确 seek；
 * - 播放时游标跟随 vsync，暂停时停在当前位置。
 *
 * 视频画面固定“原始宽高比、完整居中、不裁剪、不拉伸”。
 */
class PreviewActivity : AppCompatActivity(), PreviewPipeline.Listener {

    companion object {
        private const val TAG = "PreviewActivity"
        const val EXTRA_VIDEO_URI = "extra_video_uri"
        const val EXTRA_VIDEO_NAME = "extra_video_name"
    }

    private lateinit var surfaceView: SurfaceView
    private lateinit var infoText: TextView
    private lateinit var errorText: TextView
    private lateinit var playPauseButton: Button
    private lateinit var loopButton: Button
    private lateinit var thumbnailTrack: ThumbnailTrackView
    private var thumbnailLoader: ThumbnailLoader? = null

    private var previewPipeline: PreviewPipeline? = null
    private var videoInfo: VideoInfo? = null
    private var audioInfo: AudioInfo? = null
    private var displayName: String = ""
    private var lastSeekAtMs = 0L
    private var progressUpdatesActive = false

    private val progressUpdater = object : Runnable {
        override fun run() {
            if (!progressUpdatesActive ||
                !isPlaying ||
                !this@PreviewActivity::thumbnailTrack.isInitialized
            ) {
                return
            }
            updateProgressFromPipeline()
            // 跟随屏幕刷新率，而不是固定 100ms 轮询
            thumbnailTrack.postOnAnimation(this)
        }
    }

    /** 用户希望播放还是暂停；导入后默认暂停 */
    private var isPlaying = false
    private var isLooping = true
    private var hasEnded = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_preview)

        // 预览时保持屏幕常亮
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        val uriString = intent.getStringExtra(EXTRA_VIDEO_URI)
        displayName = intent.getStringExtra(EXTRA_VIDEO_NAME).orEmpty()
        if (uriString.isNullOrEmpty()) {
            Toast.makeText(this, R.string.toast_no_uri, Toast.LENGTH_SHORT).show()
            finish()
            return
        }

        bindViews()
        setupButtons()

        val videoUri = Uri.parse(uriString)
        thumbnailLoader = ThumbnailLoader(this, videoUri)

        val pipeline = PreviewPipeline(this, surfaceView.holder)
        pipeline.listener = this
        previewPipeline = pipeline
        pipeline.start(videoUri, autoPlay = false)
    }

    private fun bindViews() {
        surfaceView = findViewById(R.id.surfaceView)
        infoText = findViewById(R.id.infoText)
        errorText = findViewById(R.id.errorText)
        playPauseButton = findViewById(R.id.playPauseButton)
        loopButton = findViewById(R.id.loopButton)
        thumbnailTrack = findViewById(R.id.thumbnailTrack)
        thumbnailTrack.setOnSeekListener { progress, isFinal ->
            onSeekRequested(progress, isFinal)
        }

        errorText.visibility = View.GONE
        infoText.text = getString(R.string.preview_preparing)
    }

    private fun setupButtons() {
        playPauseButton.setOnClickListener {
            val pipeline = previewPipeline ?: return@setOnClickListener

            if (hasEnded) {
                // 非循环模式播放结束后，播放键变成“重播”
                thumbnailTrack.setProgress(0f)
                pipeline.restart()
                hasEnded = false
                isPlaying = true
                updatePlayPauseButton()
                startProgressUpdates()
                return@setOnClickListener
            }

            isPlaying = !isPlaying
            if (isPlaying) {
                pipeline.resume()
                startProgressUpdates()
            } else {
                pipeline.pause()
                updateProgressFromPipeline()
                stopProgressUpdates()
            }
            updatePlayPauseButton()
        }

        loopButton.setOnClickListener {
            val pipeline = previewPipeline ?: return@setOnClickListener
            isLooping = !isLooping
            pipeline.setLooping(isLooping)
            updateLoopButton()
        }

        updatePlayPauseButton()
        updateLoopButton()
    }

    /**
     * 拖动/轻点游标：
     * 1. 正在播放就先暂停；
     * 2. 再按音频主时钟 seek；
     * 3. 拖动中 80ms 节流，松手一定执行最后一次 seek。
     */
    private fun onSeekRequested(progress: Float, isFinal: Boolean) {
        val info = videoInfo ?: return
        val pipeline = previewPipeline ?: return
        val safeProgress = progress.coerceIn(0f, 1f)
        val targetUs = (info.durationUs * safeProgress).toLong()

        if (hasEnded) {
            // 已经停在结尾时，先重新拉起管线，再暂停到目标帧
            pipeline.restart()
            pipeline.pause()
            hasEnded = false
            isPlaying = false
            updatePlayPauseButton()
        }

        if (isPlaying) {
            isPlaying = false
            pipeline.pause()
            stopProgressUpdates()
            updatePlayPauseButton()
        }

        val now = SystemClock.elapsedRealtime()
        if (isFinal || now - lastSeekAtMs >= 80L) {
            lastSeekAtMs = now
            pipeline.seekTo(targetUs)
        }
        if (isFinal) {
            thumbnailTrack.setProgress(safeProgress)
        }
    }

    private fun updateProgressFromPipeline() {
        if (!this::thumbnailTrack.isInitialized) {
            return
        }
        val info = videoInfo ?: return
        val pipeline = previewPipeline ?: return
        if (info.durationUs <= 0L) {
            return
        }
        val positionUs = pipeline.currentPositionUs().coerceIn(0L, info.durationUs)
        thumbnailTrack.setProgress(positionUs.toFloat() / info.durationUs.toFloat())
    }

    private fun startProgressUpdates() {
        if (!this::thumbnailTrack.isInitialized) {
            return
        }
        progressUpdatesActive = true
        thumbnailTrack.removeCallbacks(progressUpdater)
        thumbnailTrack.postOnAnimation(progressUpdater)
    }

    private fun stopProgressUpdates() {
        progressUpdatesActive = false
        if (this::thumbnailTrack.isInitialized) {
            thumbnailTrack.removeCallbacks(progressUpdater)
        }
    }

    private fun loadThumbnails() {
        val info = videoInfo ?: return
        val loader = thumbnailLoader ?: return
        if (info.durationUs <= 0L) {
            return
        }

        val trackWidth = thumbnailTrack.width
        val trackHeight = thumbnailTrack.height
        if (trackWidth <= 0 || trackHeight <= 0) {
            thumbnailTrack.post { loadThumbnails() }
            return
        }

        loader.load(
            durationUs = info.durationUs,
            contentWidth = info.displayWidth,
            contentHeight = info.displayHeight,
            trackWidth = trackWidth,
            trackHeight = trackHeight,
        ) { bitmaps ->
            runOnUiThread {
                if (isFinishing || isDestroyed) {
                    bitmaps.forEach { bitmap ->
                        if (!bitmap.isRecycled) {
                            bitmap.recycle()
                        }
                    }
                } else {
                    thumbnailTrack.setThumbnails(bitmaps)
                }
            }
        }
    }

    private fun updatePlayPauseButton() {
        playPauseButton.setText(
            when {
                hasEnded -> R.string.btn_replay
                isPlaying -> R.string.btn_pause
                else -> R.string.btn_play
            }
        )
    }

    private fun updateLoopButton() {
        loopButton.setText(if (isLooping) R.string.btn_loop_on else R.string.btn_loop_off)
    }

    // ------------------------------------------------------------ 生命周期

    override fun onStart() {
        super.onStart()
        Log.i(TAG, "onStart")
        if (isPlaying) {
            previewPipeline?.resume()
            startProgressUpdates()
        }
    }

    override fun onStop() {
        // 退后台停止喂帧，避免后台耗电和占用解码器；资源全部保留
        Log.i(TAG, "onStop")
        stopProgressUpdates()
        previewPipeline?.pause()
        super.onStop()
    }

    override fun onDestroy() {
        Log.i(TAG, "onDestroy")
        stopProgressUpdates()
        thumbnailLoader?.release()
        thumbnailLoader = null
        if (this::thumbnailTrack.isInitialized) {
            thumbnailTrack.release()
        }
        previewPipeline?.release()
        previewPipeline = null
        super.onDestroy()
    }

    // ------------------------------------------------------------ Pipeline 回调

    override fun onVideoInfo(info: VideoInfo) {
        runOnUiThread {
            videoInfo = info
            thumbnailTrack.setDurationUs(info.durationUs)
            thumbnailTrack.setThumbnails(emptyList())
            thumbnailTrack.setProgress(0f)
            renderInfoText()
            thumbnailTrack.post { loadThumbnails() }
        }
    }

    override fun onAudioInfo(info: AudioInfo) {
        runOnUiThread {
            audioInfo = info
            renderInfoText()
        }
    }

    override fun onFirstFrameShown() {
        runOnUiThread {
            Log.i(TAG, "首帧已投递给 Surface ①")
            errorText.visibility = View.GONE
        }
    }

    override fun onPlaybackEnded() {
        runOnUiThread {
            Log.i(TAG, "播放结束")
            hasEnded = true
            isPlaying = false
            stopProgressUpdates()
            thumbnailTrack.setProgress(1f)
            updatePlayPauseButton()
        }
    }

    override fun onPipelineError(message: String) {
        runOnUiThread {
            errorText.visibility = android.view.View.VISIBLE
            errorText.text = getString(R.string.error_prefix, message)
        }
    }

    // ------------------------------------------------------------ 信息条

    private fun renderInfoText() {
        val info = videoInfo ?: return

        val sizeText = getString(R.string.info_size, info.width, info.height)
        val rotationText = getString(R.string.info_rotation_degrees, info.rotationDegrees)
        val durationText = formatDuration(info.durationUs)
        val body = getString(
            R.string.info_format,
            info.mime,
            sizeText,
            rotationText,
            durationText,
            info.decoderName
        )

        val audioBody = audioInfo?.let { audio ->
            "\n" + getString(
                R.string.info_audio_format,
                audio.mime,
                audio.sampleRate,
                audio.channelCount
            )
        } ?: ("\n" + getString(R.string.info_audio_none))

        infoText.text = if (displayName.isEmpty()) {
            body + audioBody
        } else {
            getString(R.string.info_name_prefix, displayName) + body + audioBody
        }
    }

    private fun formatDuration(durationUs: Long): String {
        if (durationUs <= 0L) {
            return getString(R.string.info_duration_unknown)
        }
        val totalMs = durationUs / 1000L
        val seconds = totalMs / 1000L
        val millis = totalMs % 1000L
        return String.format(Locale.US, "%02d:%02d.%03d", seconds / 60, seconds % 60, millis)
    }
}
```

## 3. PreviewPipeline.kt

> 路径：`app/src/main/java/com/transsion/videopreview/PreviewPipeline.kt`

```kotlin
package com.transsion.videopreview

import android.content.Context
import android.graphics.SurfaceTexture
import android.net.Uri
import android.opengl.EGL14
import android.opengl.EGLSurface
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.view.Surface
import android.view.SurfaceHolder
import com.transsion.videopreview.gl.EglCore
import com.transsion.videopreview.gl.TextureRenderer
import com.transsion.videopreview.media.AudioInfo
import com.transsion.videopreview.media.AudioPlayer
import com.transsion.videopreview.media.VideoDecoder
import com.transsion.videopreview.media.VideoInfo

/**
 * 把 EGL、渲染器、音视频解码器和 SurfaceView 生命周期串成一条预览管线。
 *
 * 线程：
 * - 主线程：UI、按钮、SurfaceHolder 回调（只记录状态 + post）；
 * - 渲染线程：所有 EGL/GL 调用、SurfaceTexture 消费、资源释放；
 * - 视频解码线程：MediaExtractor/MediaCodec 的 dequeue/queue 循环；
 * - 音频解码线程：音频 dequeue/queue + AudioTrack.write；
 * - 缩略图线程：由 ThumbnailLoader 管理，只负责取帧，不参与播放。
 *
 * 显示策略：
 * 视频始终按原始宽高比完整、居中显示，不裁剪、不拉伸。
 */
class PreviewPipeline(
    context: Context,
    private val holder: SurfaceHolder,
) : SurfaceHolder.Callback, SurfaceTexture.OnFrameAvailableListener {

    interface Listener {
        fun onVideoInfo(info: VideoInfo)
        fun onAudioInfo(info: AudioInfo)
        fun onFirstFrameShown()
        fun onPlaybackEnded()
        fun onPipelineError(message: String)
    }

    companion object {
        private const val TAG = "PreviewPipeline"
    }

    var listener: Listener? = null

    private val appContext: Context = context.applicationContext

    private val renderThread = HandlerThread("VideoPreviewRender").also { thread ->
        thread.start()
    }
    private val renderHandler = Handler(renderThread.looper)

    private var eglCore: EglCore? = null
    private var textureRenderer: TextureRenderer? = null
    private var windowEglSurface: EGLSurface = EGL14.EGL_NO_SURFACE

    @Volatile
    private var windowSurface: Surface? = null

    @Volatile
    private var videoDecoder: VideoDecoder? = null

    @Volatile
    private var audioPlayer: AudioPlayer? = null

    @Volatile
    private var isReleased = false

    @Volatile
    private var isLooping = true

    private var firstFrameNotified = false

    init {
        holder.addCallback(this)
    }

    // ------------------------------------------------------------ 对外 API

    /**
     * 启动管线。
     *
     * @param autoPlay false 时音频不播放、视频只解第一帧，用于导入后默认暂停。
     */
    fun start(uri: Uri, autoPlay: Boolean = true) {
        renderHandler.post { startInternal(uri, autoPlay) }
    }

    fun pause() {
        audioPlayer?.pause()
        videoDecoder?.pause()
    }

    fun resume() {
        audioPlayer?.resume()
        videoDecoder?.resume()
    }

    fun seekTo(positionUs: Long) {
        val audio = audioPlayer
        if (audio != null) {
            // 音频是主时钟：先让音频 seek，视频在解码线程跟随 generation 到同一目标
            audio.seekTo(positionUs)
        } else {
            videoDecoder?.seekTo(positionUs)
        }
    }

    /** 当前播放位置，微秒；缩略图轨道游标使用。 */
    fun currentPositionUs(): Long {
        val audio = audioPlayer
        if (audio != null) {
            return audio.positionUs()
        }
        return videoDecoder?.currentPositionUs ?: 0L
    }

    /** 非循环模式播放结束后，从 0 秒重新开始。 */
    fun restart() {
        audioPlayer?.restart()
        videoDecoder?.restart()
    }

    fun setLooping(enabled: Boolean) {
        isLooping = enabled
        audioPlayer?.isLooping = enabled
        videoDecoder?.isLooping = enabled
        Log.i(TAG, "循环播放：$enabled")
    }

    /**
     * 释放顺序：
     * 停解码器（生产者）→ 切回 pbuffer → 释放渲染器/SurfaceTexture
     * → 销毁窗口面 → 销毁 EGL → 退出渲染线程。
     */
    fun release() {
        if (isReleased) {
            return
        }
        isReleased = true
        holder.removeCallback(this)

        renderHandler.post {
            audioPlayer?.release()
            audioPlayer = null

            videoDecoder?.release()
            videoDecoder = null

            val core = eglCore
            runCatching { core?.makeCurrentOffscreen() }

            textureRenderer?.release()
            textureRenderer = null

            core?.releaseSurface(windowEglSurface)
            windowEglSurface = EGL14.EGL_NO_SURFACE
            windowSurface = null

            core?.release()
            eglCore = null

            Log.i(TAG, "预览管线已释放")
            renderHandler.removeCallbacksAndMessages(null)
            renderThread.quitSafely()
        }
    }

    // ------------------------------------------------------------ 启动

    private fun startInternal(uri: Uri, autoPlay: Boolean) {
        if (isReleased) {
            return
        }

        try {
            val core = EglCore()
            core.makeCurrentOffscreen()
            eglCore = core

            val renderer = TextureRenderer(core)
            renderer.surfaceTexture?.setOnFrameAvailableListener(this, renderHandler)
            textureRenderer = renderer

            // 音频先启动：视频后面以 AudioTrack 播放头为主时钟
            var playbackClock: AudioPlayer? = null
            val audio = AudioPlayer(appContext, uri, audioListener)
            try {
                val audioInfo = audio.prepare()
                if (audioInfo != null) {
                    audio.isLooping = isLooping
                    audio.start(startPaused = !autoPlay)
                    audioPlayer = audio
                    playbackClock = audio
                } else {
                    audio.release()
                }
            } catch (exception: Throwable) {
                Log.e(TAG, "音频初始化失败，回退静音预览", exception)
                audio.release()
                listener?.onPipelineError("音频初始化失败：${exception.message}")
            }

            val decoder = VideoDecoder(
                appContext,
                uri,
                renderer.inputSurface ?: error("Surface ① 未创建"),
                decoderListener,
                playbackClock
            )
            videoDecoder = decoder

            val info = decoder.prepare()
            renderer.setVideoSize(info.width, info.height)
            renderer.setRotation(info.rotationDegrees)
            decoder.isLooping = isLooping
            decoder.start(startPaused = !autoPlay)

            // Surface ② 可能比 start 先到，这里补建窗口面
            attachWindowSurface()

            Log.i(TAG, "预览启动完成")
        } catch (exception: Throwable) {
            Log.e(TAG, "启动预览失败", exception)
            audioPlayer?.release()
            audioPlayer = null
            videoDecoder?.release()
            videoDecoder = null

            runCatching { eglCore?.makeCurrentOffscreen() }
            textureRenderer?.release()
            textureRenderer = null
            eglCore?.release()
            eglCore = null

            listener?.onPipelineError("启动预览失败：${exception.message}")
        }
    }

    private val audioListener = object : AudioPlayer.Listener {
        override fun onAudioInfo(info: AudioInfo) {
            listener?.onAudioInfo(info)
        }

        override fun onAudioError(message: String, cause: Throwable?) {
            Log.e(TAG, message, cause)
            listener?.onPipelineError(message)
        }

        override fun onAudioEnded() {
            Log.i(TAG, "音频播放结束")
        }
    }

    private val decoderListener = object : VideoDecoder.Listener {
        override fun onVideoInfo(info: VideoInfo) {
            listener?.onVideoInfo(info)
        }

        override fun onOutputFormatChanged(
            width: Int,
            height: Int,
            stride: Int,
            sliceHeight: Int,
        ) {
            renderHandler.post {
                if (isReleased) {
                    return@post
                }
                textureRenderer?.setVideoSize(width, height)
            }
        }

        override fun onFirstFrameShown() {
            if (firstFrameNotified) {
                return
            }
            firstFrameNotified = true
            listener?.onFirstFrameShown()
        }

        override fun onPlaybackEnded() {
            audioPlayer?.pause()
            listener?.onPlaybackEnded()
        }

        override fun onDecodeError(message: String, cause: Throwable?) {
            Log.e(TAG, message, cause)
            listener?.onPipelineError(message)
        }
    }

    // ------------------------------------------------------------ SurfaceView 生命周期

    override fun surfaceCreated(holder: SurfaceHolder) {
        windowSurface = holder.surface
        renderHandler.post {
            if (!isReleased) {
                attachWindowSurface()
            }
        }
    }

    override fun surfaceChanged(
        holder: SurfaceHolder,
        format: Int,
        width: Int,
        height: Int,
    ) {
        renderHandler.post {
            if (isReleased) {
                return@post
            }
            if (windowEglSurface == EGL14.EGL_NO_SURFACE) {
                attachWindowSurface()
                return@post
            }
            // 真正的视口在 drawFrame 里按当前 Surface 尺寸和视频比例计算
            Log.i(TAG, "surfaceChanged：${width}x$height")
        }
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        // 先摘引用，避免后续 onFrameAvailable 往已死的窗口面画
        windowSurface = null
        renderHandler.post {
            val core = eglCore ?: return@post
            runCatching { core.makeCurrentOffscreen() }
            core.releaseSurface(windowEglSurface)
            windowEglSurface = EGL14.EGL_NO_SURFACE
            Log.i(TAG, "窗口面已销毁，切回 pbuffer")
        }
    }

    private fun attachWindowSurface() {
        val core = eglCore ?: return
        val surface = windowSurface ?: return
        if (!surface.isValid) {
            return
        }
        if (windowEglSurface != EGL14.EGL_NO_SURFACE) {
            return
        }

        try {
            val eglSurface = core.createWindowSurface(surface)
            windowEglSurface = eglSurface
            core.makeCurrent(eglSurface)

            val width = core.querySurfaceWidth(eglSurface)
            val height = core.querySurfaceHeight(eglSurface)
            Log.i(TAG, "窗口 EGLSurface 就绪：${width}x$height")
        } catch (exception: Throwable) {
            Log.e(TAG, "创建窗口 EGLSurface 失败", exception)
            listener?.onPipelineError("创建窗口 EGLSurface 失败：${exception.message}")
        }
    }

    // ------------------------------------------------------------ 每帧

    override fun onFrameAvailable(surfaceTexture: SurfaceTexture?) {
        if (isReleased) {
            return
        }
        val renderer = textureRenderer ?: return
        val surface = windowSurface

        try {
            val eglSurface = windowEglSurface
            if (eglSurface != EGL14.EGL_NO_SURFACE &&
                surface != null &&
                surface.isValid
            ) {
                renderer.drawFrame(eglSurface)
            } else {
                renderer.consumeFrameOffscreen()
            }
        } catch (exception: Throwable) {
            // 窗口销毁瞬间的 EGL_BAD_SURFACE 属于正常竞态，下一帧会恢复
            Log.w(TAG, "渲染帧失败", exception)
        }
    }
}
```

## 4. EglCore.kt

> 路径：`app/src/main/java/com/transsion/videopreview/gl/EglCore.kt`

```kotlin
package com.transsion.videopreview.gl

import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.util.Log
import android.view.Surface

/**
 * EGL 的最小封装。
 *
 * 只做三件事：
 * 1. 建一个 OpenGL ES 3.0 的 display / config / context；
 * 2. 建一个 1×1 的 pbuffer，保证没有预览窗口时也有 current 的绘制目标；
 * 3. 需要时把 SurfaceView 的 Surface 包装成窗口 EGLSurface。
 *
 * 版本策略：
 * - 固定使用 ES3 上下文；
 * - shader 使用 `#version 300 es` 和 `GL_OES_EGL_image_external_essl3`；
 * - 创建失败会抛出可读异常，由 PreviewPipeline 显示到界面。
 *
 * 线程约束：
 * EGLContext 和创建它的线程绑定。本类的所有方法都必须在渲染线程调用。
 */
class EglCore {

    companion object {
        private const val TAG = "EglCore"

        /** EGL_KHR_create_context 定义的 ES3 位，EGL14 常量表里没有，必须手写 */
        private const val EGL_OPENGL_ES3_BIT_KHR = 0x40
    }

    private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var eglConfig: EGLConfig? = null
    private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
    private var pbufferSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var currentSurface: EGLSurface = EGL14.EGL_NO_SURFACE

    init {
        eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        check(eglDisplay != EGL14.EGL_NO_DISPLAY) { "eglGetDisplay 失败" }

        val eglVersion = IntArray(2)
        check(EGL14.eglInitialize(eglDisplay, eglVersion, 0, eglVersion, 1)) {
            "eglInitialize 失败"
        }
        EGL14.eglBindAPI(EGL14.EGL_OPENGL_ES_API)

        val configAttributes = intArrayOf(
            EGL14.EGL_RED_SIZE, 8,
            EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL_OPENGL_ES3_BIT_KHR,
            // 同一个 config 既要能建窗口面，也要能建 1×1 pbuffer
            EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT or EGL14.EGL_PBUFFER_BIT,
            EGL14.EGL_NONE
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val configCount = IntArray(1)
        val configChosen = EGL14.eglChooseConfig(
            eglDisplay,
            configAttributes,
            0,
            configs,
            0,
            configs.size,
            configCount,
            0
        )
        check(configChosen && configCount[0] > 0) { "eglChooseConfig 失败" }
        val config = configs[0] ?: error("eglChooseConfig 没有返回可用配置")
        eglConfig = config

        val contextAttributes = intArrayOf(
            EGL14.EGL_CONTEXT_CLIENT_VERSION, 3,
            EGL14.EGL_NONE
        )
        eglContext = EGL14.eglCreateContext(
            eglDisplay,
            config,
            EGL14.EGL_NO_CONTEXT,
            contextAttributes,
            0
        )
        check(eglContext != EGL14.EGL_NO_CONTEXT) { "eglCreateContext 失败" }

        val pbufferAttributes = intArrayOf(
            EGL14.EGL_WIDTH, 1,
            EGL14.EGL_HEIGHT, 1,
            EGL14.EGL_NONE
        )
        pbufferSurface = EGL14.eglCreatePbufferSurface(
            eglDisplay,
            config,
            pbufferAttributes,
            0
        )
        check(pbufferSurface != EGL14.EGL_NO_SURFACE) {
            "eglCreatePbufferSurface 失败"
        }

        Log.i(TAG, "EGL 初始化完成：ES3，config=$config")
    }

    /** 把唯一的 EGLContext 绑定到当前线程，并指定绘制/读取目标。 */
    fun makeCurrent(eglSurface: EGLSurface) {
        check(eglSurface != EGL14.EGL_NO_SURFACE) { "makeCurrent 收到空 surface" }
        val success = EGL14.eglMakeCurrent(
            eglDisplay,
            eglSurface,
            eglSurface,
            eglContext
        )
        if (!success) {
            val eglError = EGL14.eglGetError()
            Log.e(TAG, "eglMakeCurrent 失败，eglError=0x${Integer.toHexString(eglError)}")
        }
        currentSurface = eglSurface
    }

    /** 没有窗口面时，切回 1×1 pbuffer，保证上下文仍然有效。 */
    fun makeCurrentOffscreen() {
        makeCurrent(pbufferSurface)
    }

    /** 把 SurfaceView 的 Surface 包装成窗口 EGLSurface。 */
    fun createWindowSurface(androidSurface: Surface): EGLSurface {
        val config = eglConfig ?: error("EGLConfig 已释放")
        val eglSurface = EGL14.eglCreateWindowSurface(
            eglDisplay,
            config,
            androidSurface,
            intArrayOf(EGL14.EGL_NONE),
            0
        )
        if (eglSurface == null || eglSurface == EGL14.EGL_NO_SURFACE) {
            val eglError = EGL14.eglGetError()
            throw RuntimeException(
                "eglCreateWindowSurface 失败，eglError=0x${Integer.toHexString(eglError)}"
            )
        }
        return eglSurface
    }

    fun querySurfaceWidth(eglSurface: EGLSurface): Int {
        return querySurface(eglSurface, EGL14.EGL_WIDTH)
    }

    fun querySurfaceHeight(eglSurface: EGLSurface): Int {
        return querySurface(eglSurface, EGL14.EGL_HEIGHT)
    }

    private fun querySurface(eglSurface: EGLSurface, attribute: Int): Int {
        val value = IntArray(1)
        return if (EGL14.eglQuerySurface(eglDisplay, eglSurface, attribute, value, 0)) {
            value[0]
        } else {
            0
        }
    }

    /** 给当前帧打显示时间戳，SurfaceFlinger 按这个时间做帧调度。 */
    fun setPresentationTime(nanoseconds: Long) {
        if (currentSurface != EGL14.EGL_NO_SURFACE) {
            EGLExt.eglPresentationTimeANDROID(eglDisplay, currentSurface, nanoseconds)
        }
    }

    /** 提交当前帧：把 back buffer 交给 SurfaceFlinger。 */
    fun swapBuffers(): Boolean {
        val success = EGL14.eglSwapBuffers(eglDisplay, currentSurface)
        if (!success) {
            val eglError = EGL14.eglGetError()
            Log.w(TAG, "eglSwapBuffers 失败，eglError=0x${Integer.toHexString(eglError)}")
        }
        return success
    }

    /** 销毁一个窗口面。调用前必须先切回 pbuffer。 */
    fun releaseSurface(eglSurface: EGLSurface?) {
        if (eglSurface == null || eglSurface == EGL14.EGL_NO_SURFACE) {
            return
        }
        EGL14.eglDestroySurface(eglDisplay, eglSurface)
        if (currentSurface == eglSurface) {
            currentSurface = EGL14.EGL_NO_SURFACE
        }
    }

    /** 释放整个 EGL：先解除 current，再销毁 pbuffer / context / display。 */
    fun release() {
        if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
            EGL14.eglMakeCurrent(
                eglDisplay,
                EGL14.EGL_NO_SURFACE,
                EGL14.EGL_NO_SURFACE,
                EGL14.EGL_NO_CONTEXT
            )
            if (pbufferSurface != EGL14.EGL_NO_SURFACE) {
                EGL14.eglDestroySurface(eglDisplay, pbufferSurface)
                pbufferSurface = EGL14.EGL_NO_SURFACE
            }
            if (eglContext != EGL14.EGL_NO_CONTEXT) {
                EGL14.eglDestroyContext(eglDisplay, eglContext)
                eglContext = EGL14.EGL_NO_CONTEXT
            }
            EGL14.eglReleaseThread()
            EGL14.eglTerminate(eglDisplay)
        }
        eglDisplay = EGL14.EGL_NO_DISPLAY
        eglConfig = null
        currentSurface = EGL14.EGL_NO_SURFACE
        Log.i(TAG, "EGL 已释放")
    }
}
```

## 5. TextureRenderer.kt

> 路径：`app/src/main/java/com/transsion/videopreview/gl/TextureRenderer.kt`

```kotlin
package com.transsion.videopreview.gl

import android.graphics.SurfaceTexture
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.GLES30
import android.util.Log
import android.view.Surface
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * 把解码器输出的一帧画到 SurfaceView 上。
 *
 * 这条链是：
 *   MediaCodec → Surface ① → SurfaceTexture → OES 纹理 → GL 四边形 → Surface ②
 *
 * 显示策略只有一种：
 * - 始终保持视频原始宽高比；
 * - 完整显示，不裁剪；
 * - 居中，四周留黑边；
 * - 不拉伸。
 *
 * 具体做法：
 * - 四边形永远是整个 NDC（-1..1）；
 * - 顶点数据放 VBO，顶点属性状态由 VAO 记录，每帧只 bind VAO + draw；
 * - 用 glViewport 把绘制区域限制成一个“按视频比例算出来的居中矩形”；
 * - 先清黑整个窗口，再在矩形里画，所以黑边自然出现。
 *
 * 线程约束：
 * 所有方法都必须由持有 EGLContext 的渲染线程调用。
 */
class TextureRenderer(private val eglCore: EglCore) {

    companion object {
        private const val TAG = "TextureRenderer"

        /** 每个顶点 2 个位置 + 2 个纹理坐标 */
        private const val VERTEX_COMPONENTS = 4
        private const val VERTEX_STRIDE_BYTES = VERTEX_COMPONENTS * 4
        private const val VERTEX_COUNT = 4

        private const val VERTEX_SHADER = """#version 300 es
            uniform mat4 uTextureMatrix;
            uniform int uRotation;
            layout(location = 0) in vec4 aPosition;
            layout(location = 1) in vec4 aTextureCoordinate;
            out vec2 vTextureCoordinate;

            void main() {
                gl_Position = aPosition;

                vec2 uv = (uTextureMatrix * aTextureCoordinate).xy;
                if (uRotation == 1) {
                    uv = vec2(uv.y, 1.0 - uv.x);
                } else if (uRotation == 2) {
                    uv = vec2(1.0 - uv.x, 1.0 - uv.y);
                } else if (uRotation == 3) {
                    uv = vec2(1.0 - uv.y, uv.x);
                }
                vTextureCoordinate = uv;
            }
        """

        private const val FRAGMENT_SHADER = """#version 300 es
            #extension GL_OES_EGL_image_external_essl3 : require
            precision mediump float;
            in vec2 vTextureCoordinate;
            uniform samplerExternalOES sTexture;
            out vec4 fragColor;

            void main() {
                fragColor = texture(sTexture, vTextureCoordinate);
            }
        """

        /** 位置（NDC）+ 纹理坐标，TRIANGLE_STRIP 的 4 个顶点 */
        private val QUAD_VERTICES = floatArrayOf(
            -1.0f, -1.0f, 0.0f, 0.0f,
            1.0f, -1.0f, 1.0f, 0.0f,
            -1.0f, 1.0f, 0.0f, 1.0f,
            1.0f, 1.0f, 1.0f, 1.0f
        )
    }

    private var program = 0
    private var vertexBufferId = 0
    private var vertexArrayId = 0
    private var textureId = 0

    private var textureMatrixLocation = -1
    private var rotationLocation = -1
    private var textureLocation = -1

    var surfaceTexture: SurfaceTexture? = null
        private set

    /** 给 MediaCodec 的写入端，也就是 Surface ① */
    var inputSurface: Surface? = null
        private set

    private val textureMatrix = FloatArray(16)

    private var videoWidth = 0
    private var videoHeight = 0
    private var rotationSteps = 0
    private var textureMatrixHasRotation = false

    /** 只用于日志，避免每帧刷屏 */
    private var lastSurfaceWidth = 0
    private var lastSurfaceHeight = 0
    private var lastDrawWidth = 0
    private var lastDrawHeight = 0

    init {
        uploadQuad()
        program = buildProgram()
        textureId = createExternalTexture()

        val surfaceTexture = SurfaceTexture(textureId)
        surfaceTexture.setDefaultBufferSize(16, 16)
        this.surfaceTexture = surfaceTexture
        inputSurface = Surface(surfaceTexture)

        Log.i(
            TAG,
            "渲染器初始化完成：program=$program, vao=$vertexArrayId, vbo=$vertexBufferId, texture=$textureId"
        )
    }

    /** 视频编码宽高（未旋转）。真正显示时会按 rotation 交换。 */
    fun setVideoSize(width: Int, height: Int) {
        if (width == videoWidth && height == videoHeight) {
            return
        }
        videoWidth = width
        videoHeight = height
        if (width > 0 && height > 0) {
            surfaceTexture?.setDefaultBufferSize(width, height)
        }
        Log.i(TAG, "视频尺寸：${width}x$height")
    }

    /** 容器里的旋转角，只取 0/90/180/270。 */
    fun setRotation(degrees: Int) {
        val steps = ((degrees / 90) % 4 + 4) % 4
        if (steps == rotationSteps) {
            return
        }
        rotationSteps = steps
        Log.i(TAG, "视频旋转：${steps * 90}°")
    }

    /**
     * 画一帧到窗口面。
     *
     * 顺序不能换：
     * makeCurrent → updateTexImage → getTransformMatrix
     * → 清黑 → 算居中视口 → 画四边形 → 时间戳 → swap
     */
    fun drawFrame(windowSurface: EGLSurface) {
        val surfaceTexture = surfaceTexture ?: return

        eglCore.makeCurrent(windowSurface)
        surfaceTexture.updateTexImage()
        surfaceTexture.getTransformMatrix(textureMatrix)

        // 有些设备会把容器旋转写进 buffer transform，矩阵里已经带了旋转。
        // m[1] / m[4] 是 90/270 的 sin 分量；m[0] < 0 用来覆盖 180。
        textureMatrixHasRotation =
            abs(textureMatrix[1]) > 0.1f ||
                abs(textureMatrix[4]) > 0.1f ||
                textureMatrix[0] < -0.1f

        val surfaceWidth = eglCore.querySurfaceWidth(windowSurface)
        val surfaceHeight = eglCore.querySurfaceHeight(windowSurface)
        if (surfaceWidth <= 0 || surfaceHeight <= 0) {
            return
        }

        if (surfaceWidth != lastSurfaceWidth || surfaceHeight != lastSurfaceHeight) {
            lastSurfaceWidth = surfaceWidth
            lastSurfaceHeight = surfaceHeight
            Log.i(TAG, "窗口尺寸：${surfaceWidth}x$surfaceHeight")
        }

        // 先清黑整个窗口，后面没画到的区域就是黑边
        GLES20.glViewport(0, 0, surfaceWidth, surfaceHeight)
        GLES20.glClearColor(0.0f, 0.0f, 0.0f, 1.0f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)

        // 按“旋转后的视频宽高”算一个居中的、保持比例的矩形
        val contentWidth = if (rotationSteps % 2 == 0) videoWidth else videoHeight
        val contentHeight = if (rotationSteps % 2 == 0) videoHeight else videoWidth
        if (contentWidth > 0 && contentHeight > 0) {
            val scale = min(
                surfaceWidth.toFloat() / contentWidth,
                surfaceHeight.toFloat() / contentHeight
            )
            val drawWidth = (contentWidth * scale).roundToInt().coerceAtLeast(1)
            val drawHeight = (contentHeight * scale).roundToInt().coerceAtLeast(1)
            val left = (surfaceWidth - drawWidth) / 2
            val bottom = (surfaceHeight - drawHeight) / 2

            GLES20.glViewport(left, bottom, drawWidth, drawHeight)

            if (drawWidth != lastDrawWidth || drawHeight != lastDrawHeight) {
                lastDrawWidth = drawWidth
                lastDrawHeight = drawHeight
                Log.i(
                    TAG,
                    "显示区域：${drawWidth}x$drawHeight，位置=($left,$bottom)，" +
                        "视频=${contentWidth}x$contentHeight"
                )
            }
        }

        drawQuad()

        eglCore.setPresentationTime(surfaceTexture.timestamp)
        eglCore.swapBuffers()
    }

    /**
     * 没有窗口时的消费路径：只 updateTexImage，不画。
     * 不做这一步，Surface ① 的 BufferQueue 会满，解码线程会被卡住。
     */
    fun consumeFrameOffscreen() {
        val surfaceTexture = surfaceTexture ?: return
        eglCore.makeCurrentOffscreen()
        surfaceTexture.updateTexImage()
    }

    private fun uploadQuad() {
        val vertexBuffer = ByteBuffer
            .allocateDirect(QUAD_VERTICES.size * 4)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()
            .apply {
                put(QUAD_VERTICES)
                position(0)
            }

        val bufferIds = IntArray(1)
        GLES20.glGenBuffers(1, bufferIds, 0)
        vertexBufferId = bufferIds[0]
        GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, vertexBufferId)
        GLES20.glBufferData(
            GLES20.GL_ARRAY_BUFFER,
            QUAD_VERTICES.size * 4,
            vertexBuffer,
            GLES20.GL_STATIC_DRAW
        )
        GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, 0)

        // VAO 记录顶点属性指针和 VBO 绑定；之后每帧只 bind VAO + draw
        val vertexArrayIds = IntArray(1)
        GLES30.glGenVertexArrays(1, vertexArrayIds, 0)
        vertexArrayId = vertexArrayIds[0]
        GLES30.glBindVertexArray(vertexArrayId)

        GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, vertexBufferId)
        GLES20.glEnableVertexAttribArray(0)
        GLES20.glVertexAttribPointer(0, 2, GLES20.GL_FLOAT, false, VERTEX_STRIDE_BYTES, 0)
        GLES20.glEnableVertexAttribArray(1)
        GLES20.glVertexAttribPointer(1, 2, GLES20.GL_FLOAT, false, VERTEX_STRIDE_BYTES, 8)

        GLES30.glBindVertexArray(0)
        GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, 0)
    }

    private fun buildProgram(): Int {
        val vertexShader = compileShader(GLES20.GL_VERTEX_SHADER, VERTEX_SHADER)
        val fragmentShader = compileShader(GLES20.GL_FRAGMENT_SHADER, FRAGMENT_SHADER)

        val program = GLES20.glCreateProgram()
        GLES20.glAttachShader(program, vertexShader)
        GLES20.glAttachShader(program, fragmentShader)
        // 顶点属性位置由 shader 里的 layout(location = 0/1) 指定
        GLES20.glLinkProgram(program)

        val linkStatus = IntArray(1)
        GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, linkStatus, 0)
        if (linkStatus[0] != GLES20.GL_TRUE) {
            val programLog = GLES20.glGetProgramInfoLog(program)
            GLES20.glDeleteProgram(program)
            throw RuntimeException("着色器链接失败：$programLog")
        }

        GLES20.glDeleteShader(vertexShader)
        GLES20.glDeleteShader(fragmentShader)

        textureMatrixLocation = GLES20.glGetUniformLocation(program, "uTextureMatrix")
        rotationLocation = GLES20.glGetUniformLocation(program, "uRotation")
        textureLocation = GLES20.glGetUniformLocation(program, "sTexture")
        return program
    }

    private fun compileShader(shaderType: Int, source: String): Int {
        val shader = GLES20.glCreateShader(shaderType)
        GLES20.glShaderSource(shader, source)
        GLES20.glCompileShader(shader)

        val compileStatus = IntArray(1)
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, compileStatus, 0)
        if (compileStatus[0] != GLES20.GL_TRUE) {
            val shaderLog = GLES20.glGetShaderInfoLog(shader)
            GLES20.glDeleteShader(shader)
            val shaderName = if (shaderType == GLES20.GL_VERTEX_SHADER) "顶点" else "片元"
            throw RuntimeException("${shaderName}着色器编译失败：$shaderLog\n$source")
        }
        return shader
    }

    private fun createExternalTexture(): Int {
        val textureIds = IntArray(1)
        GLES20.glGenTextures(1, textureIds, 0)
        val textureId = textureIds[0]

        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId)
        GLES20.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
            GLES20.GL_TEXTURE_WRAP_S,
            GLES20.GL_CLAMP_TO_EDGE
        )
        GLES20.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
            GLES20.GL_TEXTURE_WRAP_T,
            GLES20.GL_CLAMP_TO_EDGE
        )
        GLES20.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
            GLES20.GL_TEXTURE_MIN_FILTER,
            GLES20.GL_LINEAR
        )
        GLES20.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
            GLES20.GL_TEXTURE_MAG_FILTER,
            GLES20.GL_LINEAR
        )
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, 0)
        return textureId
    }

    private fun drawQuad() {
        GLES20.glUseProgram(program)

        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId)
        GLES20.glUniform1i(textureLocation, 0)

        GLES20.glUniformMatrix4fv(textureMatrixLocation, 1, false, textureMatrix, 0)
        val uvRotation = if (textureMatrixHasRotation) 0 else rotationSteps
        GLES20.glUniform1i(rotationLocation, uvRotation)

        // VAO 里已经记好 VBO 和属性指针，绑定即可画
        GLES30.glBindVertexArray(vertexArrayId)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, VERTEX_COUNT)
        GLES30.glBindVertexArray(0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, 0)
    }

    /** 由 PreviewPipeline 在“解码器已停”之后调用，且上下文已经 current 在 pbuffer。 */
    fun release() {
        surfaceTexture?.setOnFrameAvailableListener(null)

        inputSurface?.release()
        inputSurface = null

        surfaceTexture?.let { surfaceTexture ->
            try {
                surfaceTexture.detachFromGLContext()
            } catch (exception: Throwable) {
                Log.w(TAG, "detachFromGLContext 失败", exception)
            }
            surfaceTexture.release()
        }
        surfaceTexture = null

        if (program != 0) {
            GLES20.glDeleteProgram(program)
            program = 0
        }
        if (vertexArrayId != 0) {
            GLES30.glDeleteVertexArrays(1, intArrayOf(vertexArrayId), 0)
            vertexArrayId = 0
        }
        if (vertexBufferId != 0) {
            GLES20.glDeleteBuffers(1, intArrayOf(vertexBufferId), 0)
            vertexBufferId = 0
        }
        if (textureId != 0) {
            GLES20.glDeleteTextures(1, intArrayOf(textureId), 0)
            textureId = 0
        }
        Log.i(TAG, "渲染器已释放")
    }
}
```

## 6. VideoDecoder.kt

> 路径：`app/src/main/java/com/transsion/videopreview/media/VideoDecoder.kt`

```kotlin
package com.transsion.videopreview.media

import android.content.Context
import android.content.res.AssetFileDescriptor
import android.media.MediaCodec
import android.media.MediaCodecList
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.util.Log
import android.view.Surface

/**
 * 视频解码器。
 *
 * 负责：
 * 1. 用 MediaExtractor 打开文件、选视频轨；
 * 2. 按“硬解优先、软解兜底”选 MediaCodec；
 * 3. configure 到 GL 侧 Surface ①，解码结果零拷贝写入；
 * 4. 在独立线程里跑 decodeLoop，按 PTS 控制播放节奏；
 * 5. 支持暂停、恢复、精确 seek、循环、释放；
 * 6. seek 时先到前一个同步帧，再丢弃目标 PTS 之前的输出，只显示第一帧 >= target；
 * 7. startPaused=true 时只解首帧，用于导入后默认暂停。
 *
 * 线程模型：
 * - prepare()/start()/pause()/resume()/seekTo()/release() 由外部线程调用；
 * - decodeLoop() 在自己的线程里跑，只通过 @Volatile 标志和 listener 通信。
 */
class VideoDecoder(
    private val context: Context,
    private val uri: Uri,
    private val outputSurface: Surface,
    private val listener: Listener,
    private val playbackClock: PlaybackClock? = null,
) {

    interface Listener {
        /** prepare() 成功后同步回调，携带静态视频信息 */
        fun onVideoInfo(info: VideoInfo)

        /** 解码器真实输出尺寸变化，解码线程回调 */
        fun onOutputFormatChanged(width: Int, height: Int, stride: Int, sliceHeight: Int)

        /** 首帧已经投递给 Surface ① */
        fun onFirstFrameShown()

        /** 非循环模式播放到结尾，解码线程已退出 */
        fun onPlaybackEnded()

        /** 任何解码异常都从这里抛给上层 */
        fun onDecodeError(message: String, cause: Throwable?)
    }

    companion object {
        private const val TAG = "VideoDecoder"
        private const val DEQUEUE_TIMEOUT_US = 10_000L
        private const val MAX_PACE_SLEEP_MS = 200L
    }

    private var mediaExtractor: MediaExtractor? = null
    private var mediaCodec: MediaCodec? = null
    private var assetFileDescriptor: AssetFileDescriptor? = null
    private var decodeThread: Thread? = null

    @Volatile
    private var isRunning = false

    @Volatile
    private var isPaused = false

    @Volatile
    private var pendingSeekUs = -1L

    @Volatile
    var isLooping: Boolean = true

    private var isFirstFrameReported = false
    private var paceAnchorPtsUs = -1L
    private var paceAnchorWallNanos = 0L
    private var lastClockGeneration = -1
    private var needsFrameAfterSeek = false
    private var discardUntilUs = -1L
    private var videoTrackIndex = -1
    private var mimeType = ""

    /** 最近一次投递给 Surface 的视频帧 PTS，供缩略图轨道游标使用 */
    @Volatile
    var currentPositionUs: Long = 0L
        private set

    var videoInfo: VideoInfo? = null
        private set

    @Volatile
    var isEnded: Boolean = false
        private set

    // ------------------------------------------------------------ 准备

    /**
     * 打开数据源、选视频轨、选解码器、configure。
     * 会做 IO 和 codec configure，不要在主线程直接调用。
     */
    fun prepare(): VideoInfo {
        val mediaExtractor = MediaExtractor()

        var fileDescriptorOpened = false
        try {
            val descriptor = context.contentResolver.openAssetFileDescriptor(uri, "r")
            if (descriptor != null) {
                assetFileDescriptor = descriptor
                val declaredLength = descriptor.declaredLength
                if (declaredLength >= 0L) {
                    mediaExtractor.setDataSource(
                        descriptor.fileDescriptor,
                        descriptor.startOffset,
                        declaredLength
                    )
                } else {
                    mediaExtractor.setDataSource(descriptor.fileDescriptor)
                }
                fileDescriptorOpened = true
            }
        } catch (exception: Throwable) {
            Log.w(TAG, "通过 fd 打开失败，回退 ContentResolver", exception)
        }

        if (!fileDescriptorOpened) {
            mediaExtractor.setDataSource(context, uri, null)
        }
        this.mediaExtractor = mediaExtractor

        var selectedFormat: MediaFormat? = null
        for (trackIndex in 0 until mediaExtractor.trackCount) {
            val trackFormat = mediaExtractor.getTrackFormat(trackIndex)
            val trackMimeType = trackFormat.getString(MediaFormat.KEY_MIME) ?: continue
            if (trackMimeType.startsWith("video/")) {
                videoTrackIndex = trackIndex
                mimeType = trackMimeType
                selectedFormat = trackFormat
                break
            }
        }

        val format = selectedFormat
            ?: throw IllegalStateException("该文件不包含视频轨")
        mediaExtractor.selectTrack(videoTrackIndex)

        val videoWidth = format.getIntOrZero(MediaFormat.KEY_WIDTH)
        val videoHeight = format.getIntOrZero(MediaFormat.KEY_HEIGHT)
        val durationUs = format.getLongOrZero(MediaFormat.KEY_DURATION)
        val rotationDegrees = readRotation(format)
        Log.i(
            TAG,
            "视频轨：index=$videoTrackIndex, mime=$mimeType, " +
                "尺寸=${videoWidth}x$videoHeight, rotation=$rotationDegrees, durationUs=$durationUs"
        )

        val candidateNames = findDecoderCandidates(format, mimeType)
        if (candidateNames.isEmpty()) {
            throw IllegalStateException("该格式没有可用解码器：$mimeType")
        }

        var createdCodec: MediaCodec? = null
        var usedDecoderName: String? = null
        var lastError: Throwable? = null

        for (candidateName in candidateNames) {
            val configureResult = runCatching {
                val codec = MediaCodec.createByCodecName(candidateName)
                codec.configure(format, outputSurface, null, 0)
                codec
            }
            configureResult.onSuccess { codec ->
                createdCodec = codec
                usedDecoderName = candidateName
                Log.i(TAG, "使用解码器：$candidateName")
            }
            configureResult.onFailure { exception ->
                lastError = exception
                Log.w(TAG, "解码器 $candidateName 不可用：${exception.message}")
            }
            if (createdCodec != null) {
                break
            }
        }

        val codec = createdCodec ?: throw IllegalStateException(
            "配置解码器失败：$mimeType，已尝试 $candidateNames",
            lastError
        )
        mediaCodec = codec

        val info = VideoInfo(
            mime = mimeType,
            width = videoWidth,
            height = videoHeight,
            rotationDegrees = rotationDegrees,
            durationUs = durationUs,
            decoderName = usedDecoderName ?: "unknown",
            trackIndex = videoTrackIndex,
        )
        videoInfo = info
        Log.i(TAG, "prepare 完成：$info")
        listener.onVideoInfo(info)
        return info
    }

    /** 启动解码线程；startPaused=true 时只解第一帧，不继续播放。 */
    fun start(startPaused: Boolean = false) {
        val codec = mediaCodec ?: error("请先调用 prepare()")
        if (isRunning) {
            return
        }
        codec.start()
        isRunning = true
        isPaused = startPaused
        isEnded = false
        isFirstFrameReported = false
        // 暂停启动时也要允许解出第一帧，否则预览区是黑的
        needsFrameAfterSeek = startPaused
        discardUntilUs = -1L
        lastClockGeneration = playbackClock?.generation() ?: -1
        decodeThread = Thread({ decodeLoop() }, "VideoDecoder").also { thread ->
            thread.start()
        }
        Log.i(TAG, "解码线程已启动，paused=$startPaused")
    }

    /** 非循环模式播放结束后，从 0 秒重新开始。 */
    fun restart() {
        val codec = mediaCodec ?: return
        val extractor = mediaExtractor ?: return
        if (isRunning) {
            return
        }

        seekToInternal(codec, extractor, 0L)
        isRunning = true
        isPaused = false
        isEnded = false
        isFirstFrameReported = false
        lastClockGeneration = playbackClock?.generation() ?: -1
        decodeThread = Thread({ decodeLoop() }, "VideoDecoder").also { thread ->
            thread.start()
        }
        Log.i(TAG, "重新播放")
    }

    // ------------------------------------------------------------ 控制

    fun pause() {
        isPaused = true
        Log.i(TAG, "暂停")
    }

    fun resume() {
        isPaused = false
        Log.i(TAG, "恢复")
    }

    /** 请求跳转（微秒）。实际执行在解码线程，内部会 flush codec。 */
    fun seekTo(positionUs: Long) {
        pendingSeekUs = positionUs.coerceAtLeast(0L)
        Log.i(TAG, "请求 seek 到 ${positionUs}us")
    }

    // ------------------------------------------------------------ 解码循环

    private fun decodeLoop() {
        val codec = mediaCodec
        val extractor = mediaExtractor
        if (codec == null || extractor == null) {
            listener.onDecodeError("解码循环启动失败：codec/extractor 为空", null)
            return
        }

        val bufferInfo = MediaCodec.BufferInfo()
        var inputEnded = false

        try {
            while (isRunning) {
                val seekTargetUs = pendingSeekUs
                if (seekTargetUs >= 0L) {
                    pendingSeekUs = -1L
                    seekToInternal(codec, extractor, seekTargetUs)
                    inputEnded = false
                    isFirstFrameReported = false
                    isEnded = false
                }

                // 音频已经循环/seek：视频跟着到同一个目标位置
                if (playbackClock != null &&
                    playbackClock.generation() != lastClockGeneration
                ) {
                    lastClockGeneration = playbackClock.generation()
                    val clockTargetUs = playbackClock.seekTargetUs()
                    seekToInternal(codec, extractor, clockTargetUs)
                    inputEnded = false
                    isFirstFrameReported = false
                    isEnded = false
                    Log.i(TAG, "音频时钟重置，视频 seek 到 ${clockTargetUs}us")
                }

                if (isPaused && !needsFrameAfterSeek) {
                    // 暂停期间墙钟还在走，恢复时重新锚定，避免瞬间快进
                    paceAnchorPtsUs = -1L
                    Thread.sleep(10L)
                    continue
                }

                if (!inputEnded) {
                    val inputBufferIndex = codec.dequeueInputBuffer(DEQUEUE_TIMEOUT_US)
                    if (inputBufferIndex >= 0) {
                        val inputBuffer = codec.getInputBuffer(inputBufferIndex)
                        if (inputBuffer == null) {
                            Log.w(TAG, "getInputBuffer($inputBufferIndex) 返回 null")
                        } else {
                            inputBuffer.clear()
                            val sampleSize = extractor.readSampleData(inputBuffer, 0)
                            if (sampleSize < 0) {
                                codec.queueInputBuffer(
                                    inputBufferIndex,
                                    0,
                                    0,
                                    0L,
                                    MediaCodec.BUFFER_FLAG_END_OF_STREAM
                                )
                                inputEnded = true
                                Log.i(TAG, "输入结束，已送入 EOS")
                            } else {
                                val presentationTimeUs = extractor.sampleTime
                                codec.queueInputBuffer(
                                    inputBufferIndex,
                                    0,
                                    sampleSize,
                                    presentationTimeUs,
                                    0
                                )
                                extractor.advance()
                            }
                        }
                    }
                }

                when (val outputBufferIndex =
                    codec.dequeueOutputBuffer(bufferInfo, DEQUEUE_TIMEOUT_US)) {
                    MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        handleOutputFormatChanged(codec)
                    }

                    MediaCodec.INFO_TRY_AGAIN_LATER -> Unit

                    else -> {
                        if (outputBufferIndex >= 0) {
                            val presentationTimeUs =
                                bufferInfo.presentationTimeUs.coerceAtLeast(0L)
                            val isEndOfStream =
                                bufferInfo.flags and
                                    MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0

                            // 精确 seek：从关键帧开始解码，丢掉目标 PTS 之前的帧，
                            // 只把第一帧 >= target 的画面投递到 Surface。
                            if (discardUntilUs >= 0L &&
                                presentationTimeUs < discardUntilUs &&
                                !isEndOfStream
                            ) {
                                codec.releaseOutputBuffer(outputBufferIndex, false)
                            } else {
                                discardUntilUs = -1L
                                waitForPresentationTime(presentationTimeUs)
                                codec.releaseOutputBuffer(outputBufferIndex, true)
                                currentPositionUs = presentationTimeUs
                                needsFrameAfterSeek = false

                                if (!isFirstFrameReported) {
                                    isFirstFrameReported = true
                                    listener.onFirstFrameShown()
                                }

                                if (isEndOfStream) {
                                    if (isLooping) {
                                        if (playbackClock != null) {
                                            // 音频是主时钟：如果音频还没回 0，等它先循环；
                                            // 如果音频已经循环过（generation 已变），直接 seek，避免多等一轮
                                            val currentGeneration = playbackClock.generation()
                                            if (currentGeneration == lastClockGeneration) {
                                                val deadlineNanos =
                                                    System.nanoTime() + 2_000_000_000L
                                                while (isRunning &&
                                                    playbackClock.generation() == currentGeneration &&
                                                    System.nanoTime() < deadlineNanos
                                                ) {
                                                    Thread.sleep(10L)
                                                }
                                            }
                                            lastClockGeneration = playbackClock.generation()
                                        }
                                        val clockTargetUs = playbackClock?.seekTargetUs() ?: 0L
                                        seekToInternal(codec, extractor, clockTargetUs)
                                        inputEnded = false
                                        isFirstFrameReported = false
                                        Log.i(TAG, "EOS → 回到 ${clockTargetUs}us")
                                    } else {
                                        isEnded = true
                                        isRunning = false
                                        listener.onPlaybackEnded()
                                        Log.i(TAG, "EOS → 停止")
                                        break
                                    }
                                }
                            }
                        }
                    }
                }
            }
        } catch (exception: Throwable) {
            if (isRunning) {
                Log.e(TAG, "解码线程异常", exception)
                listener.onDecodeError("解码线程异常：${exception.message}", exception)
            }
        } finally {
            Log.i(TAG, "解码线程退出")
        }
    }

    private fun handleOutputFormatChanged(codec: MediaCodec) {
        val outputFormat = codec.outputFormat
        val codedWidth = outputFormat.getIntOrZero(MediaFormat.KEY_WIDTH)
        val codedHeight = outputFormat.getIntOrZero(MediaFormat.KEY_HEIGHT)
        val hasCrop = outputFormat.containsKey("crop-right") &&
            outputFormat.containsKey("crop-bottom")

        val displayWidth = if (hasCrop) {
            outputFormat.getIntOrZero("crop-right") -
                outputFormat.getIntOrZero("crop-left") + 1
        } else {
            codedWidth
        }
        val displayHeight = if (hasCrop) {
            outputFormat.getIntOrZero("crop-bottom") -
                outputFormat.getIntOrZero("crop-top") + 1
        } else {
            codedHeight
        }
        val stride = outputFormat.getIntOrZero("stride")
        val sliceHeight = outputFormat.getIntOrZero("slice-height")

        Log.i(
            TAG,
            "输出格式变化：显示=${displayWidth}x$displayHeight, " +
                "coded=${codedWidth}x$codedHeight, stride=$stride, sliceHeight=$sliceHeight"
        )
        listener.onOutputFormatChanged(displayWidth, displayHeight, stride, sliceHeight)
    }

    /**
     * 按 PTS 把“解码速度”压回“播放速度”。
     * 第一帧只记锚点；之后每帧等 (pts - anchorPts) - (now - anchorWall)。
     */
    private fun waitForPresentationTime(presentationTimeUs: Long) {
        if (presentationTimeUs < 0L) {
            return
        }

        // 有音频时，音频播放头就是主时钟：等到音频真正播到这一帧的 PTS
        if (playbackClock != null && playbackClock.isClockReady()) {
            waitForAudioClock(presentationTimeUs)
            return
        }

        if (paceAnchorPtsUs < 0L) {
            paceAnchorPtsUs = presentationTimeUs
            paceAnchorWallNanos = System.nanoTime()
            return
        }

        val targetElapsedUs = presentationTimeUs - paceAnchorPtsUs
        val actualElapsedUs = (System.nanoTime() - paceAnchorWallNanos) / 1000L
        val waitMs = (targetElapsedUs - actualElapsedUs) / 1000L
        if (waitMs > 1L) {
            sleepWhileRunning(waitMs)
        }
    }

    /**
     * 音频主时钟等待：音频播到 targetUs 才放行视频帧。
     * generation 变化说明音频已经循环/seek，立即返回，
     * 外层会在下一轮 seek 到 playbackClock.seekTargetUs()。
     */
    private fun waitForAudioClock(targetUs: Long) {
        val clock = playbackClock ?: return
        val startGeneration = clock.generation()
        val deadlineNanos = System.nanoTime() + 3_000_000_000L

        while (isRunning && !isPaused) {
            if (clock.generation() != startGeneration) {
                return
            }
            val currentUs = clock.positionUs()
            if (currentUs >= targetUs) {
                return
            }
            if (System.nanoTime() >= deadlineNanos) {
                Log.w(TAG, "等待音频时钟超时，视频继续")
                return
            }
            val waitMs = ((targetUs - currentUs) / 1000L).coerceIn(1L, 10L)
            try {
                Thread.sleep(waitMs)
            } catch (exception: InterruptedException) {
                Thread.currentThread().interrupt()
                return
            }
        }
    }

    private fun sleepWhileRunning(totalMs: Long) {
        var remainingMs = totalMs.coerceIn(0L, MAX_PACE_SLEEP_MS)
        while (remainingMs > 0L && isRunning) {
            val sliceMs = remainingMs.coerceAtMost(5L)
            try {
                Thread.sleep(sliceMs)
            } catch (exception: InterruptedException) {
                Thread.currentThread().interrupt()
                return
            }
            remainingMs -= sliceMs
        }
    }

    private fun seekToInternal(
        codec: MediaCodec,
        extractor: MediaExtractor,
        positionUs: Long,
    ) {
        extractor.seekTo(positionUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
        codec.flush()
        paceAnchorPtsUs = -1L
        paceAnchorWallNanos = 0L
        needsFrameAfterSeek = true
        discardUntilUs = positionUs.coerceAtLeast(0L)
        Log.i(TAG, "seek 完成：${positionUs}us")
    }

    // ------------------------------------------------------------ 解码器选择

    /**
     * 硬解优先、软解兜底。
     * 4K AVC 在某些设备上 findDecoderForFormat 会返回软解，所以这里自己枚举。
     */
    private fun findDecoderCandidates(format: MediaFormat, mimeType: String): List<String> {
        val hardwareDecoders = mutableListOf<String>()
        val softwareDecoders = mutableListOf<String>()

        runCatching {
            val codecList = MediaCodecList(MediaCodecList.REGULAR_CODECS)
            for (codecInfo in codecList.codecInfos) {
                if (codecInfo.isEncoder) {
                    continue
                }
                val supportsMimeType = codecInfo.supportedTypes.any { supportedType ->
                    supportedType.equals(mimeType, ignoreCase = true)
                }
                if (!supportsMimeType) {
                    continue
                }
                val supportsFormat = runCatching {
                    codecInfo.getCapabilitiesForType(mimeType).isFormatSupported(format)
                }.getOrDefault(false)
                if (!supportsFormat) {
                    continue
                }

                val isHardware = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    codecInfo.isHardwareAccelerated
                } else {
                    !codecInfo.name.startsWith("c2.android.") &&
                        !codecInfo.name.startsWith("OMX.google.")
                }

                if (isHardware) {
                    hardwareDecoders.add(codecInfo.name)
                } else {
                    softwareDecoders.add(codecInfo.name)
                }
            }
        }

        runCatching {
            MediaCodecList(MediaCodecList.REGULAR_CODECS)
                .findDecoderForFormat(format)
                ?.let { decoderName ->
                    if (decoderName !in hardwareDecoders && decoderName !in softwareDecoders) {
                        softwareDecoders.add(decoderName)
                    }
                }
        }

        Log.i(TAG, "候选解码器：硬解=$hardwareDecoders, 软解=$softwareDecoders")
        return (hardwareDecoders + softwareDecoders).distinct()
    }

    // ------------------------------------------------------------ 释放

    /**
     * 先让解码线程退出，再 stop/release codec，最后 extractor/afd。
     * 顺序反了会在 native 层 crash。
     */
    fun release() {
        isRunning = false
        isPaused = false

        val thread = decodeThread
        decodeThread = null
        if (thread != null && thread != Thread.currentThread()) {
            try {
                thread.join(800L)
                if (thread.isAlive) {
                    Log.w(TAG, "解码线程未在 800ms 内退出")
                }
            } catch (exception: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }

        mediaCodec?.let { codec ->
            runCatching { codec.stop() }.onFailure { exception ->
                Log.w(TAG, "codec.stop 失败", exception)
            }
            runCatching { codec.release() }.onFailure { exception ->
                Log.w(TAG, "codec.release 失败", exception)
            }
        }
        mediaCodec = null

        mediaExtractor?.let { extractor ->
            runCatching { extractor.release() }.onFailure { exception ->
                Log.w(TAG, "extractor.release 失败", exception)
            }
        }
        mediaExtractor = null

        assetFileDescriptor?.let { descriptor ->
            runCatching { descriptor.close() }.onFailure { exception ->
                Log.w(TAG, "afd.close 失败", exception)
            }
        }
        assetFileDescriptor = null

        Log.i(TAG, "解码器已释放")
    }

    // ------------------------------------------------------------ 工具

    private fun readRotation(format: MediaFormat): Int {
        val formatRotation = format.getIntOrZero(MediaFormat.KEY_ROTATION)
        if (formatRotation != 0) {
            return normalizeRotation(formatRotation)
        }

        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(context, uri)
            val metadataRotation = retriever.extractMetadata(
                MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION
            )?.toIntOrNull() ?: 0
            normalizeRotation(metadataRotation)
        } catch (exception: Throwable) {
            Log.w(TAG, "读取 rotation 失败，按 0 处理", exception)
            0
        } finally {
            runCatching { retriever.release() }
        }
    }

    private fun normalizeRotation(degrees: Int): Int {
        return ((degrees % 360) + 360) % 360
    }

    private fun MediaFormat.getIntOrZero(key: String): Int {
        if (!containsKey(key)) {
            return 0
        }
        return runCatching { getInteger(key) }.getOrDefault(0)
    }

    private fun MediaFormat.getLongOrZero(key: String): Long {
        if (!containsKey(key)) {
            return 0L
        }
        return runCatching { getLong(key) }.getOrDefault(0L)
    }
}
```

## 7. AudioPlayer.kt

> 路径：`app/src/main/java/com/transsion/videopreview/media/AudioPlayer.kt`

```kotlin
package com.transsion.videopreview.media

import android.content.Context
import android.content.res.AssetFileDescriptor
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaCodecList
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.util.Log
import kotlin.math.max

/**
 * 音频播放器：MediaExtractor 选音轨 → MediaCodec 解 PCM → AudioTrack 播放。
 *
 * 它同时实现 [PlaybackClock]：
 * - 位置来自 AudioTrack 的 playbackHeadPosition；
 * - 视频解码器按这个位置等待，实现“音频为主时钟”的音画同步；
 * - 循环/seek 时 generation +1，并记录 seekTargetUs，视频据此到同一目标；
 * - 支持 startPaused，用于导入后默认暂停。
 *
 * 线程：
 * - prepare()/start()/pause()/resume()/seekTo()/release() 由外部线程调用；
 * - audioLoop() 在独立的 AudioDecoder 线程里跑，AudioTrack.write 会自然限速；
 * - seek/循环实际在音频线程执行，避免跨线程操作 AudioTrack/codec。
 */
class AudioPlayer(
    private val context: Context,
    private val uri: Uri,
    private val listener: Listener,
) : PlaybackClock {

    interface Listener {
        fun onAudioInfo(info: AudioInfo)
        fun onAudioError(message: String, cause: Throwable?)
        fun onAudioEnded()
    }

    companion object {
        private const val TAG = "AudioPlayer"
        private const val DEQUEUE_TIMEOUT_US = 10_000L
    }

    private var mediaExtractor: MediaExtractor? = null
    private var mediaCodec: MediaCodec? = null
    private var audioTrack: AudioTrack? = null
    private var assetFileDescriptor: AssetFileDescriptor? = null
    private var audioThread: Thread? = null

    @Volatile
    private var isRunning = false

    @Volatile
    private var isPaused = false

    @Volatile
    private var isReady = false

    @Volatile
    private var isEnded = false

    /** 外部请求的 seek 位置；-1 表示没有请求 */
    @Volatile
    private var pendingSeekUs = -1L

    /** 最近一次 seek/循环的目标位置，视频用它对时钟 */
    @Volatile
    private var clockSeekTargetUs = 0L

    @Volatile
    var isLooping: Boolean = true

    /** 每次循环/seek/重置 +1，视频据此判断是否要跟随到 seekTargetUs */
    @Volatile
    private var clockGeneration = 0

    private var sampleRate = 0
    private var channelCount = 0
    private var pcmEncoding = AudioFormat.ENCODING_PCM_16BIT

    @Volatile
    private var basePtsUs = 0L
    private var hasBasePts = false
    private var discardAudioUntilUs = -1L

    /**
     * 打开音轨、选解码器、configure、创建 AudioTrack。
     * 返回 null 表示文件没有音频轨（不是错误）。
     */
    fun prepare(): AudioInfo? {
        val extractor = MediaExtractor()
        this.mediaExtractor = extractor

        var descriptor: AssetFileDescriptor? = null
        var fileDescriptorOpened = false
        try {
            descriptor = context.contentResolver.openAssetFileDescriptor(uri, "r")
            if (descriptor != null) {
                assetFileDescriptor = descriptor
                val declaredLength = descriptor.declaredLength
                if (declaredLength >= 0L) {
                    extractor.setDataSource(
                        descriptor.fileDescriptor,
                        descriptor.startOffset,
                        declaredLength
                    )
                } else {
                    extractor.setDataSource(descriptor.fileDescriptor)
                }
                fileDescriptorOpened = true
            }
        } catch (exception: Throwable) {
            Log.w(TAG, "通过 fd 打开音频失败，回退 ContentResolver", exception)
        }

        if (!fileDescriptorOpened) {
            extractor.setDataSource(context, uri, null)
        }

        var audioTrackIndex = -1
        var audioFormat: MediaFormat? = null
        for (trackIndex in 0 until extractor.trackCount) {
            val trackFormat = extractor.getTrackFormat(trackIndex)
            val mimeType = trackFormat.getString(MediaFormat.KEY_MIME) ?: continue
            if (mimeType.startsWith("audio/")) {
                audioTrackIndex = trackIndex
                audioFormat = trackFormat
                break
            }
        }

        val format = audioFormat
        if (format == null || audioTrackIndex < 0) {
            Log.i(TAG, "文件没有音频轨，静音预览")
            runCatching { extractor.release() }
            runCatching { descriptor?.close() }
            this.mediaExtractor = null
            this.assetFileDescriptor = null
            return null
        }

        extractor.selectTrack(audioTrackIndex)

        sampleRate = format.getIntOrZero(MediaFormat.KEY_SAMPLE_RATE)
        channelCount = format.getIntOrZero(MediaFormat.KEY_CHANNEL_COUNT)
        val formatPcmEncoding = format.getIntOrZero(MediaFormat.KEY_PCM_ENCODING)
        pcmEncoding = if (formatPcmEncoding == AudioFormat.ENCODING_PCM_FLOAT) {
            AudioFormat.ENCODING_PCM_FLOAT
        } else {
            AudioFormat.ENCODING_PCM_16BIT
        }

        if (sampleRate <= 0 || channelCount <= 0) {
            throw IllegalStateException("音频轨参数异常：sampleRate=$sampleRate, channels=$channelCount")
        }

        val decoderName = findAudioDecoder(format)
        val codec = MediaCodec.createByCodecName(decoderName)
        codec.configure(format, null, null, 0)
        mediaCodec = codec

        audioTrack = createAudioTrack(sampleRate, channelCount, pcmEncoding)
        val info = AudioInfo(
            mime = format.getString(MediaFormat.KEY_MIME) ?: "audio/unknown",
            sampleRate = sampleRate,
            channelCount = channelCount,
            decoderName = decoderName,
        )
        Log.i(TAG, "音频准备完成：$info")
        listener.onAudioInfo(info)
        return info
    }

    /** 启动 AudioTrack 和音频解码线程；startPaused=true 时先不出声。 */
    fun start(startPaused: Boolean = false) {
        val codec = mediaCodec ?: error("请先调用 prepare()")
        val track = audioTrack ?: error("AudioTrack 未创建")
        if (isRunning) {
            return
        }

        codec.start()
        isRunning = true
        isPaused = startPaused
        isEnded = false
        isReady = true
        basePtsUs = 0L
        hasBasePts = false
        discardAudioUntilUs = -1L
        clockSeekTargetUs = 0L
        if (!startPaused) {
            track.play()
        }
        audioThread = Thread({ audioLoop() }, "AudioDecoder").also { thread ->
            thread.start()
        }
        Log.i(TAG, "音频线程已启动：${sampleRate}Hz, ${channelCount}ch, paused=$startPaused")
    }

    /** 循环/重播时重置音频到 0。 */
    fun restart() {
        val codec = mediaCodec ?: return
        val extractor = mediaExtractor ?: return
        val track = audioTrack ?: return
        if (isRunning) {
            return
        }

        resetToStart(codec, extractor, track)
        isRunning = true
        isPaused = false
        isEnded = false
        isReady = true
        audioThread = Thread({ audioLoop() }, "AudioDecoder").also { thread ->
            thread.start()
        }
        Log.i(TAG, "音频重新播放")
    }

    // ------------------------------------------------------------ 控制

    fun pause() {
        isPaused = true
        runCatching {
            if (audioTrack?.playState == AudioTrack.PLAYSTATE_PLAYING) {
                audioTrack?.pause()
            }
        }
        Log.i(TAG, "音频暂停")
    }

    fun resume() {
        isPaused = false
        runCatching {
            if (!isEnded && audioTrack?.playState != AudioTrack.PLAYSTATE_PLAYING) {
                audioTrack?.play()
            }
        }
        Log.i(TAG, "音频恢复")
    }

    /** 请求 seek；实际执行在音频线程，保证 AudioTrack/codec 不跨线程操作。 */
    fun seekTo(positionUs: Long) {
        pendingSeekUs = positionUs.coerceAtLeast(0L)
        Log.i(TAG, "音频请求 seek 到 ${positionUs}us")
    }

    // ------------------------------------------------------------ 音频循环

    private fun audioLoop() {
        val codec = mediaCodec
        val extractor = mediaExtractor
        val track = audioTrack
        if (codec == null || extractor == null || track == null) {
            listener.onAudioError("音频循环启动失败：codec/extractor/track 为空", null)
            return
        }

        val bufferInfo = MediaCodec.BufferInfo()
        var inputEnded = false

        try {
            while (isRunning) {
                val seekTarget = pendingSeekUs
                if (seekTarget >= 0L) {
                    pendingSeekUs = -1L
                    seekToInternal(codec, extractor, track, seekTarget)
                    inputEnded = false
                    continue
                }

                if (isPaused) {
                    Thread.sleep(10L)
                    continue
                }

                if (track.playState != AudioTrack.PLAYSTATE_PLAYING && !isEnded) {
                    track.play()
                }

                if (!inputEnded) {
                    val inputBufferIndex = codec.dequeueInputBuffer(DEQUEUE_TIMEOUT_US)
                    if (inputBufferIndex >= 0) {
                        val inputBuffer = codec.getInputBuffer(inputBufferIndex)
                        if (inputBuffer == null) {
                            Log.w(TAG, "getInputBuffer($inputBufferIndex) 返回 null")
                        } else {
                            inputBuffer.clear()
                            val sampleSize = extractor.readSampleData(inputBuffer, 0)
                            if (sampleSize < 0) {
                                codec.queueInputBuffer(
                                    inputBufferIndex,
                                    0,
                                    0,
                                    0L,
                                    MediaCodec.BUFFER_FLAG_END_OF_STREAM
                                )
                                inputEnded = true
                                Log.i(TAG, "音频输入结束，已送入 EOS")
                            } else {
                                codec.queueInputBuffer(
                                    inputBufferIndex,
                                    0,
                                    sampleSize,
                                    extractor.sampleTime,
                                    0
                                )
                                extractor.advance()
                            }
                        }
                    }
                }

                when (val outputBufferIndex =
                    codec.dequeueOutputBuffer(bufferInfo, DEQUEUE_TIMEOUT_US)) {
                    MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        handleOutputFormatChanged(codec)
                    }

                    MediaCodec.INFO_TRY_AGAIN_LATER -> Unit

                    else -> {
                        if (outputBufferIndex >= 0) {
                            val presentationTimeUs =
                                bufferInfo.presentationTimeUs.coerceAtLeast(0L)
                            val isEndOfStream =
                                bufferInfo.flags and
                                    MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                            val shouldDiscard = discardAudioUntilUs >= 0L &&
                                presentationTimeUs < discardAudioUntilUs &&
                                !isEndOfStream

                            val outputBuffer = codec.getOutputBuffer(outputBufferIndex)
                            if (!shouldDiscard &&
                                outputBuffer != null &&
                                bufferInfo.size > 0
                            ) {
                                discardAudioUntilUs = -1L
                                outputBuffer.position(bufferInfo.offset)
                                outputBuffer.limit(bufferInfo.offset + bufferInfo.size)

                                if (!hasBasePts) {
                                    basePtsUs = presentationTimeUs
                                    hasBasePts = true
                                }

                                val written = track.write(
                                    outputBuffer,
                                    bufferInfo.size,
                                    AudioTrack.WRITE_BLOCKING
                                )
                                if (written < 0) {
                                    Log.e(TAG, "AudioTrack.write 失败：$written")
                                }
                            }
                            codec.releaseOutputBuffer(outputBufferIndex, false)

                            if (isEndOfStream) {
                                if (isLooping) {
                                    resetToStart(codec, extractor, track)
                                    inputEnded = false
                                    Log.i(TAG, "音频 EOS → 回到 0 秒循环")
                                } else {
                                    isEnded = true
                                    isRunning = false
                                    listener.onAudioEnded()
                                    Log.i(TAG, "音频 EOS → 停止")
                                    break
                                }
                            }
                        }
                    }
                }
            }
        } catch (exception: Throwable) {
            if (isRunning) {
                Log.e(TAG, "音频线程异常", exception)
                listener.onAudioError("音频线程异常：${exception.message}", exception)
            }
        } finally {
            Log.i(TAG, "音频线程退出")
        }
    }

    private fun handleOutputFormatChanged(codec: MediaCodec) {
        val outputFormat = codec.outputFormat
        val outputSampleRate = outputFormat.getIntOrZero(MediaFormat.KEY_SAMPLE_RATE)
        val outputChannelCount = outputFormat.getIntOrZero(MediaFormat.KEY_CHANNEL_COUNT)
        Log.i(
            TAG,
            "音频输出格式：${outputSampleRate}Hz, ${outputChannelCount}ch"
        )
        if (outputSampleRate > 0 && outputSampleRate != sampleRate) {
            Log.w(TAG, "输出采样率与配置不一致，继续按配置播放")
        }
        if (outputChannelCount > 0 && outputChannelCount != channelCount) {
            Log.w(TAG, "输出声道数与配置不一致，继续按配置播放")
        }
    }

    private fun seekToInternal(
        codec: MediaCodec,
        extractor: MediaExtractor,
        track: AudioTrack,
        positionUs: Long,
    ) {
        val targetUs = positionUs.coerceAtLeast(0L)
        runCatching { track.pause() }
        runCatching { track.flush() }

        extractor.seekTo(targetUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
        codec.flush()

        basePtsUs = targetUs
        hasBasePts = false
        discardAudioUntilUs = targetUs
        clockSeekTargetUs = targetUs
        clockGeneration += 1
        isEnded = false
        isReady = true

        if (!isPaused) {
            track.play()
        }
        Log.i(TAG, "音频 seek 完成：${targetUs}us")
    }

    private fun resetToStart(
        codec: MediaCodec,
        extractor: MediaExtractor,
        track: AudioTrack,
    ) {
        runCatching { track.pause() }
        runCatching { track.flush() }
        extractor.seekTo(0L, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
        codec.flush()
        basePtsUs = 0L
        hasBasePts = false
        discardAudioUntilUs = -1L
        clockSeekTargetUs = 0L
        clockGeneration += 1
        isEnded = false
        isReady = true
        track.play()
    }

    // ------------------------------------------------------------ PlaybackClock

    override fun positionUs(): Long {
        val track = audioTrack ?: return 0L
        val framesPlayed = track.playbackHeadPosition.toLong() and 0xFFFFFFFFL
        return basePtsUs + framesPlayed * 1_000_000L / sampleRate.coerceAtLeast(1)
    }

    override fun generation(): Int {
        return clockGeneration
    }

    override fun isClockReady(): Boolean {
        return isReady && audioTrack?.playState == AudioTrack.PLAYSTATE_PLAYING
    }

    override fun seekTargetUs(): Long {
        return clockSeekTargetUs
    }

    // ------------------------------------------------------------ 创建 AudioTrack

    private fun createAudioTrack(
        sampleRate: Int,
        channelCount: Int,
        pcmEncoding: Int,
    ): AudioTrack {
        val channelMask = when (channelCount) {
            1 -> AudioFormat.CHANNEL_OUT_MONO
            2 -> AudioFormat.CHANNEL_OUT_STEREO
            6 -> AudioFormat.CHANNEL_OUT_5POINT1
            else -> throw IllegalArgumentException("暂不支持 $channelCount 声道音频")
        }
        val bytesPerSample = if (pcmEncoding == AudioFormat.ENCODING_PCM_FLOAT) 4 else 2
        val minBufferSize = AudioTrack.getMinBufferSize(sampleRate, channelMask, pcmEncoding)
        val targetBufferSize = sampleRate * channelCount * bytesPerSample / 5
        val bufferSize = max(minBufferSize, targetBufferSize)

        val audioAttributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
            .build()
        val audioFormat = AudioFormat.Builder()
            .setEncoding(pcmEncoding)
            .setSampleRate(sampleRate)
            .setChannelMask(channelMask)
            .build()

        return AudioTrack.Builder()
            .setAudioAttributes(audioAttributes)
            .setAudioFormat(audioFormat)
            .setBufferSizeInBytes(bufferSize)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
    }

    private fun findAudioDecoder(format: MediaFormat): String {
        val decoderName = MediaCodecList(MediaCodecList.REGULAR_CODECS)
            .findDecoderForFormat(format)
        if (decoderName.isNullOrEmpty()) {
            throw IllegalStateException(
                "没有音频解码器：${format.getString(MediaFormat.KEY_MIME)}"
            )
        }
        return decoderName
    }

    // ------------------------------------------------------------ 释放

    fun release() {
        isRunning = false
        isPaused = false
        isReady = false

        val thread = audioThread
        audioThread = null
        if (thread != null && thread != Thread.currentThread()) {
            try {
                thread.join(800L)
                if (thread.isAlive) {
                    Log.w(TAG, "音频线程未在 800ms 内退出")
                }
            } catch (exception: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }

        audioTrack?.let { track ->
            runCatching { track.pause() }
            runCatching { track.flush() }
            runCatching { track.release() }
        }
        audioTrack = null

        mediaCodec?.let { codec ->
            runCatching { codec.stop() }
            runCatching { codec.release() }
        }
        mediaCodec = null

        mediaExtractor?.let { extractor ->
            runCatching { extractor.release() }
        }
        mediaExtractor = null

        assetFileDescriptor?.let { descriptor ->
            runCatching { descriptor.close() }
        }
        assetFileDescriptor = null

        Log.i(TAG, "音频播放器已释放")
    }

    private fun MediaFormat.getIntOrZero(key: String): Int {
        if (!containsKey(key)) {
            return 0
        }
        return runCatching { getInteger(key) }.getOrDefault(0)
    }
}
```

## 8. PlaybackClock.kt

> 路径：`app/src/main/java/com/transsion/videopreview/media/PlaybackClock.kt`

```kotlin
package com.transsion.videopreview.media

/**
 * 视频同步用的时钟。
 *
 * 有音频时由 AudioPlayer 实现，位置来自 AudioTrack 的播放头；
 * 没有音频时 VideoDecoder 回退到系统墙钟。
 */
interface PlaybackClock {
    /** 当前播放位置，微秒 */
    fun positionUs(): Long

    /** 每次循环/seek/重置 +1，视频据此判断是否要跟随到 seekTargetUs */
    fun generation(): Int

    /** 音频是否已经启动、可以取位置 */
    fun isClockReady(): Boolean

    /** 最近一次 seek/循环的目标位置，微秒 */
    fun seekTargetUs(): Long
}
```

## 9. AudioInfo.kt

> 路径：`app/src/main/java/com/transsion/videopreview/media/AudioInfo.kt`

```kotlin
package com.transsion.videopreview.media

/** 音频轨的静态信息，用于界面显示。 */
data class AudioInfo(
    val mime: String,
    val sampleRate: Int,
    val channelCount: Int,
    val decoderName: String,
)
```

## 10. VideoInfo.kt

> 路径：`app/src/main/java/com/transsion/videopreview/media/VideoInfo.kt`

```kotlin
package com.transsion.videopreview.media

/**
 * 职责：纯数据类，描述一路视频轨的“静态信息”，供 UI 顶部信息条显示。
 * 不持有任何资源，可在任意线程创建/传递。
 *
 * 字段来源：
 *  - mime / width / height / rotationDegrees / durationUs 全部来自 MediaExtractor 的 track MediaFormat，
 *    所以换容器/编码（avc / hevc / vp9 / av01）都不用改代码。
 *  - decoderName 来自 MediaCodecList(REGULAR_CODECS).findDecoderForFormat()。
 */
data class VideoInfo(
    /** 视频 MIME，例如 video/avc、video/hevc、video/x-vnd.on2.vp9、video/av01 */
    val mime: String,
    /** 编码宽（未经旋转）。注意这是“显示宽”，不是 stride 宽 */
    val width: Int,
    /** 编码高（未经旋转） */
    val height: Int,
    /** 容器里的旋转元数据（0/90/180/270），来自 MediaFormat.KEY_ROTATION，缺失时为 0 */
    val rotationDegrees: Int,
    /** 时长，微秒；拿不到时为 0 */
    val durationUs: Long,
    /** 系统为这个 format 选出的解码器组件名，例如 c2.qti.avc.decoder */
    val decoderName: String,
    /** 视频轨在 extractor 里的索引，调试用 */
    val trackIndex: Int,
) {
    /** 旋转 90/270 时宽高互换，UI 上显示“显示尺寸”时用它 */
    val displayWidth: Int get() = if (rotationDegrees % 180 == 0) width else height
    val displayHeight: Int get() = if (rotationDegrees % 180 == 0) height else width
}
```

## 11. ThumbnailTimelineCalculator.kt

> 路径：`app/src/main/java/com/transsion/videopreview/media/ThumbnailTimelineCalculator.kt`

```kotlin
package com.transsion.videopreview.media

import kotlin.math.ceil

/**
 * 时间轴缩略图采样计算。
 *
 * 只负责“算多少张、每张取什么时间”，不负责解码、裁剪或绘制。
 *
 * 张数：
 *   trackWidthPx = durationSeconds * pxPerSecond
 *   count = clamp(ceil(trackWidthPx / thumbnailSizePx), minCount, maxCount)
 *
 * 时间点（每个格子取中点）：
 *   timeUs = durationUs * (index + 0.5) / count
 */
object ThumbnailTimelineCalculator {

    const val DEFAULT_MIN_COUNT = 3
    const val DEFAULT_MAX_COUNT = 40

    data class Sample(
        val index: Int,
        val timeUs: Long,
    )

    data class Plan(
        val count: Int,
        val trackWidthPx: Float,
        val thumbnailSizePx: Int,
        val samples: List<Sample>,
    )

    fun calculateCount(
        trackWidthPx: Float,
        thumbnailSizePx: Int,
        minCount: Int = DEFAULT_MIN_COUNT,
        maxCount: Int = DEFAULT_MAX_COUNT,
    ): Int {
        require(thumbnailSizePx > 0) {
            "thumbnailSizePx must be greater than 0"
        }
        require(minCount > 0 && minCount <= maxCount) {
            "minCount must be greater than 0 and less than or equal to maxCount"
        }
        if (trackWidthPx <= 0f) {
            return minCount
        }
        val rawCount = ceil(trackWidthPx / thumbnailSizePx).toInt()
        return rawCount.coerceIn(minCount, maxCount)
    }

    fun buildSamples(durationUs: Long, count: Int): List<Sample> {
        if (durationUs <= 0L || count <= 0) {
            return emptyList()
        }
        return List(count) { index ->
            val progress = (index + 0.5) / count.toDouble()
            Sample(
                index = index,
                timeUs = (durationUs * progress)
                    .toLong()
                    .coerceIn(0L, (durationUs - 1L).coerceAtLeast(0L)),
            )
        }
    }

    fun buildPlan(
        durationUs: Long,
        pxPerSecond: Float,
        thumbnailSizePx: Int,
        minCount: Int = DEFAULT_MIN_COUNT,
        maxCount: Int = DEFAULT_MAX_COUNT,
    ): Plan? {
        if (durationUs <= 0L || pxPerSecond <= 0f || thumbnailSizePx <= 0) {
            return null
        }
        val durationSeconds = durationUs / 1_000_000f
        val trackWidthPx = durationSeconds * pxPerSecond
        val count = calculateCount(
            trackWidthPx = trackWidthPx,
            thumbnailSizePx = thumbnailSizePx,
            minCount = minCount,
            maxCount = maxCount,
        )
        return Plan(
            count = count,
            trackWidthPx = trackWidthPx,
            thumbnailSizePx = thumbnailSizePx,
            samples = buildSamples(durationUs, count),
        )
    }
}
```

## 12. ThumbnailLoader.kt

> 路径：`app/src/main/java/com/transsion/videopreview/media/ThumbnailLoader.kt`

```kotlin
package com.transsion.videopreview.media

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.util.Log
import java.util.concurrent.Executors
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * 视频缩略图加载器（单线程后台执行）。
 *
 * 只负责按 [ThumbnailTimelineCalculator] 算出的时间点取帧：
 * - 张数：trackWidthPx = durationSeconds × pxPerSecond；
 *         count = clamp(ceil(trackWidthPx / thumbnailSizePx), 3, 40)；
 * - 时间点：每个格子取中点 timeUs = durationUs × (index + 0.5) / count；
 * - 画面统一 centerCrop 成正方形，不负责时间轴布局。
 *
 * Demo 的轨道宽度固定为屏幕可用宽度，所以 pxPerSecond 由
 * “轨道宽度 ÷ 时长”反算；以后加时间轴缩放时传真实 pxPerSecond 即可。
 */
class ThumbnailLoader(
    private val context: Context,
    private val uri: Uri,
) {

    companion object {
        private const val TAG = "ThumbnailLoader"
        private const val THUMBNAIL_SIZE_DP = 40f
    }

    private val executor = Executors.newSingleThreadExecutor()
    @Volatile
    private var requestId = 0

    fun load(
        durationUs: Long,
        contentWidth: Int,
        contentHeight: Int,
        trackWidth: Int,
        trackHeight: Int,
        callback: (List<Bitmap>) -> Unit,
    ) {
        if (durationUs <= 0L || trackWidth <= 0 || trackHeight <= 0) {
            return
        }
        val width = if (contentWidth > 0) contentWidth else 16
        val height = if (contentHeight > 0) contentHeight else 9
        val contentAspect = width.toFloat() / height.toFloat()

        // Demo 没有时间轴缩放：用轨道宽度反算 pxPerSecond，
        // 让视频片段正好铺满当前可见轨道。
        val density = context.resources.displayMetrics.density
        val thumbnailSizePx = (THUMBNAIL_SIZE_DP * density)
            .roundToInt()
            .coerceAtLeast(1)
        val durationSeconds = durationUs / 1_000_000f
        val pxPerSecond = trackWidth / durationSeconds.coerceAtLeast(0.001f)

        val plan = ThumbnailTimelineCalculator.buildPlan(
            durationUs = durationUs,
            pxPerSecond = pxPerSecond,
            thumbnailSizePx = thumbnailSizePx,
        ) ?: return
        Log.i(
            TAG,
            "缩略图计划：count=${plan.count}, trackWidthPx=${plan.trackWidthPx}, " +
                "pxPerSecond=$pxPerSecond, thumbnailSizePx=$thumbnailSizePx"
        )

        val squareSize = min(plan.thumbnailSizePx, trackHeight)

        // 先按视频比例取一张“能盖住正方形”的图，再 centerCrop 成正方形，
        // 避免 getScaledFrameAtTime 直接压成正方形导致画面拉伸。
        val coverWidth: Int
        val coverHeight: Int
        if (contentAspect >= 1f) {
            coverHeight = squareSize
            coverWidth = (squareSize * contentAspect).roundToInt().coerceAtLeast(squareSize)
        } else {
            coverWidth = squareSize
            coverHeight = (squareSize / contentAspect).roundToInt().coerceAtLeast(squareSize)
        }

        val currentRequest = ++requestId
        executor.execute {
            val bitmaps = mutableListOf<Bitmap>()
            val retriever = MediaMetadataRetriever()
            try {
                retriever.setDataSource(context, uri)
                for (sample in plan.samples) {
                    if (currentRequest != requestId) {
                        break
                    }
                    val bitmap = extractFrame(
                        retriever,
                        sample.timeUs,
                        coverWidth,
                        coverHeight,
                        squareSize
                    )
                    // 失败也保留槽位，避免列表变短导致后续缩略图与时间点错位
                    bitmaps.add(bitmap ?: createPlaceholder(squareSize))
                }
            } catch (exception: Throwable) {
                Log.w(TAG, "加载缩略图失败", exception)
            } finally {
                runCatching { retriever.release() }
            }

            if (currentRequest != requestId) {
                bitmaps.forEach { bitmap ->
                    if (!bitmap.isRecycled) {
                        bitmap.recycle()
                    }
                }
                return@execute
            }
            callback(bitmaps)
        }
    }

    fun release() {
        requestId += 1
        executor.shutdownNow()
    }

    private fun extractFrame(
        retriever: MediaMetadataRetriever,
        timeUs: Long,
        width: Int,
        height: Int,
        squareSize: Int,
    ): Bitmap? {
        return try {
            val cover = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                retriever.getScaledFrameAtTime(
                    timeUs,
                    MediaMetadataRetriever.OPTION_CLOSEST,
                    width,
                    height
                )
            } else {
                val original = retriever.getFrameAtTime(
                    timeUs,
                    MediaMetadataRetriever.OPTION_CLOSEST
                )
                if (original == null) {
                    null
                } else {
                    Bitmap.createScaledBitmap(original, width, height, true).also {
                        if (it !== original && !original.isRecycled) {
                            original.recycle()
                        }
                    }
                }
            }
            cover?.let { centerCropToSquare(it, squareSize) }
        } catch (exception: Throwable) {
            Log.w(TAG, "取缩略图失败：timeUs=$timeUs", exception)
            null
        }
    }

    private fun createPlaceholder(size: Int): Bitmap {
        return Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888).apply {
            eraseColor(0xFF222222.toInt())
        }
    }

    private fun centerCropToSquare(bitmap: Bitmap, size: Int): Bitmap {
        var source = bitmap
        if (source.width < size || source.height < size) {
            val scale = max(
                size.toFloat() / source.width.toFloat(),
                size.toFloat() / source.height.toFloat()
            )
            val scaledWidth = ceil(source.width * scale).toInt().coerceAtLeast(size)
            val scaledHeight = ceil(source.height * scale).toInt().coerceAtLeast(size)
            val scaled = Bitmap.createScaledBitmap(source, scaledWidth, scaledHeight, true)
            if (scaled !== source && !source.isRecycled) {
                source.recycle()
            }
            source = scaled
        }

        val left = (source.width - size) / 2
        val top = (source.height - size) / 2
        val cropped = Bitmap.createBitmap(source, left, top, size, size)
        if (cropped !== source && !source.isRecycled) {
            source.recycle()
        }
        return cropped
    }
}
```

## 13. ThumbnailTrackView.kt

> 路径：`app/src/main/java/com/transsion/videopreview/ui/ThumbnailTrackView.kt`

```kotlin
package com.transsion.videopreview.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.util.AttributeSet
import android.util.TypedValue
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import androidx.core.content.ContextCompat
import com.transsion.videopreview.R
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * 视频缩略图轨道。
 *
 * 只负责：
 * - 画一排正方形缩略图（centerCrop）；
 * - 画一个游标；
 * - 把触摸位置换算成 0..1 的进度，回调给 Activity。
 *
 * 不负责解码、不负责 seek，保持 View 纯粹。
 */
class ThumbnailTrackView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : View(context, attrs, defStyleAttr) {

    private var thumbnails: List<Bitmap> = emptyList()
    private var durationUs: Long = 0L
    private var progress: Float = 0f
    private var onSeekListener: ((progress: Float, isFinal: Boolean) -> Unit)? = null
    private var downX: Float = 0f
    private var isDragging: Boolean = false
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop

    private val gapPx = resources.getDimensionPixelSize(R.dimen.thumbnail_gap)
    private val cursorWidthPx = resources.getDimensionPixelSize(R.dimen.thumbnail_cursor_width)
    private val cursorRadiusPx = resources.getDimensionPixelSize(R.dimen.thumbnail_cursor_radius)

    private val bitmapPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val cursorPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.track_cursor)
        style = Paint.Style.FILL
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.track_text)
        textSize = TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_SP,
            12f,
            resources.displayMetrics
        )
        textAlign = Paint.Align.CENTER
    }
    private val backgroundPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.track_background)
        style = Paint.Style.FILL
    }
    private val thumbnailRect = RectF()
    private val sourceRect = Rect()
    private var stripCache: Bitmap? = null

    init {
        isClickable = true
        isFocusable = true
    }

    fun setOnSeekListener(listener: ((Float, Boolean) -> Unit)?) {
        onSeekListener = listener
    }

    fun setDurationUs(durationUs: Long) {
        this.durationUs = durationUs.coerceAtLeast(0L)
        rebuildStripCache()
    }

    fun setProgress(value: Float) {
        progress = value.coerceIn(0f, 1f)
        invalidate()
    }

    fun setThumbnails(newThumbnails: List<Bitmap>) {
        val oldThumbnails = thumbnails
        thumbnails = newThumbnails
        oldThumbnails.forEach { old ->
            if (old !in newThumbnails && !old.isRecycled) {
                old.recycle()
            }
        }
        rebuildStripCache()
    }

    /** 页面销毁时回收缩略图，避免 Bitmap 泄漏。 */
    fun release() {
        thumbnails.forEach { bitmap ->
            if (!bitmap.isRecycled) {
                bitmap.recycle()
            }
        }
        thumbnails = emptyList()
        stripCache?.recycle()
        stripCache = null
        onSeekListener = null
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        rebuildStripCache()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (width <= 0 || height <= 0) {
            return
        }
        if (stripCache == null) {
            rebuildStripCache()
        }
        // 缩略图轨道是静态的，只在尺寸/图片变化时重建缓存；
        // 播放时每帧只画缓存 + 游标，避免反复 draw 10 张 Bitmap。
        stripCache?.let { cache ->
            if (!cache.isRecycled) {
                canvas.drawBitmap(cache, 0f, 0f, null)
            }
        }
        drawCursor(canvas)
    }

    private fun rebuildStripCache() {
        if (width <= 0 || height <= 0) {
            return
        }
        val oldCache = stripCache
        val cache = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val cacheCanvas = Canvas(cache)
        cacheCanvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), backgroundPaint)
        drawThumbnails(cacheCanvas)
        stripCache = cache
        oldCache?.recycle()
        invalidate()
    }

    private fun drawThumbnails(canvas: Canvas) {
        if (thumbnails.isEmpty()) {
            if (durationUs > 0L) {
                canvas.drawText(
                    context.getString(R.string.thumbnail_loading),
                    width / 2f,
                    height / 2f - (textPaint.ascent() + textPaint.descent()) / 2f,
                    textPaint
                )
            }
            return
        }

        val count = thumbnails.size
        val totalGap = gapPx * (count - 1)
        val slotWidth = (width - totalGap).toFloat() / count
        if (slotWidth <= 0f) {
            return
        }

        // 每个格子是正方形：边长取槽宽和轨道高度的较小值。
        val cellSize = min(slotWidth, height.toFloat())
        val cellTop = (height - cellSize) / 2f
        var left = 0f
        for (bitmap in thumbnails) {
            if (bitmap.isRecycled) {
                left += slotWidth + gapPx
                continue
            }

            // centerCrop：从源图中心取正方形，再画到正方形格子里。
            val sourceSize = min(bitmap.width, bitmap.height)
            val sourceLeft = (bitmap.width - sourceSize) / 2
            val sourceTop = (bitmap.height - sourceSize) / 2
            sourceRect.set(
                sourceLeft,
                sourceTop,
                sourceLeft + sourceSize,
                sourceTop + sourceSize
            )

            val cellLeft = left + (slotWidth - cellSize) / 2f
            thumbnailRect.set(cellLeft, cellTop, cellLeft + cellSize, cellTop + cellSize)
            canvas.drawBitmap(bitmap, sourceRect, thumbnailRect, bitmapPaint)
            left += slotWidth + gapPx
        }
    }

    private fun drawCursor(canvas: Canvas) {
        val x = progress * width
        val halfWidth = max(cursorWidthPx / 2f, 1f)
        canvas.drawRect(x - halfWidth, 0f, x + halfWidth, height.toFloat(), cursorPaint)
        canvas.drawCircle(x, cursorRadiusPx.toFloat(), cursorRadiusPx.toFloat(), cursorPaint)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!isEnabled) {
            return false
        }
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                downX = event.x
                isDragging = false
                updateProgressFromX(event.x)
                onSeekListener?.invoke(progress, false)
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                if (abs(event.x - downX) > touchSlop) {
                    isDragging = true
                }
                updateProgressFromX(event.x)
                onSeekListener?.invoke(progress, false)
                return true
            }

            MotionEvent.ACTION_UP -> {
                if (isDragging || thumbnails.isEmpty()) {
                    updateProgressFromX(event.x)
                } else {
                    // 轻点缩略图：吸附到该缩略图的中心时间，
                    // 这样预览帧和缩略图代表的时间点严格一致。
                    snapToNearestThumbnail(event.x)
                }
                onSeekListener?.invoke(progress, true)
                performClick()
                return true
            }

            MotionEvent.ACTION_CANCEL -> {
                onSeekListener?.invoke(progress, true)
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    private fun snapToNearestThumbnail(x: Float) {
        if (thumbnails.isEmpty() || width <= 0) {
            updateProgressFromX(x)
            return
        }
        val count = thumbnails.size
        val totalGap = gapPx * (count - 1)
        val slotWidth = (width - totalGap).toFloat() / count
        if (slotWidth <= 0f) {
            updateProgressFromX(x)
            return
        }
        val index = (x / (slotWidth + gapPx)).toInt().coerceIn(0, count - 1)
        progress = (index + 0.5f) / count
        invalidate()
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    private fun updateProgressFromX(x: Float) {
        progress = (x / width.coerceAtLeast(1)).coerceIn(0f, 1f)
        invalidate()
    }
}
```

## 14. activity_main.xml

> 路径：`app/src/main/res/layout/activity_main.xml`

```xml
<?xml version="1.0" encoding="utf-8"?>
<!--
  主页：标题 + 说明 + “选择视频”按钮。
  所有可见文案都来自 strings.xml，布局里不硬编码字符串。
-->
<ScrollView xmlns:android="http://schemas.android.com/apk/res/android"
    android:layout_width="match_parent"
    android:layout_height="match_parent"
    android:fillViewport="true">

    <LinearLayout
        android:layout_width="match_parent"
        android:layout_height="wrap_content"
        android:gravity="center_horizontal"
        android:orientation="vertical"
        android:paddingLeft="24dp"
        android:paddingTop="72dp"
        android:paddingRight="24dp"
        android:paddingBottom="32dp">

        <TextView
            android:id="@+id/tvTitle"
            android:layout_width="wrap_content"
            android:layout_height="wrap_content"
            android:text="@string/main_title"
            android:textColor="@color/info_bar_text"
            android:textSize="26sp"
            android:textStyle="bold" />

        <TextView
            android:id="@+id/tvDesc"
            android:layout_width="match_parent"
            android:layout_height="wrap_content"
            android:layout_marginTop="20dp"
            android:lineSpacingExtra="4dp"
            android:text="@string/main_desc"
            android:textColor="#CCFFFFFF"
            android:textSize="14sp" />

        <Button
            android:id="@+id/btnPickVideo"
            android:layout_width="match_parent"
            android:layout_height="wrap_content"
            android:layout_marginTop="40dp"
            android:minHeight="52dp"
            android:text="@string/btn_pick_video"
            android:textAllCaps="false"
            android:textSize="16sp" />

    </LinearLayout>

</ScrollView>
```

## 15. activity_preview.xml

> 路径：`app/src/main/res/layout/activity_preview.xml`

```xml
<?xml version="1.0" encoding="utf-8"?>
<!--
  预览页：
  1) 顶部信息条：MIME / 分辨率 / 旋转 / 时长 / 解码器名。
  2) 视频预览 80%：SurfaceView 按原始宽高比完整居中显示，不裁剪、不拉伸。
  3) 留白 5%。
  4) 缩略图轨道 15%：正方形 centerCrop + 游标。
  5) 底部按钮：播放暂停 / 循环开关。
   信息条和按钮不覆盖视频，保证画面完整可见。
-->
<LinearLayout xmlns:android="http://schemas.android.com/apk/res/android"
    android:layout_width="match_parent"
    android:layout_height="match_parent"
    android:orientation="vertical">

    <TextView
        android:id="@+id/infoText"
        android:layout_width="match_parent"
        android:layout_height="wrap_content"
        android:background="@color/info_bar_background"
        android:lineSpacingExtra="2dp"
        android:paddingStart="12dp"
        android:paddingTop="8dp"
        android:paddingEnd="12dp"
        android:paddingBottom="8dp"
        android:text="@string/preview_preparing"
        android:textColor="@color/info_bar_text"
        android:textSize="12sp" />

    <!-- 80%：视频预览，内部仍按原始比例居中，不裁剪不拉伸 -->
    <FrameLayout
        android:layout_width="match_parent"
        android:layout_height="0dp"
        android:layout_weight="80">

        <SurfaceView
            android:id="@+id/surfaceView"
            android:layout_width="match_parent"
            android:layout_height="match_parent" />

        <TextView
            android:id="@+id/errorText"
            android:layout_width="match_parent"
            android:layout_height="wrap_content"
            android:layout_gravity="center"
            android:background="@color/info_bar_background"
            android:padding="16dp"
            android:textColor="@color/error_text"
            android:textSize="13sp"
            android:visibility="gone" />
    </FrameLayout>

    <!-- 5%：留白，隔开预览和缩略图轨道 -->
    <Space
        android:layout_width="match_parent"
        android:layout_height="0dp"
        android:layout_weight="5" />

    <!-- 15%：缩略图轨道 + 游标 -->
    <com.transsion.videopreview.ui.ThumbnailTrackView
        android:id="@+id/thumbnailTrack"
        android:layout_width="match_parent"
        android:layout_height="0dp"
        android:layout_marginStart="12dp"
        android:layout_marginEnd="12dp"
        android:layout_weight="15" />

    <LinearLayout
        android:id="@+id/bottomBar"
        android:layout_width="match_parent"
        android:layout_height="wrap_content"
        android:background="@color/info_bar_background"
        android:gravity="center_vertical"
        android:orientation="horizontal"
        android:paddingStart="8dp"
        android:paddingTop="8dp"
        android:paddingEnd="8dp"
        android:paddingBottom="8dp">

        <Button
            android:id="@+id/playPauseButton"
            android:layout_width="0dp"
            android:layout_height="wrap_content"
            android:layout_weight="1"
            android:text="@string/btn_pause"
            android:textAllCaps="false"
            android:textSize="13sp" />

        <Button
            android:id="@+id/loopButton"
            android:layout_width="0dp"
            android:layout_height="wrap_content"
            android:layout_marginStart="6dp"
            android:layout_weight="1"
            android:text="@string/btn_loop_on"
            android:textAllCaps="false"
            android:textSize="13sp" />
    </LinearLayout>

</LinearLayout>
```

## 16. colors.xml

> 路径：`app/src/main/res/values/colors.xml`

```xml
<?xml version="1.0" encoding="utf-8"?>
<resources>
    <!-- 预览底色：SurfaceView 未出图前是纯黑，避免白闪 -->
    <color name="preview_background">#FF000000</color>
    <color name="info_bar_background">#B3000000</color>
    <color name="info_bar_text">#FFFFFFFF</color>
    <color name="error_text">#FFFF6B6B</color>
    <color name="track_background">#CC111111</color>
    <color name="track_cursor">#FFFF5252</color>
    <color name="track_text">#AAFFFFFF</color>
</resources>
```

## 17. dimens.xml

> 路径：`app/src/main/res/values/dimens.xml`

```xml
<?xml version="1.0" encoding="utf-8"?>
<resources>
    <dimen name="thumbnail_gap">2dp</dimen>
    <dimen name="thumbnail_cursor_width">2dp</dimen>
    <dimen name="thumbnail_cursor_radius">5dp</dimen>
</resources>
```

## 18. strings.xml

> 路径：`app/src/main/res/values/strings.xml`

```xml
<?xml version="1.0" encoding="utf-8"?>
<resources>
    <string name="app_name">视频预览（音画同步+缩略图）</string>

    <!-- 主页 -->
    <string name="main_title">视频预览（音画同步 + 视频缩略图）</string>
    <string name="main_desc">MediaExtractor + MediaCodec + SurfaceView + AudioTrack 的零拷贝视频预览。\n\n视频用 ES3 + VAO 绘制，音频用 AudioTrack 播放，画面以音频播放头为主时钟做同步；底部缩略图轨道可以拖动游标 Seek，播放中会先暂停再 Seek。</string>
    <string name="btn_pick_video">选择视频</string>

    <!-- 预览页 -->
    <string name="preview_preparing">正在准备解码器…</string>
    <string name="btn_play">播放</string>
    <string name="btn_pause">暂停</string>
    <string name="btn_replay">重播</string>
    <string name="btn_loop_on">循环：开</string>
    <string name="btn_loop_off">循环：关</string>
    <string name="toast_no_uri">没有拿到视频 URI，已退出预览</string>

    <!-- 顶部信息条：MIME / 尺寸 / 旋转 / 时长 / 解码器 -->
    <string name="info_format">MIME：%1$s　分辨率：%2$s　旋转：%3$s　时长：%4$s\n解码器：%5$s</string>
    <string name="info_rotation_degrees">%1$d°</string>
    <string name="info_size">%1$d×%2$d</string>
    <string name="info_duration_unknown">未知</string>
    <string name="info_name_prefix">文件：%1$s\n</string>
    <string name="info_audio_format">音频：%1$s　%2$d Hz　%3$d 声道</string>
    <string name="info_audio_none">音频：无（静音预览）</string>
    <string name="thumbnail_loading">缩略图加载中…</string>

    <!-- 错误提示 -->
    <string name="error_prefix">错误：%1$s</string>
</resources>
```

## 19. themes.xml

> 路径：`app/src/main/res/values/themes.xml`

```xml
<?xml version="1.0" encoding="utf-8"?>
<resources>
    <!-- 基于 AppCompat（AppCompatActivity 要求），无 ActionBar，界面全部自绘 -->
    <style name="Theme.VideoPreview" parent="Theme.AppCompat.Light.NoActionBar">
        <item name="android:windowBackground">@color/preview_background</item>
        <item name="android:statusBarColor">#FF000000</item>
        <item name="android:navigationBarColor">#FF000000</item>
    </style>
</resources>
```
