# VideoEditor SDK：慢动作时间轴、补帧与导出

> 分支：`video+slowmotion`（从 `video+hdr` 拉出）  
> 工程形态：app + video-editor-sdk；命令驱动 MVI；应用层 OpenGL ES / MediaCodec

在原有播放、暂停、静音、区间裁剪、导出能力上，补齐慢动作编辑的 7 项能力：

1. 单 Clip 时间轴模型
2. 多段速度（含线性渐变曲线）
3. 导出光流插帧 SO（不可用时回退 GL 帧混合）
4. 输出时间轴裁剪 / Seek
5. 目标帧率 24 / 30 / 60fps + 码率
6. 音频 WSOLA 时间拉伸
7. 慢动作区间 UI

## 1. 素材分析

测试素材 `VID_20261217_195846_SLO-MO.mp4`：

| 项 | 值 |
|---|---|
| 编码 | AVC 1920×1080 30fps |
| 帧数 / 时长 | 633 帧 / 21.092s |
| 捕获帧率 | 120fps（`com.android.capture.fps=120.0`） |
| 音频 | 无 |
| 旋转 | 90° |

文件本身已经是 30fps 时间轴；120fps 是拍摄元数据，不是容器帧率。

## 2. 时间轴模型

```text
源视频（source PTS）
  └─ SpeedSegment(start, end, speed) × N
        │
        ├─ sourceToOutputUs / outputToSourceUs
        └─ outputDurationUs = Σ (段长 / speed) + 未覆盖区间
```

- 未覆盖区间按 1x。
- 多段可叠加，重叠段会自动裁剪。
- 当前是单 Clip 多速度段；多 Clip 拼接未实现。

## 3. 能力与实现

| 能力 | 实现 |
|---|---|
| 速度段 | `TimelineState.segments` + `SpeedSegment` |
| 输出时间轴 | `TimelineMapper` 双向映射 |
| 预览 | `VideoDecoder` 按源 PTS 查当前段倍率，拉长/缩短帧间隔 |
| 裁剪 / Seek | UI 使用输出时间轴，Seek 映射回源 PTS |
| 导出帧率 | `TimelineState.targetFps`，24/30/60 |
| 补帧 | 导出时抽前后两帧到 FBO，JNI 调 `libframeinterp.so` 做块匹配光流 + 双向 warp；SO 不可用时回退 GL `mix` |
| 音频 | 解码 PCM → WSOLA 时间拉伸 → AAC 重编码；无音轨时跳过 |
| UI | `SlowMotionBar` 选区 + 慢动作菜单（含渐慢曲线）+ fps/码率菜单 |

## 4. 导出调度

```text
目标帧率 tick = frameIndex / targetFps
  → 源时间 = outputToSourceUs(tick)
  → 解码帧映射到输出时间
  → 前后帧 FBO → native 光流插帧 / GL 混合
  → 编码器 PTS = tick

音频：
  解码 PCM → 按速度段 WSOLA（1/speed）
  → 按输出 trim 截断 → AAC 编码
```

边界：

```text
输出 PTS 从 0 开始；
trim 按输出时间轴；
HDR 源在速度段/非源帧率时走 SDR 回退；
native 光流不可用时自动回退 GL 帧混合。
```

## 5. 当前限制

- 速度段支持线性 `speed → endSpeed` 渐变，但不是任意贝塞尔速度曲线。
- 补帧 SO 是**块匹配光流 + 双向 warp**，不是 RIFE 神经网络；RIFE 需要 ncnn/TFLite 模型与额外授权/体积，本次未集成。
- 音频使用 WSOLA 时间拉伸，极低速（<0.5x）可能有轻微颗粒感。
- 单 Clip；多 Clip 拼接、LivePhoto/MotionPhoto 未做。
- 预览不做补帧，慢动作预览仍是“保持上一帧”。

## 6. 构建

```powershell
cd E:\VideoPreview-slowmotion
.\gradlew.bat :app:assembleDebug :video-editor-sdk:testDebugUnitTest --console=plain
```
