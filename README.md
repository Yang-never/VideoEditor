# 视频预览（MediaExtractor + MediaCodec + SurfaceView）

> 分支：`video+preview`  
> 工程形态：单模块 app；EDL/GLES 预览链路

只做视频预览：选择视频、硬解优先、原始比例完整居中、播放/暂停、循环。不含音频与导出。

## 1. 工程结构

```text
VideoPreview
├── settings.gradle.kts          # 单模块 :app
├── build.gradle.kts
└── app
    ├── build.gradle.kts
    └── src/main
        ├── AndroidManifest.xml
        ├── java/com/transsion/videopreview
        │   ├── MainActivity.kt
        │   ├── PreviewActivity.kt
        │   ├── PreviewPipeline.kt
        │   ├── gl/EglCore.kt
        │   ├── gl/TextureRenderer.kt
        │   └── media/VideoDecoder.kt
        └── res/layout + values
```

## 2. 业务流程图

```mermaid
flowchart LR
    A[Photo Picker] --> B[MediaExtractor]
    B --> C[MediaCodec 解码]
    C --> D[SurfaceTexture]
    D --> E[EGL/GLES Renderer]
    E --> F[SurfaceView]
    F --> G[播放/暂停/循环]
```

## 3. 核心模块

| 模块 | 职责 |
|---|---|
| MainActivity | Photo Picker 选择视频 |
| PreviewActivity | 预览页 UI 与生命周期 |
| PreviewPipeline | Surface/EGL/解码线程编排 |
| VideoDecoder | MediaExtractor + MediaCodec 解码 |
| TextureRenderer | OES 纹理、居中 viewport、rotation |

## 4. 输入输出

| 阶段 | 输入 | 输出 |
|---|---|---|
| 选择视频 | 系统 Photo Picker | content URI |
| 解码 | 视频 URI | 解码帧 |
| 渲染 | SurfaceTexture | SurfaceView 画面 |
| 控制 | 播放/暂停/循环 | 播放状态 |

## 5. 构建与运行

```powershell
cd E:\VideoPreview
.\gradlew.bat :app:assembleDebug --console=plain
```

## 6. 边界

无音频、无导出、无进度条手势 Seek；4K 软解可能低于实时。
