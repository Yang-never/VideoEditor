# 视频编辑 SDK MVI V2 架构

> 分支：`video+clip`  
> 目标：缩短 MVI 链路，消除 `EditorStore` 等冗余转发层，保留组件化与动态扩展能力。
>
> 最终版已进一步移除 `EditorIntent`/`EditorEffect`/`reduce`/命令队列，
> 以及 `EditorPlugin`/`EditorFeature`/`EditorHost`/`EditorPluginRegistry`，
> 以 [VIDEO_EDITOR_SDK_FINAL.md](VIDEO_EDITOR_SDK_FINAL.md) 为准；本文保留为 V2 演进记录。

---

## 1. 旧链路的问题

旧结构：

```text
Activity
  → VideoEditor.dispatch
  → EditorStore.dispatch
  → EditorState.reduce
  → EditorStore StateFlow / SharedFlow
  → VideoEditor 收集 Effect
  → PreviewEngine / ExportEngine
  → VideoEditor 收集 Engine Event
  → EditorStore.dispatch
  → StateFlow
  → Activity
```

问题：

```text
1. VideoEditor 和 EditorStore 职责重叠
2. State 要经过 Store 再回到 VideoEditor
3. Effect 再经过 Store 回到 VideoEditor
4. 两个协程 scope、两套 Flow 收集器
5. 中间类多，调试链路长
6. TrimController 只保存 TimeRange，与 EditorState.trim 重复
```

---

## 2. 新链路

```text
Activity
  → VideoEditor.dispatch(Intent)
  → EditorState.reduce(Intent)
  → MutableStateFlow.value
       ├── StateFlow → Activity.renderState()
       └── CommandQueue → PreviewEngine / ExportEngine

PreviewEngine / ExportEngine
  → Engine Event
  → VideoEditor.dispatch(Intent)
  → EditorState
  → StateFlow
  → Activity
```

只保留一个中心：

```text
VideoEditor = MVI Runtime + 组件编排 + 命令执行
EditorState.reduce = 纯状态迁移
EditorState = 唯一核心状态
```

删除：

```text
EditorStore
TrimController
DefaultTrimController
```

`TimeRange` 只存在于 `EditorState.trim`，不再有第二个裁剪状态。

### 链路对比

```text
旧：Activity → VideoEditor → EditorStore → VideoEditor → Engine
新：Activity → VideoEditor → Engine

旧：Engine → VideoEditor → EditorStore → StateFlow → Activity
新：Engine → VideoEditor → StateFlow → Activity
```

---

## 3. 核心类

```text
com.videopreview.sdk
├── core
│   ├── EditorState
│   ├── EditorIntent
│   └── EditorEffect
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
├── importing
├── preview
├── thumbnail
├── exporting
├── capture
├── render
└── trim（只保留 TimeRange 模型，无控制器）
```

| 类 | 职责 |
|---|---|
| `EditorState` | 核心 UI/编辑状态唯一源 |
| `EditorIntent` | 宿主、Feature、引擎的输入 |
| `EditorEffect` | Reducer 产生的一次性命令 |
| `EditorState.reduce` | 纯状态迁移，不依赖 Android |
| `VideoEditor` | 唯一 MVI 门面：状态、调度、组件编排 |
| `PreviewEngine` | 预览端口 |
| `ExportEngine` | 导出端口 |
| `ThumbnailEngine` | 缩略图数据端口 |
| `CaptureEngine` | 截屏扩展端口 |
| `EditorPluginRegistry` | 类型/能力查找与动态注册 |
| `EditorFeature` | 非核心功能扩展点 |
| `EditorHost` | 给 Feature 的受控门面 |

---

## 4. VideoEditor 内部

```text
VideoEditor
├── MutableStateFlow<EditorState> state
├── MutableSharedFlow<String> messages
├── Channel<EditorEffect> commandQueue
├── CoroutineScope(Main.immediate)
├── PreviewEngine
├── ExportEngine
├── ThumbnailEngine
└── EditorPluginRegistry
```

### dispatch

```kotlin
@Synchronized
override fun dispatch(intent: EditorIntent) {
    if (intent is EditorIntent.Feature) {
        val feature = plugins.find(
            EditorFeature::class.java,
            intent.featureId,
        )
        if (feature?.handle(intent) == true) return
    }

    val effects = mutableListOf<EditorEffect>()
    val nextState = state.value.reduce(intent) { effects.add(it) }
    state.value = nextState

    effects.forEach {
        commandQueue.trySend(it)
    }
}
```

特点：

```text
State 同步更新
Effects 异步串行执行
reduce 不接触 Android
```

### 命令调度

```kotlin
scope.launch {
    for (effect in commandQueue) {
        executeEffect(effect)
    }
}
```

```text
Play / Pause / Seek / Mute / Loop
    → PreviewEngine

StartExport
    → 启动独立 exportJob
    → 不阻塞后续命令

ShowMessage
    → messages.emit
```

导出采用独立 Job：

```kotlin
exportJob = scope.launch {
    engine.export(request).collect { ... }
}
```

这样导出期间不会堵住 `commandQueue`。

---

## 5. Flow 契约

| Flow | 类型 | 特点 | 消费方 |
|---|---|---|---|
| `state` | `StateFlow` | 热流、保留最新、合并 | Activity、Feature |
| `messages` | `SharedFlow` | 热流、一次性提示 | Activity |
| `PreviewEngine.events` | `Flow` | 引擎事件 | VideoEditor |
| `ExportEngine.export()` | `Flow` | 冷流、IO 编码 | VideoEditor |
| `commandQueue` | `Channel` | 内部命令串行 | VideoEditor |

`StateFlow` 只承载 UI 需要的数据：

```text
source / metadata
playback
trim
export
error
```

Feature 的滤镜参数、遮罩路径、变换矩阵、图片编辑草稿等不应塞进核心 `EditorState`；由 Feature 自己持有状态并通过 `EditorHost` 回写核心状态。

---

## 6. 组件动态插拔

### 6.1 类型查找

```kotlin
plugins.find(PreviewEngine::class.java)
plugins.find(ExportEngine::class.java, "custom-export")
plugins.all(ThumbnailEngine::class.java)
```

### 6.2 能力查找

```kotlin
plugins.byCapability(EditorCapability.FILTER)
plugins.byCapability(EditorCapability.CAPTURE)
```

能力枚举：

```text
IMPORT
PREVIEW
THUMBNAIL
EXPORT
TRIM
IMAGE
LIVE_PHOTO
FILTER
ADJUSTMENT
TRANSFORM
MASK
CAPTURE
```

### 6.3 默认组件覆盖

```kotlin
val editor = VideoEditor(
    previewEngine = DefaultPreviewEngine(...),
    exportEngine = DefaultExportEngine(...),
    thumbnailEngine = DefaultThumbnailEngine(...),
)
```

后注册同 id 插件会覆盖前者：

```kotlin
editor.register(CustomExportEngine())
```

运行时替换 PreviewEngine 时，`VideoEditor` 会：

```text
1. 取消旧 PreviewEngine 的事件收集
2. 注册新引擎
3. 订阅新引擎 events
4. 如果已经 attach source，自动把当前 source 交给新引擎
```

因此组件是“注册表 + 当前绑定”的结构，但公开链路仍然只有一个
`VideoEditor`，没有额外的 Store 转发层。

---

## 7. Feature 扩展协议

```kotlin
interface EditorFeature : EditorPlugin {
    val state: StateFlow<out EditorFeatureState>?
        get() = null

    fun attach(host: EditorHost) = Unit
    fun detach() = Unit
    fun handle(intent: EditorIntent.Feature): Boolean = false
}
```

`EditorFeatureState` 是标记接口，具体状态类型由 Feature 定义；
Feature 的 UI 可以直接收集自己的 `state`，不污染核心 `EditorState`。

```kotlin
interface EditorHost {
    val state: StateFlow<EditorState>
    val plugins: EditorPluginRegistry
    fun dispatch(intent: EditorIntent)
    fun postMessage(message: String)
}
```

输入：

```kotlin
data class Feature(
    val featureId: String,
    val payload: Any,
) : EditorIntent
```

使用：

```kotlin
editor.dispatch(
    EditorIntent.Feature(
        featureId = "filter",
        payload = FilterCommand.Set("warm"),
    )
)
```

VideoEditor 先路由给对应 Feature：

```text
FeatureIntent
    → 找到 EditorFeature
    → handle
    → true：消费
    → false：交给核心 reduce / 忽略
```

Feature 可以：

```text
1. 自己持有滤镜/遮罩/变换状态
2. 自己收集 UI 输入
3. 通过 host.dispatch(核心 Intent) 播放/裁剪/导出
4. 通过 host.postMessage() 提示宿主
```

Feature 不可以：

```text
1. 直接持有 Activity
2. 直接持有 MediaCodec/MediaMuxer
3. 绕过 host 修改 EditorState
```

---

## 8. 未来功能接入方式

### 图片 / LivePhoto

```kotlin
enum class MediaKind {
    VIDEO,
    IMAGE,
    LIVE_PHOTO,
}

data class MediaSource(
    val uri: Uri,
    val displayName: String,
    val kind: MediaKind,
)
```

```text
MediaImporter
    → 产出 MediaSource + MediaMetadata
    → MediaSource.kind 区分 VIDEO/IMAGE/LIVE_PHOTO
Photo/LivePhoto Feature
    → 自己管理图片帧和动态部分
    → 通过 host.dispatch 驱动预览/导出
```

### 滤镜 / 调节

```text
FilterFeature / AdjustmentFeature
    → EditorFeature
    → 接收 FeatureIntent
    → 修改自己的参数
    → 实现 RenderEffect
    → 同一实例交给 PreviewEngine 和 ExportEngine
```

SDK 已提供渲染参数契约：

```kotlin
interface RenderEffect : EditorPlugin {
    val order: Int
    fun apply(frame: RenderFrame): RenderFrame
    fun release()
}
```

```kotlin
data class RenderFrame(
    val textureId: Int,
    val width: Int,
    val height: Int,
    val ptsUs: Long,
)
```

`PreviewEngine.setRenderEffects()` 与
`ExportEngine.setRenderEffects()` 默认空实现；
自定义引擎可以消费同一组效果，保证预览和导出一致。

### 缩放 / 变换 / 遮罩

```text
TransformFeature
MaskFeature
    → 自己维护矩阵/路径/关键帧
    → PreviewEngine / ExportEngine 共享 TransformSpec
```

### 截屏

```kotlin
interface CaptureEngine : EditorPlugin {
    suspend fun capture(request: CaptureRequest): CaptureResult
    fun cancel()
}
```

实现可选：

```text
GLES 读回
MediaMetadataRetriever
ImageReader
```

### 视频裁剪

核心只保留：

```text
EditorState.trim: TimeRange
```

不需要 `TrimController` 第二份状态。

如未来需要吸附、关键帧、多段裁剪，通过 `EditorFeature` 或新的 `TrimPolicy` 扩展，不修改核心状态结构。

---

## 9. 数据模型原则

```text
核心状态：所有宿主/UI 都需要的稳定字段
Feature 状态：Feature 自己持有
引擎配置：ExportConfig / PreviewConfig 等参数对象
```

禁止：

```text
EditorState 里放滤镜参数
EditorState 里放遮罩路径
EditorState 里放图片编辑草稿
Activity 里保存播放/导出状态
Engine 直接修改 EditorState
```

推荐：

```text
EditorState.trim = TimeRange
EditorState.playback = PlaybackState
EditorState.export = ExportState

FeatureState 由 Feature 自己发布
Feature 通过 EditorHost.dispatch 回写核心
```

---

## 10. 当前验证状态

```text
:app:assembleDebug               BUILD SUCCESSFUL
:video-editor-sdk:assembleRelease BUILD SUCCESSFUL
:video-editor-sdk:testDebugUnitTest BUILD SUCCESSFUL
:video-editor-sdk:publishToMavenLocal BUILD SUCCESSFUL
app 改用 mavenLocal AAR 依赖后构建 BUILD SUCCESSFUL
```

AAR：

```text
video-editor-sdk/build/outputs/aar/video-editor-sdk-release.aar
```

真机验证（Infinix X6878 / Android 17）：

```text
预览首帧正常
缩略图加载正常
黄色裁剪选区正常
播放/暂停正常
静音/取消静音正常
最近任务恢复后画面/缩略图正常
无 AndroidRuntime 崩溃
```

区间导出：

```text
静音导出  duration=1195ms  size=1,313,776
有声导出  duration=1218ms  size=1,333,755
```

AAR 运行时验证：

```text
app 临时改为 mavenLocal AAR 依赖
→ 安装成功
→ 预览/导出正常
→ 全时长导出 duration=2029ms
→ 构建配置恢复为 project(":video-editor-sdk")
```

---

## 11. 后续可选演进

```text
1. 增加 RenderEffect / TransformSpec / MaskSpec 共享渲染参数
2. 增加 MediaKind 与 LivePhoto 时间片模型
3. 增加 CaptureEngine 默认实现
4. 把 Feature 状态改成强类型 FeatureStateRegistry
5. 如果 VideoEditor 继续变大，再拆出内部 EditorRuntime，
   但不再拆成 Store + VideoEditor 两层公开转发
```

核心原则：

```text
一个公开门面
一个核心 StateFlow
一个纯 reduce
一个命令队列
组件通过接口和注册表插拔
Feature 状态不污染核心 State
```