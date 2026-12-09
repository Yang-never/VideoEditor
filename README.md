# VideoEditor 自由裁剪 + 自适应画幅导出

> 分支：`video+crop`  
> 工程形态：app + video-editor-crop + video-editor-sdk

裁剪框 View 留在接入工程；独立裁剪 SDK 只做矩阵；导出画幅跟随 cropAspect，保证无黑边、不拉伸。

## 1. 工程结构

```text
VideoPreview
├── app/src/main/java/com/videopreview
│   ├── PreviewActivity.kt
│   ├── ui/TransformCropView.kt
│   └── ui/ThumbnailTrackView.kt
├── video-editor-crop/src/main/java/com/videopreview/crop
│   ├── CropTransformSdk.kt
│   └── test/CropTransformSdkTest.kt
└── video-editor-sdk/src/main/java/com/videopreview/sdk
    ├── core
    ├── editor/VideoEditor.kt
    ├── importing
    ├── preview
    └── exporting/VideoExporter.kt
```

## 2. 业务流程图

```mermaid
flowchart LR
    A[选择视频] --> B[预览]
    B --> C[裁剪框拖动]
    C --> D[CropTransformSdk 3x3]
    D --> E[接入工程转 4x4 NDC]
    E --> F[setExportTransform]
    C --> G[cropAspect]
    G --> H[setExportAspect]
    F --> I[视频转码]
    H --> I
    I --> J[Mux/MediaStore]
```

## 3. 核心模块

| 模块 | 职责 |
|---|---|
| TransformCropView | 裁剪框、手势、边界、两套矩阵 |
| CropTransformSdk | crop -> content 的纯矩阵计算 |
| VideoEditor | 命令/状态/导出门面 |
| VideoExporter | 解码、裁剪渲染、编码、Mux |

## 4. 输入输出

| 阶段 | 输入 | 输出 |
|---|---|---|
| 预览 | 视频 URI | 完整画面 |
| 裁剪 | 触摸/cropRect/content bounds | 预览矩阵、导出矩阵、cropAspect |
| 导出 | 矩阵/cropAspect/TimeRange | MP4 |
| 发布 | 临时 MP4 | MediaStore URI |

## 5. 构建与运行

```powershell
cd E:\VideoPreview
.\gradlew.bat :app:assembleDebug :video-editor-crop:testDebugUnitTest --console=plain
```

## 6. 边界

旋转/镜像置灰；单视频；裁剪框不能超出内容 bounds。
