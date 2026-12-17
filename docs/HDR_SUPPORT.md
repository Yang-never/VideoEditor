# HLG HDR 支持说明（导入 / 预览 / 导出）

> 分支：`video+hdr`（从 `video+clip` 拉出）  
> 范围：只做 HDR 的导入、预览、导出；不做裁剪、旋转、滤镜、调节。  
> 实现：纯应用层 Kotlin + OpenGL ES 3.0 + MediaCodec/MediaExtractor/MediaMuxer，无 native SO。

## 1. 目标

手机相机录制的 HLG 10bit HEVC 视频，在 **导入 → 预览 → 导出** 全链路保持 HDR；不改变原有 MVI SDK 结构。

## 2. 实测源

`VID_20261210_155402.mp4`：

| 项 | 值 |
|---|---|
| 编码 | HEVC Main10，10bit，4:2:0，Level 5.0 |
| 颜色 | `colr nclx` primaries=9（BT.2020）、transfer=18（HLG）、matrix=9、limited |
| 分辨率 | 1920×1080 + 容器旋转 90°（显示 1080×1920） |
| 时长 | 6.678s，201 帧 |
| 音频 | AAC 48kHz 双声道 |
| HDR 元数据 | 无（HLG 正常） |

## 3. 数据流

```text
[HLG 10bit 源]
  → MediaExtractor / MediaCodec 解码
  → SurfaceTexture（10bit）
  → EGL 10bit + BT2020_HLG 窗口（预览）/ 编码输入面（导出）
  → GLSL：HLG 直通；不支持时 HLG→SDR tone map
  → HEVC Main10 编码（BT.2020 / HLG / limited）
  → MediaMuxer 写 colr nclx(9,18,9)
  → HLG 输出
```

## 4. 组件

| 模块 | 职责 |
|---|---|
| `core/HdrInfo` | 从 MediaFormat 识别 SDR / HLG / HDR10 / DV、位深 |
| `preview/EglCore` | 10bit EGLConfig、`EGL_EXT_gl_colorspace_bt2020_hlg` |
| `preview/TextureRenderer` | HLG 直通 / HLG→SDR 两条 shader 分支 |
| `preview/PreviewPipeline` | 预览能力探测、HDR 窗口面、回退 |
| `exporting/HdrCodecSupport` | HEVC Main10 编码器探测 |
| `exporting/VideoExporter` | 解码→GL→Main10 编码→封装；失败回退 SDR |
| `editor/VideoEditor` | MVI 命令/状态，透传 HDR 结果 |

## 5. 预览 HDR 条件

| 条件 | 不满足 |
|---|---|
| 源是 HLG | SDR shader |
| 10bit EGLConfig | 8bit + tone map |
| `EGL_EXT_gl_colorspace_bt2020_hlg` | 普通窗口 + tone map |
| 屏幕支持 HLG | tone map |

## 6. 导出策略

| 条件 | 行为 |
|---|---|
| HLG + Main10 编码器 + 10bit EGL | 输出 HLG 10bit |
| 缺任一条件 | tone map 成 SDR AVC，标记 `hdrToneMappedToSdr` |
| HDR10 源 | 当前按 SDR 输出并标记 |

## 7. 实测结果（X6878）

- 预览信息条：`预览：HDR 直通（BT.2020/HLG 直通）`；SurfaceFlinger `numHdrLayers(1)`。
- 导出：1080×1920，HEVC Main10 10bit，`colr 9/18/9`，6.678s，音频保留。
- 导出文件重新用 App 打开：`动态范围：HLG（10bit）`。
- SDR 源回归正常：`预览：SDR（源不是 HLG）`。

## 8. 不支持

- HDR10 静态元数据（`mdcv/clli`）：MediaMuxer 写不了
- HDR10+ 动态元数据（SEI）、Dolby Vision（RPU）
- 裁剪 / 旋转 / 滤镜 / 调节（本分支不做）
- 4K HLG（本机无可用 4K HEVC 解码）
