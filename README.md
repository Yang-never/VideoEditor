# 视频预览 + 音画同步 + 缩略图 + 视频导出

> 分支：`videoexport`  
> 工程形态：单模块 app；加入 MediaMuxer 导出

在音画同步、缩略图 Seek 的基础上加入视频重新编码导出，支持静音导出。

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
    │       ├── VideoDecoder.kt
    │       ├── VideoExporter.kt
    │       ├── AudioPlayer.kt
    │       └── ThumbnailLoader.kt
    └── res
```

## 2. 业务流程图

```mermaid
flowchart LR
    A[选择视频] --> B[预览/音频同步]
    B --> C[缩略图 Seek]
    C --> D[导出配置]
    D --> E[视频解码 -> 编码]
    D --> F[音频解码 -> AAC]
    E --> G[MediaMuxer]
    F --> G
    G --> H[MediaStore MP4]
```

## 3. 核心模块

| 模块 | 职责 |
|---|---|
| PreviewActivity | 预览与导出按钮 |
| VideoDecoder | 预览解码与 Seek |
| VideoExporter | 解码/编码/Mux |
| ThumbnailTrackView | 时间轴范围选择 |

## 4. 输入输出

| 阶段 | 输入 | 输出 |
|---|---|---|
| 预览 | 视频 URI | 首帧/音画同步 |
| 导出 | 时间范围/静音 | MP4 |
| 发布 | 临时 MP4 | MediaStore URI |

## 5. 构建与运行

```powershell
cd E:\VideoPreview
.\gradlew.bat :app:assembleDebug --console=plain
```

## 6. 边界

导出固定源画幅；不含自由裁剪矩阵；不处理复杂时间轴多段。
