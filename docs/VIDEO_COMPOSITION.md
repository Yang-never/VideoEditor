# 视频合成功能设计

> 分支：`video+composition`  
> 基于 `video+clip` 的最终同步命令式 MVI SDK。

---

## 1. 工程结构

```text
app/
├── MainActivity.kt              Photo Picker(max 2)
├── CompositionActivity.kt       单行时间轴 + 缩放裁剪 + 合成导出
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
| 缩放 [------o----------------------------] 折叠/3.4x |
|  16dp                                                |
|  +----------------+ 12dp +----------------+          |
|  | Clip 1 缩略图   |      | Clip 2 缩略图   |          |
|  | 选中才有黄框     |      | 选中才有黄框     |          |
|  +----------------+      +----------------+          |
|  16dp                                                |
+------------------------------------------------------+
| 播放 | 静音 | 合成导出 | 循环                          |
+------------------------------------------------------+
```

两条 Clip 现在统一在**一行横向时间轴**中：

```text
HorizontalScrollView
└── LinearLayout(horizontal)
    ├── ThumbnailTrackView(clip_0)
    ├── Space(12dp)
    └── ThumbnailTrackView(clip_1)
```

缩放：

```text
缩放条 0%   → 折叠
             两个 Clip 的水平位置错开 20%
             即 Clip 2 覆盖 Clip 1 的 20% 区域

缩放条 100% → 完全展开到 4x
             两个 Clip 不叠加
             中间保留 12dp 间距
             超出屏幕时横向滚动
```

缩略图加载时机：

```text
进入 CompositionActivity
  → 两个 Clip 的缩略图各加载一次
  → 缩放条只改变 width / translationX
  → 不再调用 ThumbnailEngine.load()
```

选中层级：

```text
active Clip 的 translationZ = 1
其他 Clip translationZ = 0
→ 叠加时选中 Clip 的黄色把手不会被另一个 Clip 盖住
```

游标与裁剪：

```text
点击轨道
  → activeClipId
  → PreviewEngine.seekTo(cursorUs)

拖动黄色边框收紧
  → 游标 clamp 到 [selectionStart, selectionEnd]
  → PreviewEngine.seekTo(clampedCursorUs)
```

轨道尺寸：

```text
左右外边距：16dp
两个 Clip 段间距：12dp
轨道高度：64dp
黄色边框：2dp
```

只有 activeClip 显示：

```text
黄色边框
左右裁剪把手
游标
```

未选中的 Clip 只显示缩略图，不绘制黄色边框。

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
Photo Picker 最多选择 2 个视频
两个 Clip 统一为一行横向时间轴
16dp 左右边距 / 12dp Clip 段间距
缩放条折叠/展开到 3.4x
横向滚动
只有 active Clip 显示黄色边框
选中 Clip 后左右裁剪
合成导出成功
```

合成结果：

```text
VideoComposition_20261203_095736.mp4
duration = 3471ms
size = 2,552,437
```

历史结果（双轨版本）：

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

---

## 8. 核心原则

```text
SDK 不持有 Activity
UI 轨道留在 app
SDK 只提供 EditorClip / CompositionState / CompositionExportEngine
合成 PTS 由 SDK 处理
UI 只负责选择区间
```