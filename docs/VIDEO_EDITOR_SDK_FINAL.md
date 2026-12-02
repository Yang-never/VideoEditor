# 视频编辑 SDK 最终架构

> 分支：`video+clip`  
> 目标：MVI 的统一指令调度 + `EditorState` / `StateFlow`，但去掉 EditorStore、Intent/Effect、Reducer、Transition、命令队列等异步转发层。

---

## 1. 最终数据流

```text
Activity
  │
  ├── editor.play()
  ├── editor.pause()
  ├── editor.seekTo(...)
  ├── editor.setTrim(...)
  ├── editor.export()
  │
  ▼
VideoEditor.dispatch(EditorCommand)
  │
  ├── 同步更新 EditorState
  │       └── StateFlow → Activity
  │
  └── 同步调用 PreviewEngine / ExportEngine
          │
          └── Engine Event
                  └── dispatch(EditorCommand)
                          └── 同步更新 EditorState
                                  └── StateFlow → Activity
```

特点：

```text
只有一个公开门面 VideoEditor
State 更新同步
Engine 命令同步调用
没有 Effect 队列
没有 Intent → reduce → Transition 的二次映射
只有导出编码本身是长任务
```

---

## 2. 核心类

```text
com.videopreview.sdk
├── core
│   ├── EditorState
│   ├── EditorCommand
│   ├── PlaybackState
│   ├── ExportState
│   ├── TimeRange
│   ├── MediaSource
│   └── MediaMetadata
│
├── editor
│   └── VideoEditor
│
├── plugin
│   ├── EditorPlugin
│   ├── EditorPluginRegistry
│   ├── EditorCapability
│   ├── EditorFeature
│   └── EditorHost
│
├── preview
├── thumbnail
├── exporting
├── capture
└── render
```

| 类 | 职责 |
|---|---|
| `EditorState` | 唯一状态数据 |
| `EditorCommand` | 统一指令 |
| `VideoEditor` | 同步调度、状态更新、组件编排 |
| `PreviewEngine` | 预览/播放能力 |
| `ExportEngine` | 导出能力 |
| `ThumbnailEngine` | 缩略图数据能力 |
| `CaptureEngine` | 截屏扩展 |
| `RenderEffect` | 滤镜/调节/变换/遮罩共享渲染扩展 |
| `EditorPluginRegistry` | 类型/能力查找与动态替换 |
| `EditorFeature` | 功能插件 |
| `EditorHost` | Feature 受控门面 |

已删除：

```text
EditorStore
EditorReducer
EditorIntent
EditorEffect
EditorTransition
CommandQueue
TrimController
```

---

## 3. VideoEditor 公共 API

```kotlin
val state: StateFlow<EditorState>

fun play()
fun pause()
fun togglePlay()
fun toggleMute()
fun toggleLooping()
fun seekTo(positionUs: Long, isFinal: Boolean)
fun setTrim(range: TimeRange)
fun export()

fun attach(source: MediaSource)
fun pausePreview()
fun resumePreview()
fun release()
```

统一指令入口：

```kotlin
fun dispatch(command: EditorCommand)
```

宿主可以直接调用命令方法，也可以走统一 dispatch。

---

## 4. 同步 dispatch

```kotlin
@Synchronized
override fun dispatch(command: EditorCommand) {
    try {
        if (command is EditorCommand.Feature) {
            plugins.find(
                EditorFeature::class.java,
                command.featureId,
            )?.handle(command)
            return
        }

        when (command) {
            is EditorCommand.MediaLoaded -> handleMediaLoaded(command)
            EditorCommand.TogglePlay -> handleTogglePlay()
            EditorCommand.ToggleMute -> handleToggleMute()
            EditorCommand.ToggleLooping -> handleToggleLooping()
            is EditorCommand.SeekTo -> handleSeekTo(command)
            is EditorCommand.ScrubTo -> handleScrubTo(command)
            is EditorCommand.PositionChanged -> update { ... }
            is EditorCommand.PlaybackEnded -> update { ... }
            is EditorCommand.TrimChanged -> update { ... }
            EditorCommand.ExportClicked -> handleExportClicked()
            is EditorCommand.ExportProgress -> update { ... }
            is EditorCommand.ExportSucceeded -> update { ... }
            is EditorCommand.ExportFailed -> update { ... }
            is EditorCommand.Error -> update { ... }
            EditorCommand.ClearError -> update { ... }
            is EditorCommand.Feature -> Unit
        }
    } catch (error: Throwable) {
        reportError(error)
    }
}
```

`update`：

```kotlin
private fun update(block: (EditorState) -> EditorState) {
    mutableState.update(block)
}
```

State 在 Engine 命令之前更新，UI 立即看到结果。

---

## 5. 引擎事件直接更新状态

```kotlin
private fun onPreviewEvent(event: PreviewEvent) {
    when (event) {
        is PreviewEvent.MetadataReady -> dispatch(
            EditorCommand.MediaLoaded(source, event.metadata)
        )

        is PreviewEvent.Position -> dispatch(
            EditorCommand.PositionChanged(event.positionUs)
        )

        is PreviewEvent.Ended -> dispatch(
            EditorCommand.PlaybackEnded(true)
        )

        is PreviewEvent.Error -> dispatch(
            EditorCommand.Error(event.message)
        )
    }
}
```

没有中间 Intent 层，没有 Effect 队列。

---

## 6. 导出

导出命令同步启动：

```kotlin
fun export() {
    dispatch(EditorCommand.ExportClicked)
}
```

`handleExportClicked()`：

```text
校验 source / metadata / busy
暂停预览
State 改为 Preparing
启动 exportJob
```

导出编码仍然是长任务：

```kotlin
exportJob = scope.launch {
    engine.export(request).collect { event ->
        dispatch(EditorCommand.ExportProgress(...))
        ...
    }
}
```

导出进度：

```text
ExportEvent
  → dispatch(EditorCommand.ExportProgress)
  → EditorState.export
  → StateFlow
  → Activity 更新 Dialog
```

因此：

```text
命令调度同步
导出编码异步
UI 状态始终通过 StateFlow
不再有 Effect 异步转发
```

---

## 7. 动态扩展

### 类型/能力查找

```kotlin
plugins.find(PreviewEngine::class.java)
plugins.find(ExportEngine::class.java, "custom-export")
plugins.all(ThumbnailEngine::class.java)
plugins.byCapability(EditorCapability.FILTER)
```

### 运行时替换

```kotlin
editor.register(CustomExportEngine())
editor.unregister("custom-export")
```

支持：

```text
PreviewEngine
ExportEngine
ThumbnailEngine
RenderEffect
EditorFeature
```

### Feature

```kotlin
interface EditorFeature : EditorPlugin {
    val state: StateFlow<out EditorFeatureState>?
        get() = null

    fun attach(host: EditorHost)
    fun detach()
    fun handle(command: EditorCommand.Feature): Boolean
}
```

```kotlin
editor.dispatch(
    EditorCommand.Feature(
        featureId = "filter",
        payload = FilterCommand.Set("warm"),
    )
)
```

Feature 自己持有滤镜、变换、遮罩、图片/LivePhoto 草稿状态。

### RenderEffect

```kotlin
interface RenderEffect : EditorPlugin {
    val order: Int
    fun apply(frame: RenderFrame): RenderFrame
    fun release()
}
```

同一个效果列表会下发给：

```text
PreviewEngine.setRenderEffects()
ExportEngine.setRenderEffects()
```

### CaptureEngine

```kotlin
interface CaptureEngine : EditorPlugin {
    suspend fun capture(request: CaptureRequest): CaptureResult
    fun cancel()
}
```

### MediaKind

```kotlin
enum class MediaKind {
    VIDEO,
    IMAGE,
    LIVE_PHOTO,
}
```

---

## 8. 数据模型

```text
EditorState
├── source: MediaSource?
├── metadata: MediaMetadata?
├── playback: PlaybackState
├── trim: TimeRange
├── export: ExportState
└── error: String?
```

状态分组保持：

```text
playback 独立
export 独立
trim 独立
```

不把所有字段拍平，避免后续图片/滤镜/遮罩字段污染核心状态。

---

## 9. 验证结果

构建/测试：

```text
:app:assembleDebug                 BUILD SUCCESSFUL
:video-editor-sdk:assembleRelease  BUILD SUCCESSFUL
:video-editor-sdk:testDebugUnitTest BUILD SUCCESSFUL
:video-editor-sdk:publishToMavenLocal BUILD SUCCESSFUL
```

真机（Infinix X6878 / Android 17 / `16306705AR106878`）：

```text
预览正常
缩略图正常
黄色选区正常
播放/暂停正常
静音正常
1080p 全时长导出成功
1080p 区间裁剪导出成功
最近任务恢复正常
```

导出结果：

```text
VideoPreview_20261202_105623.mp4
duration=3492ms
size=3,468,536

VideoPreview_20261202_105703.mp4
duration=2063ms
size=1,840,052
```

AAR：

```text
com.videopreview:video-editor-sdk:1.0.0
```

已知限制：

```text
X6878 上使用 3840×2160 素材尝试导出时未生成完成文件；
1080p/720p 素材导出正常。
4K 导出需要进一步检查编码器/输出尺寸/码率策略。
```

---

## 10. 核心原则

```text
一个公开门面 VideoEditor
一个 EditorState
一个 StateFlow
一个统一 EditorCommand
命令同步调度
Engine 事件直接回写状态
导出编码异步但进度仍走 StateFlow
组件通过 Registry 动态插拔
Feature/RenderEffect 自己不污染核心 EditorState
```