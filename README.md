# VideoEditor 自由裁剪 + 水平旋转 + 镜像翻转导出

> 分支：`video+crop+rotation`  
> 工程形态：app + video-editor-crop + video-editor-sdk

裁剪框 View 留在接入工程；独立裁剪 SDK 只做矩阵；预览负责 GPU 纹理旋转与镜像透视；导出始终以裁剪框内容和源像素分辨率为准，保证无黑边、不拉伸。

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
    C --> D[CropTransformSdk]
    D --> E[selection / 裁剪矩阵]
    B --> F[水平旋转]
    F --> G[D：rotation + displayScale]
    G --> E
    B --> H[镜像翻转]
    H --> I[预览后置透视]
    H --> J[导出 x 翻转]
    E --> K[setExportTransform / Aspect / Size]
    J --> K
    K --> L[视频转码]
    L --> M[Mux/MediaStore]
```

## 3. 核心模块

| 模块 | 职责 |
|---|---|
| TransformCropView | 裁剪框、手势、遮罩、裁剪提交、旋转/镜像矩阵 |
| CropTransformSdk | crop -> content 的纯矩阵计算 |
| VideoEditor | 命令/状态/导出门面 |
| PreviewPipeline / TextureRenderer | GPU 纹理旋转、镜像后置变换 |
| VideoExporter | 解码、裁剪渲染、编码、Mux |

## 4. 输入输出

| 阶段 | 输入 | 输出 |
|---|---|---|
| 预览 | 视频 URI | 完整画面、预览矩阵 |
| 裁剪 | 触摸/cropRect/content bounds | 预览矩阵、导出矩阵、cropAspect |
| 旋转 | 旋转按钮 | rotation/scale、裁剪框显示矩阵 |
| 镜像 | 镜像按钮 | 后置透视矩阵、导出 x 翻转 |
| 导出 | 矩阵/cropAspect/尺寸/TimeRange | MP4 |
| 发布 | 临时 MP4 | MediaStore URI |

## 5. 构建与运行

```powershell
cd E:\VideoPreview
.\gradlew.bat :app:assembleDebug :video-editor-crop:testDebugUnitTest --console=plain
```

## 6. 边界

90° 整数倍旋转；镜像为屏幕水平镜像；裁剪框不能超出内容 bounds；镜像后裁剪提交和导出使用 `selection = D^-1 * M * D * cropRect`；导出尺寸按裁剪框覆盖的源像素计算。
