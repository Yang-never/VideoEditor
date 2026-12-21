# VideoEditor SDK：HDR + 视频调节

> 分支：`video+adjust`（从 `video+hdr` 拉出）  
> 工程形态：app + video-editor-sdk；命令驱动 MVI；纯应用层 OpenGL ES，无 native SO

在 `video+hdr` 的 HLG 导入/预览/导出基础上，增加可叠加的视频调节：
对比度、亮度、曝光、高光、阴影、黑点、饱和度、色温、色调、锐化、清晰、噪点消除、暗角、智能调节。

## 1. 范围

| 做 | 不做 |
|---|---|
| 13 项手动调节 + 智能调节 | 画幅裁剪 / 旋转 / 滤镜 |
| 效果动态叠加、单项独立 | HDR10 静态元数据 |
| 重置全部调节 | Dolby Vision |
| 调节后仍保留 HLG 10bit | 4K HLG |

## 2. 工程结构

```text
app/
├── MainActivity.kt
└── PreviewActivity.kt       # 预览 + 调节面板 + 导出
video-editor-sdk/
├── core/                    # EditorState / EditorCommand / AdjustState / HdrInfo
├── adjust/                  # AdjustEffect / AdjustChain / SmartAdjustAnalyzer
├── editor/VideoEditor.kt    # MVI 门面
├── preview/                 # EglCore / TextureRenderer / PreviewPipeline
├── exporting/               # HdrCodecSupport / VideoExporter
└── hdr/                     # HLG 色彩数学参考实现
```

## 3. 调节链路

```text
EditorCommand.AdjustmentsChanged
  → VideoEditor 更新 EditorState.adjust
  → PreviewEngine.setAdjustState / ExportConfig.adjust
  → AdjustChain 按 order 聚合激活效果
  → TextureRenderer 上传 uniform
  → GLSL：HLG 逆 OETF → 细节 → 色调/颜色 → 暗角 → HLG OETF
```

- `AdjustEffect` 可插拔：新增效果实现接口并加入 `AdjustChain` 即可。
- 每个效果只写自己的字段，`order` 决定叠加顺序。
- 全部参数为 0 时 `hasAdjustment=false`，导出直接走原 HLG 直通路径。
- 智能调节：抽当前帧做亮度直方图/饱和度/色偏统计，映射为调节参数。

## 4. 构建

```powershell
cd E:\VideoPreview-adjust
.\gradlew.bat :app:assembleDebug :video-editor-sdk:testDebugUnitTest --console=plain
```
