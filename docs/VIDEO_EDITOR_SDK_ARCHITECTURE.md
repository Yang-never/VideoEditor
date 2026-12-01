# 视频编辑 SDK 架构设计

> 分支：`video+clip`  
> 目标：把当前 Demo 重构为可发布 AAR/JAR 的视频编辑 SDK，组件化、MVI、可插拔。
>
> V2 已移除 `EditorStore` 与 `TrimController`，当前架构以
> [VIDEO_EDITOR_SDK_MVI_V2.md](VIDEO_EDITOR_SDK_MVI_V2.md) 为准；本文保留为演进记录。

---

## 1. 设计目标

```text
1. 导入、预览、缩略图、导出、区间裁剪各自成包
2. PreviewActivity 只做宿主：声明并调用 SDK，不持有播放/编码细节
3. MVI：State + Intent + Effect + Reducer
4. 数据模型收敛：Uri/时长/区间/播放/导出状态都进入 EditorState
5. 组件接口化：默认实现可替换，支持动态插拔
6. 后续可拆 Gradle library 模块并发布 Maven
```

---

## 2. 包结构

```text
com.videopreview.sdk
├── core/                 公共模型、状态、MVI、错误
│   ├── EditorState.kt
│   ├── EditorIntent.kt
│   ├── EditorEffect.kt
│   ├── EditorReducer.kt
│   ├── EditorStore.kt
│   ├── MediaSource.kt
│   ├── MediaMetadata.kt
│   ├── TimeRange.kt
│   └── ExportState.kt
│
├── importing/            视频导入
│   ├── MediaImporter.kt
│   ├── ImportRequest.kt
│   └── ImportedMedia.kt
│
├── preview/              预览、播放、音画同步
│   ├── PreviewEngine.kt
│   ├── PreviewEvent.kt
│   └── VideoPreviewView.kt
│
├── thumbnail/            缩略图数据能力（不包含 UI View）
│   ├── ThumbnailEngine.kt
│   ├── ThumbnailRequest.kt
│   └── ThumbnailFrame.kt
│
├── exporting/            视频/音频导出
│   ├── ExportEngine.kt
│   ├── ExportConfig.kt
│   ├── ExportRequest.kt
│   └── ExportEvent.kt
│
├── trim/                 区间裁剪
│   ├── TrimController.kt
│   └── TrimSelection.kt
│
├── plugin/               动态插拔
│   ├── EditorPlugin.kt
│   └── EditorPluginRegistry.kt
│
└── editor/               门面
    └── VideoEditor.kt
```

### UI 边界

```text
SDK 只保留视频预览 View：
    com.videopreview.sdk.preview.VideoPreviewView : SurfaceView

其他自定义 View 不进入 SDK：
    com.videopreview.ui.ThumbnailTrackView

缩略图 SDK 只提供 ThumbnailEngine / ThumbnailFrame 数据能力，
不提供轨道 View、游标 View、按钮等宿主 UI。
```

---

## 3. 依赖方向

```text
app (PreviewActivity)
        │
        ▼
   editor/VideoEditor
        │
        ├── core
        ├── importing
        ├── preview
        ├── thumbnail
        ├── exporting
        ├── trim
        └── plugin
```

规则：

```text
core 不依赖任何业务包
importing/preview/thumbnail/exporting/trim 只依赖 core
editor 负责组合，不反向依赖 app
app 只依赖 editor + core 的公开模型
```

---

## 4. MVI 数据流

```text
用户操作
   │
   ▼
EditorIntent
   │
   ▼
EditorStore.dispatch()
   │
   ├── EditorReducer.reduce(state, intent)
   │          │
   │          ├── 新 EditorState
   │          └── EditorEffect
   │
   ▼
StateFlow<EditorState> / SharedFlow<EditorEffect>
   │
   ├── PreviewActivity 渲染 UI
   └── VideoEditor 执行副作用（seek/export 等）
```

```mermaid
flowchart LR
    U[User] --> I[EditorIntent]
    I --> S[EditorStore]
    S --> R[EditorReducer]
    R --> ST[EditorState]
    R --> EF[EditorEffect]
    ST --> UI[PreviewActivity]
    EF --> E[VideoEditor / Engines]
```

---

## 5. 数据模型

### 5.1 EditorState

```kotlin
data class EditorState(
    val source: MediaSource? = null,
    val metadata: MediaMetadata? = null,
    val playback: PlaybackState = PlaybackState(),
    val trim: TimeRange = TimeRange.Full,
    val export: ExportState = ExportState.Idle,
    val error: String? = null,
)
```

### 5.2 PlaybackState

```kotlin
data class PlaybackState(
    val isPlaying: Boolean = false,
    val isMuted: Boolean = false,
    val positionUs: Long = 0L,
    val isEnded: Boolean = false,
)
```

### 5.3 TimeRange

```kotlin
data class TimeRange(
    val startUs: Long,
    val endUs: Long,
) {
    val durationUs: Long get() = (endUs - startUs).coerceAtLeast(0L)
    companion object { val Full = TimeRange(0L, Long.MAX_VALUE) }
}
```

### 5.4 ExportState

```kotlin
sealed interface ExportState {
    data object Idle : ExportState
    data object Preparing : ExportState
    data class Running(val percent: Int) : ExportState
    data class Success(val uri: Uri, val displayPath: String) : ExportState
    data class Failed(val message: String) : ExportState
}
```

### 5.5 数据简化原则

```text
不再散落：
videoUri / displayName / isPlaying / isMuted / isExporting
trimStartProgress / trimEndProgress / displayedProgress

统一为：
source / metadata / playback / trim / export
```

---

## 6. 组件接口

### 6.1 导入

```kotlin
interface MediaImporter {
    suspend fun load(source: MediaSource): ImportedMedia
}
```

Activity 仍负责 Photo Picker 的交互，SDK 负责加载元数据。

### 6.2 预览

```kotlin
interface PreviewEngine {
    val events: Flow<PreviewEvent>
    fun attach(source: MediaSource)
    fun play()
    fun pause()
    fun seekTo(positionUs: Long)
    fun scrubTo(positionUs: Long)
    fun setMuted(muted: Boolean)
    fun setLooping(enabled: Boolean)
    fun release()
}
```

### 6.3 缩略图

```kotlin
interface ThumbnailEngine {
    suspend fun load(request: ThumbnailRequest): List<ThumbnailFrame>
}
```

### 6.4 导出

```kotlin
interface ExportEngine {
    fun export(request: ExportRequest): Flow<ExportEvent>
    fun cancel()
}
```

### 6.5 区间裁剪

```kotlin
interface TrimController {
    fun setRange(range: TimeRange)
    fun range(): TimeRange
}
```

---

## 7. 动态插拔

```kotlin
interface EditorPlugin {
    val id: String
}

interface EditorPluginRegistry {
    fun register(plugin: EditorPlugin)
    fun unregister(id: String)
    fun <T : EditorPlugin> get(id: String, type: Class<T>): T?
}
```

默认插件：

```text
default-importer
default-preview
default-thumbnail
default-exporter
default-trim
```

后续可以替换：

```text
ExoPlayerPreviewPlugin
FFmpegExportPlugin
HardwareExportPlugin
SmartCropPlugin
```

不直接使用反射注册，避免 AAR 混淆和初始化顺序问题。

---

## 8. AAR/Maven 规划

```text
:app
  └── implementation("com.videopreview:video-editor-sdk:x.y.z")

:video-editor-sdk (library)
  ├── api(project(":sdk-core"))
  ├── implementation(project(":sdk-preview"))
  ├── implementation(project(":sdk-thumbnail"))
  ├── implementation(project(":sdk-exporter"))
  └── implementation(project(":sdk-trim"))
```

第一阶段可以先在单模块内按包隔离，后续移动目录到 library 模块即可，不改公开 API。

发布配置：

```kotlin
plugins {
    id("com.android.library")
    id("maven-publish")
}

publishing {
    publications {
        create<MavenPublication>("release") {
            afterEvaluate { from(components["release"]) }
            groupId = "com.videopreview"
            artifactId = "video-editor-sdk"
            version = "1.0.0"
        }
    }
}
```

---

## 9. 实施阶段

### 阶段 1：架构骨架

```text
新增 sdk 包、MVI、数据模型、组件接口
不改变现有播放/导出行为
构建通过
```

### 阶段 2：引擎迁移

```text
导入、预览、缩略图、导出、裁剪实现迁入 sdk 包
保持 PreviewActivity 可用
```

### 阶段 3：Activity MVI 化

```text
PreviewActivity 只 dispatch Intent
UI 从 EditorState 渲染
副作用从 EditorEffect 执行
```

### 阶段 4：AAR 模块化

```text
拆 library 模块
maven-publish
consumer proguard
公开 API 收敛
```

### 阶段 5：严格自检

```text
构建
视频导入
首帧
播放/暂停
音画同步
拖动
黄色裁剪选区
静音
静音导出
有声导出
最近任务恢复
```

---

## 10. 当前阶段状态

```text
分支：video+clip
阶段 1：已完成（SDK 包 / MVI / 模型 / 接口 / 架构文档）
阶段 2：已完成（引擎实现迁入 sdk 包）
阶段 3：已完成（PreviewActivity 只作为 VideoEditor 宿主）
阶段 4：已完成（video-editor-sdk AAR / maven-publish / consumer rules）
阶段 5：已完成（默认导入/缩略图/裁剪插件 + 全量构建与真机回归）
```

### 发布验证

```text
:app:assembleDebug                         BUILD SUCCESSFUL
:video-editor-sdk:assembleRelease          BUILD SUCCESSFUL
:video-editor-sdk:publishToMavenLocal      BUILD SUCCESSFUL
app 改用 mavenLocal AAR 依赖后构建          BUILD SUCCESSFUL
```

### 产物

```text
video-editor-sdk/build/outputs/aar/video-editor-sdk-release.aar
~/.m2/repository/com/videopreview/video-editor-sdk/1.0.0/
```