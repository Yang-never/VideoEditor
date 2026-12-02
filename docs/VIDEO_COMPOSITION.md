# 视频合成功能设计

> 分支：`video+composition`  
> 基于 `video+clip` 的最终同步命令式 MVI SDK。

---

## 1. 工程结构

```text
app/
├── MainActivity.kt              Photo Picker(max 2)
├── CompositionActivity.kt       双轨裁剪 + 合成导出
├── PreviewActivity.kt           原单视频预览，保留
├── ui/ThumbnailTrackView.kt     两条轨道复用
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
+------------------------------------------------+
| infoText                                       |
+------------------------------------------------+
|                                                |
|           VideoPreviewView                     |
|                                                |
+------------------------------------------------+
|  16dp                                          |
|  +------------------------------------------+  |
|  | Clip 1 thumbnail + yellow trim handles   |  |
|  +------------------------------------------+  |
|                     12dp                       |
|  +------------------------------------------+  |
|  | Clip 2 thumbnail + yellow trim handles   |  |
|  +------------------------------------------+  |
|  16dp                                          |
+------------------------------------------------+
| 播放 | 静音 | 合成导出 | 循环                    |
+------------------------------------------------+
```

轨道尺寸：

```text
左右外边距：16dp
两条轨道间距：12dp
轨道高度：64dp
黄色边框：2dp
```

两条轨道各自独立：

```text
自己的 durationUs
自己的缩略图
自己的 selectionStart / selectionEnd
```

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
        └── PreviewEngine.attach(clip0.source)
```

拖动轨道：

```text
ThumbnailTrackView
  → EditorCommand.ClipTrimChanged(clipId, range)
  → EditorState.composition.clips[i].trim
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
1. 每个选中区间先由 VideoExporter 重新编码成中间 MP4
2. CompositionExporter 按顺序复制编码样本
3. 第二个 Clip 的样本 PTS 加上前一段实际结束时间
4. 最终 MediaMuxer 输出一个 MP4
```

ASCII：

```text
Clip 1 [s1,e1]                Clip 2 [s2,e2]
      │                            │
      ▼                            ▼
VideoExporter                VideoExporter
      │ 中间 MP4                    │ 中间 MP4
      └──────────────┬─────────────┘
                     ▼
             CompositionExporter
                     │
                     ├── 视频样本 PTS 偏移
                     ├── 音频样本 PTS 偏移
                     └── MediaMuxer
                              │
                              ▼
                    VideoComposition_*.mp4
```

---

## 6. 合成导出限制

当前版本：

```text
最多 2 个 Clip
两段之间硬切
中间文件需要相同编码规格
视频宽高/编码 mime 必须一致
音频采样率必须一致
```

不满足时导出失败，不会静默生成错误文件。

后续可扩展：

```text
统一缩放到 OutputSpec
不同分辨率的 GL letterbox
无音频 Clip 补静音
转场
多段 Clip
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
Photo Picker 最多选择 2 个视频
两条缩略图轨道
16dp 左右边距 / 12dp 轨道间距
黄色边框左右拖动
两段独立裁剪
合成导出成功
```

合成结果：

```text
VideoComposition_20261202_172031.mp4
duration = 4745ms
size = 3,350,750
```

两段源视频：

```text
2154.mp4 1080×1920 3.447s
2153.mp4 1080×1920 3.447s
```

裁剪后两段合成输出约 4.7s，符合两段裁剪时长之和。

---

## 8. 核心原则

```text
SDK 不持有 Activity
UI 轨道留在 app
SDK 只提供 EditorClip / CompositionState / CompositionExportEngine
合成 PTS 由 SDK 处理
UI 只负责选择区间
```