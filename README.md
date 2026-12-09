# 视频预览 + 音频同步（AudioTrack 主时钟）

> 分支：`video+audio+preview`  
> 工程形态：单模块 app；视频解码 + 音频解码 + AudioTrack

在视频预览基础上加入音频轨、AudioTrack 流式播放，以音频播放头作为主时钟做音画同步。不含导出。

## 1. 工程结构

```text
VideoPreview
├── settings.gradle.kts
├── build.gradle.kts
└── app/src/main
    ├── java/com/transsion/videopreview
    │   ├── MainActivity.kt
    │   ├── PreviewActivity.kt
    │   ├── PreviewPipeline.kt
    │   ├── gl/EglCore.kt
    │   ├── gl/TextureRenderer.kt
    │   └── media
    │       ├── AudioInfo.kt
    │       ├── AudioPlayer.kt
    │       ├── PlaybackClock.kt
    │       ├── VideoDecoder.kt
    │       └── VideoInfo.kt
    └── res
```

## 2. 业务流程图

```mermaid
flowchart LR
    A[Photo Picker] --> B[MediaExtractor]
    B --> C[视频解码]
    B --> D[音频解码]
    C --> E[SurfaceTexture -> Renderer]
    D --> F[AudioTrack]
    F --> G[音频主时钟]
    G --> E
    E --> H[SurfaceView]
```

## 3. 核心模块

| 模块 | 职责 |
|---|---|
| PreviewPipeline | 视频/音频/GL 生命周期编排 |
| VideoDecoder | 解码并按音频时钟释放帧 |
| AudioPlayer | AudioTrack 播放与播放头 |
| PlaybackClock | 音画同步时钟 |

## 4. 输入输出

| 阶段 | 输入 | 输出 |
|---|---|---|
| 导入 | 视频 URI | 视频/音频轨 |
| 视频解码 | 视频轨 | 解码帧 |
| 音频解码 | 音频轨 | PCM |
| 同步渲染 | PCM 播放头 + 视频 PTS | 同步画面 |

## 5. 构建与运行

```powershell
cd E:\VideoPreview
.\gradlew.bat :app:assembleDebug --console=plain
```

## 6. 边界

无导出；无音频焦点/ducking；无精确音频时钟漂移校正。
