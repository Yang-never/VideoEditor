# VideoEditor SDK 化单视频编辑（clip）

> 分支：`video+clip`  
> 工程形态：app + video-editor-sdk；命令驱动 MVI

把预览、时间轴裁剪、静音、导出收拢为同步命令驱动的 VideoEditor SDK，App 只发命令、收状态。

## 1. 工程结构

```text
VideoPreview
├── app
│   ├── MainActivity.kt
│   ├── PreviewActivity.kt
│   └── ui/ThumbnailTrackView.kt
└── video-editor-sdk/src/main/java/com/videopreview/sdk
    ├── core    # EditorState / EditorCommand / TimeRange
    ├── editor  # VideoEditor
    ├── importing
    ├── preview
    └── exporting
```

## 2. 业务流程图

```mermaid
flowchart LR
    A[Activity 命令] --> B[VideoEditor]
    B --> C[EditorState]
    C --> A
    B --> D[PreviewEngine]
    B --> E[ExportEngine]
    D --> F[SurfaceView]
    E --> G[MP4/MediaStore]
```

## 3. 核心模块

| 模块 | 职责 |
|---|---|
| VideoEditor | 同步命令门面 |
| EditorState | MVI 状态快照 |
| PreviewEngine | 预览解码/渲染 |
| ExportEngine | 时间轴裁剪导出 |

## 4. 输入输出

| 阶段 | 输入 | 输出 |
|---|---|---|
| 导入 | 视频 URI | MediaSource |
| 编辑 | 播放/Seek/Trim 命令 | EditorState |
| 导出 | TimeRange | MP4/URI |

## 5. 构建与运行

```powershell
cd E:\VideoPreview
.\gradlew.bat :app:assembleDebug :video-editor-sdk:testDebugUnitTest --console=plain
```

## 6. 边界

单视频；不含自由裁剪框、图片合成、旋转镜像。
