# 视频合成功能设计

> 分支：`video+composition`  
> 基于 `video+clip` 的最终同步命令式 MVI SDK。

---

## 1. 工程结构

```text
app/
├── MainActivity.kt              Photo Picker(max 2)
├── CompositionActivity.kt       单行缩略图 + 横向滚动 + 合成导出
├── PreviewActivity.kt           原单视频预览，保留
├── ui/ThumbnailTrackView.kt     单行时间轴中的 Clip 段
└── res/layout/
    ├── activity_main.xml
    ├── activity_preview.xml
    └── activity_composition.xml

video-editor-sdk/
├── core/
│   ├── EditorState.kt
│   │   ├── EditorClip
│   │   ├── CompositionState
│   │   └── EditorState
│   ├── EditorCommand.kt
│   └── TimeRange / MediaSource / MediaMetadata
├── editor/VideoEditor.kt
├── exporting/
│   ├── VideoExporter.kt
│   ├── CompositionExportEngine.kt
│   ├── DefaultCompositionExportEngine.kt
│   └── CompositionExporter.kt
├── preview/
├── thumbnail/
├── importing/
├── capture/
└── render/
```

---

## 2. 数据模型

```kotlin
data class EditorClip(
    val id: String,
    val source: MediaSource,
    val metadata: MediaMetadata,
    val trim: TimeRange,
)

data class CompositionState(
    val clips: List<EditorClip>,
)

data class EditorState(
    val source: MediaSource?,
    val metadata: MediaMetadata?,
    val playback: PlaybackState,
    val trim: TimeRange,
    val composition: CompositionState,
    val activeClipId: String?,
    val export: ExportState,
    val error: String?,
)
```

`source/metadata/trim` 保留当前 active clip 的兼容字段；  
`composition.clips` 保存两条轨道。

---

## 3. UI

```text
+------------------------------------------------------+
| infoText                                             |
+------------------------------------------------------+
|                                                      |
|                VideoPreviewView                      |
|                                                      |
+------------------------------------------------------+
|  16dp                                                |
|  HorizontalScrollView                                |
|  +----------------+ 12dp +----------------+          |
|  | Clip 1 缩略图   |      | Clip 2 缩略图   |          |
|  | 可横向滚动       |      | 可横向滚动       |          |
|  +----------------+      +----------------+          |
|  16dp                                                |
+------------------------------------------------------+
| 播放 | 静音 | 合成导出 | 循环                          |
+------------------------------------------------------+
```

当前 UI 只保留：

```text
两个 Clip 的缩略图
一行横向时间轴
HorizontalScrollView 横向滚动
播放 / 静音 / 合成导出 / 循环
```

已移除：

```text
缩放条
黄色裁剪边框
左右裁剪把手
游标
Clip 选中切换
20% 叠加
```

缩略图使用固定横向比例：

```text
120dp / 秒
```

因此两个 3.4 秒 Clip 的总宽度会超过屏幕，需要横向滚动查看。

缩略图在进入 CompositionActivity 时各加载一次：

```text
loadThumbnailsOnce(clip0)
loadThumbnailsOnce(clip1)
```

之后不再因为布局变化重新加载。

---

## 4. 命令流转

```text
Photo Picker 选择两个 URI
        │
        ▼
CompositionActivity.loadClips()
        │ DefaultMediaImporter 读取元数据
        ▼
editor.loadComposition(clips)
        │
        ▼
EditorCommand.CompositionLoaded
        │
        ├── composition.clips
        ├── activeClipId = clip0
        ├── PreviewEngine.attach(clip0)
        └── 两个缩略图轨道
```

UI 不再发送：

```text
SelectClip
ClipTrimChanged
```

合成：

```text
editor.compose()
  → EditorCommand.ComposeClicked
  → EditorState.export = Preparing
  → CompositionExportEngine.export(...)
```

---

## 5. 合成导出

### 5.1 PTS 规则

```text
Clip 1:
    outputPts = sourcePts - clip1Start

Clip 2:
    outputPts = clip1End + (sourcePts - clip2Start)
```

不能直接拼接两个源视频的原始 PTS。

### 5.2 当前实现策略

```text
1. 只创建一个视频 Encoder 和一个 MediaMuxer
2. 只创建一个 AAC Encoder
3. 两个 Clip 顺序解码
4. 视频 PTS 使用累计输出偏移
5. 音频统一到 OutputSpec 的 sampleRate/channelCount
6. 不同视频尺寸由 GL 自动 letterbox
7. 两段之间硬切
```

ASCII：

```text
Clip 1 [s1,e1]                 Clip 2 [s2,e2]
      │                             │
      ▼                             ▼
Decoder 1                      Decoder 2
      │                             │
      ▼                             ▼
GL renderer + letterbox        GL renderer + letterbox
      └──────────────┬──────────────┘
                     ▼
            一个 Video Encoder
                     │
                     ▼
               MediaMuxer
                     ▲
              一个 AAC Encoder
                     ▲
        PCM decode → 重采样/补静音
```

视频 PTS：

```text
Clip 1:
    outputPts = sourcePts - clip1Start

Clip 2:
    outputPts = accumulatedEnd + (sourcePts - clip2Start)
```

音频 PTS：

```text
Clip 1:
    outputPts = sourcePcmPts - clip1Start

Clip 2:
    outputPts = clip1Duration + (sourcePcmPts - clip2Start)
```

---

## 6. 合成导出限制

当前版本：

```text
最多 2 个 Clip
两段之间硬切，无转场
第一段显示尺寸作为 OutputSpec 宽高
第二段不同宽高使用 GL letterbox
音频统一重采样到第一段 sampleRate/channelCount
缺失音频的 Clip 补静音
```

不做：

```text
转场
BGM
多轨叠加
滤镜/遮罩
```

---

## 7. 验证

设备：

```text
Infinix X6878
Android 17
16306705AR106878
```

已验证：

```text
Photo Picker 选择两个视频
两个 Clip 缩略图在同一行
固定横向比例
HorizontalScrollView 横向滚动
无黄色边框 / 无缩放条 / 无游标
合成导出成功
```

最新合成结果：

```text
VideoComposition_20261203_154710.mp4
duration = 6968ms
size = 5,729,753
```

两段源视频：

```text
2154.mp4 1080×1920 3.447s
2153.mp4 1080×1920 3.447s
```

完整两段合成输出约 6.9 秒。

---

## 8. 核心原则

```text
SDK 不持有 Activity
UI 轨道留在 app
SDK 只提供 EditorClip / CompositionState / CompositionExportEngine
合成 PTS 由 SDK 处理
UI 只负责选择两段视频
```