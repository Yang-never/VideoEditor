# VideoEditor SDK：HLG HDR 导入 / 预览 / 导出

> 分支：`video+hdr`（从 `video+clip` 拉出）  
> 工程形态：app + video-editor-sdk；命令驱动 MVI；纯应用层 OpenGL ES，无 native SO

在原有 `video+clip` 的预览、时间轴裁剪、静音、导出能力上，只增加 HDR 支持：
**HLG 10bit HEVC 视频导入、预览、导出后仍然是 HLG 10bit**。

## 1. 范围

| 做 | 不做 |
|---|---|
| HDR 识别（SDR / HLG / HDR10 / DV） | 画幅裁剪 |
| 10bit EGL + BT.2020/HLG 预览直通 | 旋转 / 镜像 |
| HEVC Main10 + HLG 导出 | 滤镜 / 调节 |
| 不支持时自动回退 SDR | HDR10 静态元数据 / Dolby Vision |

## 2. 工程结构

```text
app/
├── MainActivity.kt          # 选择视频 / 自动化入口
└── PreviewActivity.kt       # 预览 + 导出 + HDR 信息
video-editor-sdk/
├── core/                    # EditorState / EditorCommand / HdrInfo
├── editor/VideoEditor.kt    # MVI 门面
├── preview/                 # EglCore / TextureRenderer / PreviewPipeline / VideoDecoder
├── exporting/               # HdrCodecSupport / VideoExporter / engines
└── hdr/                     # HLG 色彩数学参考实现
```

## 3. 核心能力

| 能力 | 实现 |
|---|---|
| 导入探测 | MediaFormat 颜色键 → `HdrInfo` |
| HDR 预览 | 10bit EGL + `EGL_EXT_gl_colorspace_bt2020_hlg` + HLG 直通 |
| HDR 导出 | 10bit EGL + HEVC Main10 + `colr nclx(9,18,9)` |
| 回退 | 不满足条件时 tone map SDR，标记 `hdrToneMappedToSdr` |

## 4. 构建与验证

```powershell
cd E:\VideoPreview-hdr
.\gradlew.bat :app:assembleDebug :video-editor-sdk:testDebugUnitTest --console=plain
```

真机自动化：

```powershell
adb shell am start -n com.videopreview/.MainActivity `
  --es extra_video_uri "content://media/external/video/media/<id>" `
  --ez extra_auto_export true
```

## 5. 文档

- [docs/HDR_SUPPORT.md](docs/HDR_SUPPORT.md)
- [docs/CSDN_Android_HDR_Preview_Import_Export.md](docs/CSDN_Android_HDR_Preview_Import_Export.md)
