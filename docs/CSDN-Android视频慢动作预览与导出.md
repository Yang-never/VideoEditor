# Android 视频慢动作预览与导出：时间轴、光流插帧与音频拉伸

> 业务分支：`video+slowmotion`  
> 工程：`VideoPreview-slowmotion`（app + video-editor-sdk）

---

# 一、原理

## 1. 需求与边界

| 项目 | 约束 |
|---|---|
| 输入 | 单段相机视频；可能是普通视频，也可能是 120fps 拍摄、30fps 容器封装的慢动作成品 |
| 输出 | MP4；输出时间轴可裁剪；视频目标帧率 24/30/60fps；音频可时间拉伸 |
| 核心能力 | 多速度段、线性速度渐变、输出时间 Seek/裁剪、光流补帧、WSOLA 音频拉伸、慢动作选区 UI |
| 明确不做 | 多 Clip 拼接、LivePhoto、预览侧实时光流补帧、RIFE 神经网络模型 |
| 线程模型 | 主线程 UI；预览解码线程；导出线程；MediaCodec 异步 Buffer；GL 在导出线程的 EGL 上下文 |
| 关键限制 | 单 Clip；预览变速时静音；光流 SO 为 CPU 块匹配；HDR 在变速或非源帧率时回退 SDR |

慢动作不是“把视频放慢”一个动作，而是三件事同时变化：

```text
时间轴变长
帧间隔变大
音频时长变长
```

---

## 2. 总体架构图

```mermaid
flowchart TB
    UI[PreviewActivity / SlowMotionBar] -->|命令| Editor[VideoEditor]
    Editor -->|EditorState| UI
    Editor -->|setTimeline / seek / play| Preview[PreviewPipeline]
    Editor -->|export| Export[VideoExporter]

    Preview --> Decoder[VideoDecoder]
    Preview --> Audio[AudioPlayer]
    Decoder --> ST[SurfaceTexture]
    ST --> Renderer[TextureRenderer]
    Renderer --> View[VideoPreviewView]

    Export --> Extractor[MediaExtractor]
    Export --> VDec[MediaCodec 视频解码]
    VDec --> Capture[FBO 抓帧]
    Capture --> Native[libframeinterp.so 光流]
    Native --> Encoder[MediaCodec 视频编码]
    Capture -->|SO 不可用| Blend[GL 帧混合]
    Blend --> Encoder

    Export --> ADec[MediaCodec 音频解码]
    ADec --> WSOLA[PcmTimeStretch WSOLA]
    WSOLA --> AEnc[MediaCodec AAC 编码]
    Encoder --> Mux[MediaMuxer]
    AEnc --> Mux
```

数据流核心只有两条：

```text
视频：源 PTS → 输出 PTS → 目标帧 tick → 编码 PTS

音频：源 PCM → 时间拉伸 → 输出 PCM → AAC → Mux
```

---

## 3. 业务阶段总表

| 阶段 | 做什么 | 输入 | 输出产物 | 线程/协程 |
|---|---|---|---|---|
| 0 | 素材探测、时间轴建模 | 视频 Uri、MediaFormat | TimelineState、MediaMetadata | 主线程 + 预览初始化线程 |
| 1 | 预览启动与逐帧渲染 | 源视频、速度段 | Surface 画面、播放位置 | 预览解码线程 + GL 线程 |
| 2 | 速度段/曲线/Seek | 选区、速度、输出 PTS | 新 TimelineState、源 PTS | 主线程命令，解码线程消费 |
| 3 | 导出准备 | 输出 trim、目标 fps/码率 | 编码器、Muxer、解码范围 | 导出线程 |
| 4 | 视频补帧与编码 | 前后源帧、目标 tick | H.264/HEVC 样本 | 导出线程 + MediaCodec |
| 5 | 音频时间拉伸与编码 | 源 AAC、速度段 | AAC 样本 | 导出线程 |
| 6 | Mux 与落盘 | 视频/音频样本 | MP4 文件、MediaStore 记录 | 导出线程 + IO |

---

## 4. 每个阶段详细说明

### 阶段 0：素材探测与时间轴建模

输入：

```text
content:// 视频 Uri
MediaExtractor 的视频轨 MediaFormat
```

处理：

```text
1. 读取 mime、宽高、rotation、durationUs、帧率、HDR 信息
2. 建立 TimelineState(sourceDurationUs, segments, targetFps, bitrate)
3. 初始 trim = 0..outputDurationUs
4. 读取相机慢动作元数据（如 com.android.capture.fps）
```

输出产物：

```text
MediaMetadata
TimelineState
sourceDurationUs
outputDurationUs
```

关键规则：

```text
容器帧率 ≠ 拍摄帧率

120fps 拍摄、30fps 封装：
  解码器输出 30fps
  文件时长已经被拉长
  后续编辑按 30fps 源帧率计算
```

```text
容器：30fps，633 帧，21.092s
拍摄元数据：120fps
→ 慢动作已经在文件里完成
→ 再编辑时有效源帧率 = 30fps
```

---

### 阶段 1：预览启动与逐帧渲染

输入：

```text
源视频
TimelineState
播放/暂停/静音命令
```

处理：

```text
1. MediaExtractor 选择视频轨
2. MediaCodec 解码到 SurfaceTexture
3. TextureRenderer 把 OES 纹理画到 SurfaceView
4. VideoDecoder 按源 PTS 查当前速度
5. 位置从源 PTS 映射回输出 PTS
```

输出产物：

```text
预览画面
state.playback.positionUs（输出时间轴）
```

结构图：

```mermaid
flowchart LR
    EX[MediaExtractor] --> DEC[MediaCodec 解码]
    DEC --> ST[SurfaceTexture]
    ST --> TR[TextureRenderer]
    TR --> SV[SurfaceView]
    DEC --> CLK[帧调度 / 音频时钟]
    CLK --> DEC
    CLK --> POS[输出位置]
```

时序图：

```mermaid
sequenceDiagram
    participant UI as PreviewActivity
    participant E as VideoEditor
    participant P as PreviewPipeline
    participant D as VideoDecoder
    participant G as TextureRenderer
    participant S as SurfaceView

    UI->>E: play()
    E->>P: play()
    P->>D: start()
    loop 每个解码帧
        D->>G: updateTexImage + draw
        G->>S: swapBuffers
        D->>P: sourcePts
        P->>E: positionUs = sourceToOutput(sourcePts)
        E->>UI: EditorState
    end
```

预览阶段的边界：

```text
预览不做光流补帧
慢动作时重复上一帧
所以预览是“时间正确、画面可能不够顺滑”
```

---

### 阶段 2：速度段、速度曲线与 Seek

输入：

```text
慢动作选区的输出时间范围
速度 speed / endSpeed
Seek 的输出进度
```

处理：

```text
1. 输出时间 → 源时间：outputToSourceUs
2. 源时间 → 输出时间：sourceToOutputUs
3. 速度段内按线性速度积分
4. Seek 时映射到源 PTS，再交给解码器
```

输出产物：

```text
新的 segments
新的 outputDurationUs
解码器 seek 目标（源时间）
```

#### 2.1 恒定速度

```text
outputDuration = sourceDuration / speed
outputOffset  = sourceOffset / speed
sourceOffset  = outputOffset * speed
```

#### 2.2 线性速度渐变

```text
s(t) = s0 + (s1 - s0) * t
t = (sourceTime - segmentStart) / segmentDuration
```

```text
段输出时长：
L * ln(s1 / s0) / (s1 - s0)        s0 ≠ s1

段内源→输出：
L/(s1-s0) * ln(1 + (s1-s0)x/(s0L))

段内输出→源：
L * (s0 * exp((s1-s0)o/L) - s0) / (s1-s0)
```

#### 2.3 时间轴示意

```text
正常 1x
源：0s      1s      2s      3s
    |-------|-------|-------|
输出：0s      1s      2s      3s
    |-------|-------|-------|

0.5x
源：0s      1s      2s      3s
    |-------|-------|-------|
输出：0s          2s          4s          6s
    |-----------|-----------|-----------|
```

#### 2.4 速度曲线

```text
1x ─────────╮
            │╲
            │ ╲
            │  ╲
1/3 ────────┴───╲────
        段起点   段终点
```

#### 2.5 黄色裁剪框、蓝色慢动作选区、红色 Seek 游标

```text
缩略图轨道：
┌──────────────────────────────┐
│ 黄色边框 = 导出裁剪区间       │
│ 红色竖线 = 当前 Seek 位置     │
└──────────────────────────────┘

慢动作条：
[──────|==== 慢动作选区 ====|──────]
       左手柄              右手柄
```

三者独立：

```text
黄色框：控制导出范围
蓝色选区：控制哪一段应用速度
红色游标：控制当前播放位置
```

---

### 阶段 3：导出准备

输入：

```text
输出 trimStartUs / trimEndUs
目标 fps
码率
TimelineState.segments
```

处理：

```text
1. 计算输出时长
2. trim 转换为解码源范围
3. 计算目标输出帧数
4. 创建视频编码器、音频编码器、MediaMuxer
5. 决定 HDR 是否保留
```

输出产物：

```text
MediaCodec 编码器
MediaMuxer
decodeStartUs / decodeEndUs
outputDurationUs
```

关键规则：

```text
startOutUs / endOutUs = 输出时间轴
decodeStartUs = outputToSourceUs(startOutUs)
decodeEndUs   = outputToSourceUs(endOutUs)
```

---

### 阶段 4：视频补帧与编码

输入：

```text
解码后的前后两帧
输出目标帧 tick
速度段
```

处理：

```text
1. 解码帧源 PTS 映射到输出 PTS
2. 用目标帧率生成输出 tick
3. 判断当前 tick 落在哪两帧之间
4. 计算 alpha
5. native 光流生成中间帧
6. 编码器按 tick 写 PTS
```

输出产物：

```text
H.264 / HEVC 编码样本
```

#### 4.1 什么时候需要插帧？什么时候需要抽帧？

```text
有效源帧率 = 源帧率 × 当前速度
```

```text
目标帧率 > 有效源帧率  → 插帧
目标帧率 < 有效源帧率  → 抽帧
目标帧率 = 有效源帧率  → 1:1
```

```text
慢动作 0.5x，源 30fps：
有效源帧率 = 15fps
目标 30fps
→ 插帧

源帧：●──────●──────●
输出：●──○──●──○──●──○
          ↑     ↑
       生成的中间帧
```

```text
快放 2x，源 30fps：
有效源帧率 = 60fps
目标 30fps
→ 抽帧

源帧：●─●─●─●─●─●─●─●
输出：●───●───●───●
          ↑
       丢掉的帧
```

| 源帧率 | 速度 | 有效源帧率 | 目标 | 处理 |
|---|---:|---:|---:|---|
| 30 | 1x | 30 | 30 | 1:1 |
| 30 | 0.5x | 15 | 30 | 插帧/重复 |
| 30 | 0.5x | 15 | 60 | 插更多帧 |
| 30 | 0.25x | 7.5 | 30 | 插帧/重复 |
| 30 | 2x | 60 | 30 | 抽帧 |
| 120 | 0.25x | 30 | 30 | 1:1 |

#### 4.2 哪些部分需要 native SO？

```text
不需要 SO：
  速度段 / 速度曲线      TimelineMapper（Kotlin）
  输出裁剪 / Seek        TimelineMapper（Kotlin）
  解码 / 编码            MediaCodec（系统）
  音频时间拉伸           PcmTimeStretch（Kotlin）
  UI / 选区 / fps 菜单    Kotlin

需要 SO：
  帧 A 与帧 B 之间生成中间帧
  → 光流 / warp / RIFE
```

```text
帧 A ─────────── 帧 B
        ↑
   native 估计像素运动
   生成中间帧
```

当前 native 实现：

```text
libframeinterp.so
  → 1/4 灰度
  → 8x8 块匹配
  → 光流场
  → 双线性上采样
  → 双向 warp
  → RGBA 中间帧
```

结构图：

```mermaid
flowchart LR
    A[前一帧 FBO] --> RP[readPixels]
    B[当前帧 FBO] --> RP
    RP --> JNI[JNI]
    JNI --> SO[libframeinterp.so]
    SO --> OUT[RGBA 中间帧]
    OUT --> UP[上传 2D 纹理]
    UP --> ENC[编码器 Surface]
```

时序图：

```mermaid
sequenceDiagram
    participant X as VideoExporter
    participant R as TextureRenderer
    participant N as libframeinterp
    participant E as MediaCodec

    X->>R: captureFrame(A)
    X->>R: captureFrame(B)
    X->>R: readPixels(A/B)
    X->>N: interpolate(A,B,t)
    N-->>X: RGBA frame
    X->>R: drawRgba(frame, pts)
    R->>E: eglPresentationTime + swap
```

失败路径：

```text
SO 加载失败 / 返回 null
→ 回退 GL mix(prev, curr, alpha)
→ 仍失败则重复上一帧
```

#### 4.3 抽帧由谁完成？

```text
抽帧不需要 native SO
由输出 tick 调度器决定：

tick = frameIndex / targetFps
只渲染落在输出时间轴上的帧
多余源帧自然被跳过
```

---

### 阶段 5：音频 WSOLA 时间拉伸

输入：

```text
源 AAC
TimelineState.segments
输出 trim
```

处理：

```text
1. MediaCodec 解码为 PCM
2. 按速度段逐段 WSOLA
3. 按输出时间轴截断
4. AAC 编码
```

输出产物：

```text
AAC 编码样本
```

```text
源 PCM：●──●──●──●──●
WSOLA： ●────●────●────●
        帧重叠 + Hann 窗
        时间变长，音高不变
```

结构图：

```mermaid
flowchart LR
    A[AAC 解码] --> P[PCM ShortArray]
    P --> S[按速度段切分]
    S --> W[WSOLA 重叠相加]
    W --> T[按输出 trim 截断]
    T --> E[AAC 编码]
    E --> M[MediaMuxer]
```

时序图：

```mermaid
sequenceDiagram
    participant X as VideoExporter
    participant D as AudioDecoder
    participant W as PcmTimeStretch
    participant E as AudioEncoder
    participant M as MediaMuxer

    X->>D: decode(sourceUri)
    D-->>X: PCM + sampleRate + channels
    X->>W: stretchTimeline(PCM, segments)
    W-->>X: 输出 PCM
    X->>E: encode(PCM)
    E-->>X: AAC samples
    X->>M: writeAudioSamples
```

关键公式：

```text
WSOLA 分析步长 = 合成步长 × speed
speed < 1：分析步长变小，输出变长
speed > 1：分析步长变大，输出变短
```

边界：

```text
源文件无音轨 → 跳过音频
速度段存在   → 导出走时间拉伸
预览变速     → 仍静音
```

---

### 阶段 6：Mux 与落盘

输入：

```text
视频编码样本
音频编码样本
```

处理：

```text
1. 等待编码器输出格式
2. addTrack(video) / addTrack(audio)
3. muxer.start()
4. 写视频样本、音频样本
5. stop/release
6. 写入 MediaStore
```

输出产物：

```text
MP4 文件
MediaStore 记录
```

时序图：

```mermaid
sequenceDiagram
    participant V as VideoEncoder
    participant A as AudioEncoder
    participant M as MediaMuxer
    participant F as File/MediaStore

    V-->>M: outputFormat + samples
    A-->>M: outputFormat + samples
    M->>M: addTrack + start
    M->>F: write MP4
    M->>F: stop/release
```

失败与清理：

```text
任一编码器失败 → 释放 codec/surface/muxer
临时文件失败   → 删除临时文件
成功           → 转正并通知 MediaStore
```

---

## 5. 关键数据结构

| 类型 | 作用 | 关键字段 | 写入方 | 消费方 |
|---|---|---|---|---|
| `SpeedSegment` | 一段速度 | startUs、endUs、speed、endSpeed | UI / VideoEditor | TimelineMapper、Exporter |
| `TimelineState` | 单 Clip 时间轴 | sourceDurationUs、segments、targetFps、bitrate | VideoEditor | 预览、导出 |
| `TimelineMapper` | 双向时间映射 | 静态方法 | — | 预览、导出、UI |
| `EditorState` | UI 状态 | timeline、trim、playback、export | VideoEditor | PreviewActivity |
| `EncodedSample` | 编码样本 | data、ptsUs、flags | MediaCodec | MediaMuxer |
| `DecodedPcm` | 解码 PCM | samples、sampleRate、channels | 音频解码 | WSOLA |
| `SpeedSegment` 曲线 | 渐变速度 | speed、endSpeed | UI/API | 积分映射 |

---

## 6. 核心流程 / 算法

### 6.1 输出帧调度

```text
outputFrameIndex = 0

每来一个源帧：
  mappedOut = sourceToOutputUs(sourcePts)
  outRel = mappedOut - startOutUs

  填充 tick < outRel：
    tick = outputFrameIndex / targetFps
    alpha = (tick - prevOut) / (currOut - prevOut)
    native.interpolate(prev, curr, alpha) 或 GL mix
    outputFrameIndex++

  EOS：
    填充到 outputDurationUs
    编码器 EOS
```

### 6.2 插帧/抽帧决策图

```mermaid
flowchart TD
    A[目标帧率 T] --> B{T 与 有效源帧率 F 比较}
    B -->|T > F| C[插帧 / 重复]
    B -->|T = F| D[1:1 输出]
    B -->|T < F| E[抽帧 / 跳帧]
    C --> F[慢动作流畅]
    E --> G[快放或降帧]
```

### 6.3 为什么慢动作预览不补帧？

```text
预览要低延迟：
  解码 → 显示

补帧要额外：
  抓两帧 → 光流 → 上传 → 显示

预览阶段选择“保持上一帧”，
导出阶段才启用光流补帧。
```

---

## 7. 线程与协程流转

| 线程/调度器 | 负责 | 产物 |
|---|---|---|
| 主线程 | UI、命令、状态订阅 | EditorState |
| 预览解码线程 | MediaCodec 解码、Surface 渲染、音频时钟 | 预览帧、位置 |
| GL 线程 | EGL 上下文、纹理绘制 | Surface 画面 |
| 导出线程 | 解码、抓帧、光流、编码、Mux | MP4 |
| MediaCodec 内部线程 | 硬件编解码 | Buffer |
| IO/MediaStore | 文件落盘、媒体库注册 | 可播放文件 |

创建/等待/回调/释放：

```text
主线程创建 VideoEditor
预览线程等待解码帧
导出线程同步等待编码器 EOS
VideoEditor 负责 stop/release
```

---

## 8. 总体时序图

```mermaid
sequenceDiagram
    participant U as User
    participant A as PreviewActivity
    participant E as VideoEditor
    participant P as PreviewPipeline
    participant X as VideoExporter
    participant C as MediaCodec
    participant F as MediaStore

    U->>A: 选择视频
    A->>E: attach(uri)
    E->>P: attach + setTimeline
    P->>C: 解码预览
    U->>A: 设置慢动作选区 + 速度
    A->>E: addSpeedSegment()
    E->>E: TimelineChanged
    E->>P: setTimeline()
    U->>A: 导出
    A->>E: export()
    E->>X: export(timeline, trim, fps)
    X->>C: 解码 + 光流 + 编码
    X->>F: 写 MP4
    F-->>U: 相册可见
```

---

## 9. 工程结构图

```mermaid
flowchart TB
    APP[app/] --> UI[PreviewActivity / SlowMotionBar / ThumbnailTrackView]
    SDK[video-editor-sdk/] --> CORE[core/ Timeline / EditorState / Mapper]
    SDK --> EDITOR[editor/ VideoEditor]
    SDK --> PREVIEW[preview/ PreviewPipeline / VideoDecoder / TextureRenderer]
    SDK --> EXPORT[exporting/ VideoExporter]
    SDK --> AUDIO[audio/ PcmTimeStretch]
    SDK --> RENDER[render/ NativeFrameInterpolator]
    SDK --> CPP[src/main/cpp/ frame_interp.cpp]
```

---

## 10. 关键设计取舍

| 方案 | 优点 | 缺点 | 当前选择 |
|---|---|---|---|
| 预览补帧 | 画面顺滑 | 延迟高、功耗高 | 不做，保持上一帧 |
| 导出补帧 | 成片质量好 | 导出慢 | 做，native 光流 |
| 线性帧混合 | 简单、GPU 快 | 快速运动重影 | 作为 SO 回退 |
| 块匹配光流 | 无需模型、可离线 | 质量不如 RIFE | 当前 native SO |
| RIFE 模型 | 质量最好 | 模型/授权/体积/GPU | 暂不集成 |
| 音频静音 | 简单、无变调 | 丢失声音 | 仅预览使用 |
| WSOLA | 保持音高 | 极低速有颗粒感 | 导出使用 |
| 输出时间轴 trim | 与 UI 一致 | 需要双向映射 | 当前选择 |

为什么这样做：

```text
预览优先实时性，导出优先质量。
速度映射、音频、裁剪用 Kotlin，减少 JNI 面积。
只有“生成中间帧”放进 native SO，失败可回退。
```

当前代价：

```text
预览不够顺滑；
native 光流是 CPU 实现，长视频导出慢；
RIFE 未接入，快速运动仍可能失真。
```

后续可替换点：

```text
libframeinterp.so → RIFE/ncnn 或 GPU 光流
WSOLA → Sonic/更高质量时间拉伸
单 Clip → 多 Clip 时间轴
```

---

# 二、源码地址

GitHub 仓库：

```text
https://github.com/Yang-never/VideoEditor/tree/video%2Bslowmotion
```
