# 视频预览 + 音画同步 + 缩略图时间轴

> 分支：`videoThumbnail`  
> 工程形态：单模块 app；音频同步 + 缩略图轨道

在音画同步预览上增加缩略图时间轴、点击吸附和拖动 Seek；仍不做导出。

## 1. 工程结构

```text
VideoPreview
├── settings.gradle.kts
├── build.gradle.kts
└── app/src/main
    ├── java/com/videopreview
    │   ├── MainActivity.kt
    │   ├── PreviewActivity.kt
    │   ├── PreviewPipeline.kt
    │   ├── gl/EglCore.kt
    │   ├── gl/TextureRenderer.kt
    │   ├── ui/ThumbnailTrackView.kt
    │   └── media
    │       ├── AudioPlayer.kt
    │       ├── PlaybackClock.kt
    │       ├── ThumbnailLoader.kt
    │       ├── ThumbnailTimelineCalculator.kt
    │       ├── VideoDecoder.kt
    │       └── VideoInfo.kt
    └── res
```

## 2. 业务流程图

```mermaid
flowchart LR
    A[Photo Picker] --> B[导入视频]
    B --> C[视频解码 -> SurfaceView]
    B --> D[音频解码 -> AudioTrack]
    B --> E[ThumbnailLoader]
    E --> F[缩略图轨道]
    F --> G[点击/拖动 Seek]
    G --> C
```

## 3. 核心模块

| 模块 | 职责 |
|---|---|
| ThumbnailLoader | 后台抽取缩略图 |
| ThumbnailTimelineCalculator | 计算轨道张数与时间点 |
| ThumbnailTrackView | 缩略图轨道、游标、拖动 |
| VideoDecoder | Seek 与精确预览 |

## 4. 输入输出

| 阶段 | 输入 | 输出 |
|---|---|---|
| 导入 | 视频 URI | 元数据 |
| 抽帧 | 视频时长/轨道尺寸 | 缩略图列表 |
| 拖动 | 游标位置 | Seek 时间 |
| 播放 | Seek 时间 | 对应帧与音频 |

## 5. 构建与运行

```powershell
cd E:\VideoPreview
.\gradlew.bat :app:assembleDebug --console=plain
```

## 6. 边界

缩略图最多 20 张；GOP 很长时 Seek 首帧稍慢；无导出。
