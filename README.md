# VideoEditor SDK 化多段视频硬切合成

> 分支：`video+composition`  
> 工程形态：app + video-editor-sdk；双视频合成导出

支持两段视频导入、横向缩略图浏览、两段完整视频硬切合成，一个视频编码器 + 一个 AAC 编码器 + 一个 MediaMuxer 输出。

## 1. 工程结构

```text
VideoPreview
├── app
│   ├── CompositionActivity.kt
│   ├── PreviewActivity.kt
│   └── ui/ThumbnailTrackView.kt
└── video-editor-sdk/src/main/java/com/videopreview/sdk
    ├── core
    ├── editor/VideoEditor.kt
    ├── importing
    ├── preview
    └── exporting
        ├── CompositionExporter.kt
        └── DefaultCompositionExportEngine.kt
```

## 2. 业务流程图

```mermaid
flowchart LR
    A[选择两段视频] --> B[导入/缩略图]
    B --> C[硬切时间轴]
    C --> D[视频解码 1/2]
    D --> E[GL 统一画幅]
    E --> F[H.264 编码]
    C --> G[AAC 编码]
    F --> H[MediaMuxer]
    G --> H
    H --> I[MediaStore]
```

## 3. 核心模块

| 模块 | 职责 |
|---|---|
| CompositionActivity | 双视频选择与缩略图 |
| CompositionExporter | 两段硬切转码 |
| VideoEditor | 编辑门面 |
| MediaMuxer | 单文件封装 |

## 4. 输入输出

| 阶段 | 输入 | 输出 |
|---|---|---|
| 导入 | 两段视频 URI | 两个 MediaSource |
| 合成 | 两段完整视频 | 统一画幅帧 |
| 封装 | 视频/音频样本 | MP4 |
| 发布 | 临时 MP4 | MediaStore URI |

## 5. 构建与运行

```powershell
cd E:\VideoPreview
.\gradlew.bat :app:assembleDebug :video-editor-sdk:testDebugUnitTest --console=plain
```

## 6. 边界

两段完整视频硬切；不做转场、自由裁剪、复杂多轨。
