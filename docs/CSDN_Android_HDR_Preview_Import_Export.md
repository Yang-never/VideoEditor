# Android 视频 HDR 导入、预览与导出：HLG 10bit + OpenGL ES 的 MVI SDK 实现

> 范围：`在 video+clip 的 MVI 视频编辑 SDK 上，只增加 HLG HDR 的导入、预览、导出，不做裁剪/旋转/滤镜/调节。`
>
> 关键词：`HLG、BT.2020、10bit、OpenGL ES、EGL、MediaCodec、MediaMuxer`

---

# 一、原理

## 1. 需求与边界

| 项目 | 约束 |
|---|---|
| 输入 | 手机相机录制的 HLG 10bit HEVC 视频（MP4，含 AAC 音轨） |
| 输出 | 编辑前后保持 HLG 10bit 的 MP4（BT.2020 + HLG + limited + colr nclx） |
| 核心能力 | 导入探测、HDR 预览、HDR 导出、设备能力探测与 SDR 回退 |
| 明确不做 | 画幅裁剪、旋转、镜像、滤镜、调节、HDR10 静态元数据、Dolby Vision |
| 线程模型 | 主线程 MVI；解码线程；渲染线程（EGL/GL）；导出协程 |
| 关键限制 | 依赖设备 10bit EGLConfig、`EGL_EXT_gl_colorspace_bt2020_hlg`、HEVC Main10 编码器 |

### 1.1 术语

| 术语 | 全称 | 解释 |
|---|---|---|
| SDR | Standard Dynamic Range | 标准动态范围；BT.709 色域、约 100nit、8bit |
| HDR | High Dynamic Range | 高动态范围；BT.2020 广色域、10bit、PQ 或 HLG |
| HLG | Hybrid Log-Gamma | 混合对数伽马；BT.2100 的 HDR 传输函数，兼容 SDR，无绝对亮度元数据 |
| PQ | Perceptual Quantizer | 感知量化；SMPTE ST 2084，绝对亮度编码，HDR10/DV 使用 |
| BT.2020 | ITU-R BT.2020 | UHDTV 色域标准，HDR 的宽色域容器 |
| BT.709 | ITU-R BT.709 | HDTV 色域标准，SDR 常用 |
| OETF | Opto-Electronic Transfer Function | 光→电转换，编码端把线性光变成码值 |
| EOTF | Electro-Optical Transfer Function | 电→光转换，显示端把码值还原成光 |
| OOTF | Opto-Optical Transfer Function | 光→光转换，HLG 用系统 gamma 把场景光映射到显示光 |
| EGL | Embedded-System Graphics Library | Khronos 的窗口/上下文/表面管理 API |
| GLES | OpenGL ES | 移动端 3D 图形 API |
| EGLConfig | EGL Configuration | 描述颜色位深、Surface 类型等 Framebuffer 配置 |
| SurfaceTexture | — | 把生产端图像转换成 GL 外部纹理的桥 |
| BufferQueue | — | Android 生产者/消费者缓冲队列，零拷贝基础 |
| HEVC | High Efficiency Video Coding | H.265，HDR 常用编码 |
| Main10 | HEVC Main10 Profile | 支持 10bit 的 HEVC 档次 |
| 4:2:0 | Chroma Subsampling | 色度水平/垂直各减半采样 |
| colr / nclx | Colour Information Box | ISO BMFF 的颜色描述 box，nclx 含 primaries/transfer/matrix/range |
| mdcv / clli | Mastering Display Colour Volume / Content Light Level | HDR10 的母版显示与内容亮度元数据 |
| SEI | Supplemental Enhancement Information | H.26x 码流附加信息，HDR10+ 动态元数据在此 |
| RPU | Reference Processing Unit | Dolby Vision 的专有元数据单元 |
| CTA-861.3 | CTA-861.3 | MaxCLL / MaxFALL 内容亮度标准 |
| ST 2086 | SMPTE ST 2086 | 母版显示元数据标准 |

---

## 2. 总体架构图

```mermaid
flowchart TB
    UI["PreviewActivity<br/>UI"] -->|EditorCommand| VE["VideoEditor<br/>MVI 门面"]
    VE --> ST["EditorState<br/>StateFlow"]
    ST -->|collect| UI

    VE --> PE["PreviewEngine"]
    VE --> EE["ExportEngine"]

    PE --> DEC["VideoDecoder"]
    DEC --> MC["MediaCodec 解码"]
    MC --> STEX["SurfaceTexture"]
    STEX --> GL["TextureRenderer"]
    GL --> EGL["EglCore<br/>10bit / BT2020_HLG"]
    EGL --> SF["SurfaceFlinger"]

    EE --> EXP["VideoExporter"]
    EXP --> MC2["MediaCodec 编码"]
    MC2 --> MUX["MediaMuxer"]
    EXP --> EGL

    MUX --> MS["MediaStore"]
```

调用方向：UI 发命令，VideoEditor 更新状态并调用引擎；数据流：解码 → GL → 编码 → 封装；状态流：EditorState 单向回灌 UI。模块边界：HDR 只存在于 `core/HdrInfo`、`preview`、`exporting` 三层，不污染 UI。

---

## 3. 业务阶段总表

| 阶段 | 做什么 | 输入 | 输出产物 | 线程/协程 |
|---|---|---|---|---|
| 0 | 导入与探测 | content URI | MediaMetadata + HdrInfo | 渲染线程 prepare |
| 1 | 预览渲染 | 解码帧 | 上屏画面 | 解码线程 + 渲染线程 |
| 2 | 导出转码 | 源 + 区间 | 编码样本 | 导出协程 |
| 3 | 封装落盘 | 编码样本 + 音频 | MP4 / URI | 导出协程 |
| 4 | 回放验证 | 输出文件 | HDR 标识 / 画面 | 主线程 + 解码线程 |

---

## 4. 每个阶段详细说明

### 阶段 0：导入与探测

输入：

```text
用户选择的视频 content:// URI
```

处理：

```text
1. MediaExtractor 打开数据源，遍历 track，找到 video/ 轨道。
2. 读取 MediaFormat：宽高、时长、旋转、MIME。
3. 读取颜色键：COLOR_STANDARD、COLOR_TRANSFER、COLOR_RANGE。
4. 读取 PROFILE / LEVEL，推断是否 Main10（10bit）。
5. 组装 HdrInfo 与 MediaMetadata，写入 EditorState。
```

输出产物：

```text
HdrInfo(type=HLG, colorStandard=6, colorTransfer=7, colorRange=2, profile=2, bitDepth=10)
MediaMetadata(durationUs, width, height, rotationDegrees, hdr, hasAudio...)
```

关键数据结构：

| 类型 | 作用 | 关键字段 |
|---|---|---|
| HdrInfo | HDR 静态描述 | type、colorStandard、colorTransfer、colorRange、profile、bitDepth |
| MediaMetadata | 导入快照 | durationUs、width、height、rotationDegrees、hdr |

注意事项：

```text
HLG 没有 mdcv/clli，缺静态元数据是正常的。
旋转在容器 tkhd 矩阵里，MediaFormat 取不到时用 MediaMetadataRetriever 兜底。
探测只做 IO，不启动 MediaCodec。
```

---

### 阶段 1：预览渲染

输入：

```text
解码后的 10bit 帧（PTS，颜色空间 BT.2020/HLG）
```

处理：

```text
1. MediaCodec 解码到 Surface，BufferQueue 零拷贝给 SurfaceTexture。
2. SurfaceTexture 转成 GL 外部纹理，读取 transform matrix。
3. 判断 HDR 预览条件：源 HLG、10bit EGLConfig、EGL 扩展、屏幕支持 HLG。
4. 满足：shader 直通 HLG，窗口面声明 BT2020_HLG；不满足：HLG→SDR tone map。
5. eglSwapBuffers 提交，SurfaceFlinger/HWC 合成上屏。
```

输出产物：

```text
HDR 或 SDR 的屏幕画面；EditorState.previewHdr 记录模式与原因。
```

#### 阶段 1.1 结构图

```mermaid
flowchart LR
    A["HLG 10bit HEVC"] --> B["MediaExtractor"]
    B --> C["MediaCodec 解码"]
    C --> D["Surface / BufferQueue"]
    D --> E["SurfaceTexture"]
    E --> F["GL 外部纹理"]
    F --> G["HLG 直通 shader"]
    G --> H["EGL 10bit 窗口"]
    H --> I["SurfaceFlinger / HWC"]
    I --> J["屏幕"]
```

#### 阶段 1.2 时序图

```mermaid
sequenceDiagram
    participant UI as UI
    participant VE as VideoEditor
    participant PE as PreviewEngine
    participant DEC as MediaCodec
    participant GL as TextureRenderer
    participant SF as SurfaceFlinger

    UI->>VE: attach(uri)
    VE->>PE: start(uri)
    PE->>PE: 创建 10bit EGLConfig / ES3 Context
    PE->>DEC: configure(MediaFormat, Surface)
    DEC-->>GL: 10bit 解码帧
    GL->>GL: HLG 直通 / tone map
    GL->>SF: eglSwapBuffers(BT2020_HLG)
    SF-->>UI: HDR 图层合成上屏
```

注意事项：

```text
HDR 直通时不能做 OOTF、BT.2020→709、tone map，否则会破坏 HLG。
部分设备的 SurfaceTexture 矩阵已包含容器旋转，shader 要扣掉矩阵自带旋转，避免转两次。
HDR 窗口面创建失败时回退 SDR，并在 UI 显示原因。
```

---

### 阶段 2：导出转码

输入：

```text
源 URI + 裁剪区间 + 静音开关
```

处理：

```text
1. 探测源 HDR、尺寸、旋转、帧率。
2. 判断能否 HDR 导出：HLG 源 + HEVC Main10 编码器 + 10bit EGLConfig。
3. 能：创建 HEVC Main10 编码器，设置 BT.2020 / HLG / limited。
4. 不能：创建 AVC 编码器，shader 走 HLG→SDR tone map。
5. 解码 → GL 渲染到编码器输入 Surface；按 PTS 控制进度。
6. 编码输出样本写入 MediaMuxer。
```

输出产物：

```text
HEVC Main10 10bit 样本（BT.2020/HLG）或 AVC 8bit SDR 样本
```

#### 阶段 2.1 结构图

```mermaid
flowchart TB
    S["源文件"] --> P{"HLG + Main10 + 10bit?"}
    P -- 是 --> H["HLG 直通 + HEVC Main10"]
    P -- 否 --> T["HLG→SDR tone map + AVC"]
    H --> M["MediaMuxer"]
    T --> M
    M --> O["MP4"]
```

#### 阶段 2.2 时序图

```mermaid
sequenceDiagram
    participant EE as ExportEngine
    participant DEC as MediaCodec Decoder
    participant GL as TextureRenderer
    participant ENC as MediaCodec Encoder
    participant MX as MediaMuxer

    EE->>DEC: configure(sourceFormat, Surface)
    loop 每个解码帧
        DEC-->>GL: 10bit 帧
        GL->>GL: HLG 直通
        GL->>ENC: 10bit 输入面
        ENC-->>MX: Main10 样本
    end
    MX-->>EE: 输出 MP4
```

注意事项：

```text
编码器 createInputSurface 必须在 start 之前调用。
HDR 编码失败要整体回退 SDR，不能输出“标记 HLG 实际 8bit”的文件。
导出 PTS 归零：outputPts = sourcePts - trimStartUs。
```

---

### 阶段 3：封装与落盘

输入：

```text
编码器输出格式 + 视频样本 + AAC 音频样本
```

处理：

```text
1. addTrack(编码器输出格式)，补写颜色键 BT.2020 / HLG / limited。
2. start 后先写音频样本，再写视频样本。
3. stop/release 后把临时文件复制到 MediaStore。
4. 返回 URI 与 displayPath，状态机进入 Success。
```

输出产物：

```text
MP4 文件（hvc1 + colr nclx + mp4a）与 MediaStore URI
```

#### 阶段 3.1 结构图

```mermaid
flowchart LR
    V["Main10 视频样本"] --> M["MediaMuxer"]
    A["AAC 音频样本"] --> M
    M --> T["临时 MP4"]
    T --> MS["MediaStore"]
    MS --> U["URI / displayPath"]
```

#### 阶段 3.2 时序图

```mermaid
sequenceDiagram
    participant EE as ExportEngine
    participant MX as MediaMuxer
    participant MS as MediaStore
    EE->>MX: addTrack(format)
    EE->>MX: writeSampleData(video/audio)
    EE->>MX: stop / release
    EE->>MS: 复制临时文件 + IS_PENDING=0
    MS-->>EE: content URI
```

注意事项：

```text
MediaMuxer 根据 MediaFormat 颜色键写 colr；HLG 不需要 mdcv/clli。
旋转已烘进像素，输出 tkhd 矩阵为 0，避免播放器再转一次。
```

---

### 阶段 4：回放验证

输入：

```text
导出的 MP4
```

处理：

```text
1. MediaExtractor 重新读取 colr / profile / bitDepth。
2. 系统播放器与本 App 打开，确认 HDR 标识与画面。
3. 对比源与输出的尺寸、时长、音频轨。
```

输出产物：

```text
HDR 保留结论：hvc1 + Main10 + 10bit + colr nclx(9,18,9)
```

注意事项：

```text
只看“能播放”不够，必须解析容器颜色元数据，避免把 SDR 文件误判成 HDR。
```

---

## 5. 关键数据结构

| 类型 | 作用 | 关键字段 | 写入方 | 消费方 |
|---|---|---|---|---|
| HdrInfo | HDR 静态信息 | type、colorTransfer、bitDepth、profile | 解码器/导入器 | 预览、导出 |
| MediaMetadata | 媒体快照 | width、height、rotation、hdr | PreviewEngine | EditorState/UI |
| VideoInfo | 视频轨信息 | mime、size、rotation、hdr | VideoDecoder | PreviewPipeline |
| EditorState | 唯一状态源 | metadata、previewHdr、export | VideoEditor | UI |
| ExportState.Success | 导出结果 | uri、hdrPreserved、hdrToneMappedToSdr | ExportEngine | UI/消息 |
| EglCore | EGL 封装 | isTenBit、supportsBt2020Hlg | 预览/导出 | 渲染器 |

---

## 6. 核心流程 / 算法

### 6.1 HLG 传输函数

HLG OETF（场景线性光 E → 信号 E'）：

```text
E' = sqrt(3E)                                 0 ≤ E ≤ 1/12
E' = a·ln(12E − b) + c                        1/12 < E ≤ 1
a = 0.17883277, b = 0.28466892, c = 0.55991073
```

逆 OETF（信号 → 线性光）：

```text
E = E'² / 3                                   E' ≤ 0.5
E = (exp((E' − c)/a) + b) / 12                E' > 0.5
```

OOTF（场景光 → 显示光，仅预览 tone map 使用）：

```text
Fd = α · Y^(γ−1) · E
γ = 1.2（HLG 参考系统 gamma），Y 为 BT.2020 亮度
```

### 6.2 HDR 预览判定

```text
hdrPreview = (source.hdr == HLG)
          && eglConfig.isTenBit
          && egl.supportsBt2020Hlg
          && display.supportsHlg
```

任一项为 false → `HLG_TO_SDR`。

### 6.3 导出 PTS

```text
outputPtsUs = sourcePtsUs − trimStartUs
presentationTimeNs = outputPtsUs × 1000
```

边界：

```text
sourcePts < trimStartUs 的帧丢弃；
sourcePts ≥ trimEndUs 时送 EOS。
```

### 6.4 旋转归一化

```text
totalRotation = 容器旋转（0/90/180/270）
matrixRotation = 从 SurfaceTexture 矩阵反推
shaderRotation = normalize(totalRotation − matrixRotation)
```

---

## 7. 线程与协程流转

| 线程/调度器 | 负责 | 产物 |
|---|---|---|
| 主线程 | MVI 命令、状态收集、UI | EditorState 渲染 |
| 渲染线程 | EGL/GL、SurfaceTexture 消费、窗口面 | 上屏帧 |
| 解码线程 | MediaExtractor/MediaCodec 循环、PTS 节流 | 解码帧 |
| 导出协程（IO） | 导出全流程、编码、封装、MediaStore | MP4/URI |

说明：

```text
谁创建：VideoEditor 创建协程；PreviewPipeline 创建渲染线程；VideoDecoder 创建解码线程。
谁等待：解码线程等待音频时钟；渲染线程等待 onFrameAvailable。
谁回调：引擎通过 Flow/Listener 回调 VideoEditor，再 dispatch 成 EditorCommand。
谁释放：Activity onDestroy → VideoEditor.release → 引擎释放 codec/EGL/线程。
```

---

## 8. 总体时序图

```mermaid
sequenceDiagram
    participant U as 用户
    participant A as PreviewActivity
    participant VE as VideoEditor
    participant PE as PreviewEngine
    participant EE as ExportEngine
    participant MC as MediaCodec
    participant MX as MediaMuxer

    U->>A: 选择视频
    A->>VE: attach(uri)
    VE->>PE: start(uri)
    PE->>MC: 解码
    MC-->>PE: 10bit 帧
    PE-->>A: HDR 预览画面
    U->>A: 点击导出
    A->>VE: export()
    VE->>EE: ExportRequest(range)
    EE->>MC: 解码 / 编码
    MC-->>EE: Main10 样本
    EE->>MX: 封装
    MX-->>EE: MP4
    EE-->>A: Success(uri, hdrPreserved)
```

---

## 9. 工程结构图

```mermaid
flowchart TB
    subgraph APP["app"]
        MAIN["MainActivity"]
        PREV["PreviewActivity"]
    end
    subgraph SDK["video-editor-sdk"]
        CORE["core<br/>EditorState / EditorCommand / HdrInfo"]
        EDIT["editor<br/>VideoEditor"]
        PRE["preview<br/>EglCore / TextureRenderer / PreviewPipeline / VideoDecoder"]
        EXP["exporting<br/>HdrCodecSupport / VideoExporter / engines"]
        HDR["hdr<br/>HLG 色彩数学"]
    end
    MAIN --> PREV
    PREV --> EDIT
    EDIT --> CORE
    EDIT --> PRE
    EDIT --> EXP
    PRE --> HDR
    EXP --> HDR
```

---

## 10. 关键设计取舍

| 方案 | 优点 | 缺点 | 当前选择 |
|---|---|---|---|
| 应用层 GLES 直通 | 无 native 依赖、迭代快 | 受设备 EGL/编码器能力限制 | 是 |
| Native SO 逐帧处理 | 画质/性能上限高 | 构建、ABI、调试成本高 | 否 |
| 10bit EGL + Main10 | 真 HDR，无色带 | 部分机型不支持 | 是 |
| 8bit + tone map | 兼容性最好 | HDR 丢失 | 仅回退 |
| MediaMuxer 封装 | 系统 API，简单 | 写不了 mdcv/clli | 是（HLG） |
| 自定义 muxer | 可写 HDR10 元数据 | 工作量大 | 后续 |

为什么这样做：

```text
HLG 不需要静态元数据，MediaMuxer 足以保住 HDR；
10bit 与 BT2020_HLG 是 HDR 的硬条件，不能省；
设备差异用能力探测 + 显式回退处理，避免输出“假 HDR”。
```

当前方案的代价：

```text
HDR10 源只能转 SDR；Dolby Vision 不支持；4K HLG 受设备解码能力限制。
```

后续可替换点：

```text
导出侧换自定义 muxer 写 mdcv/clli；预览侧换 HDR 直显策略；性能侧引入 native 逐帧处理。
```

---

# 二、源码地址

GitHub 仓库：https://github.com/Yang-never/VideoEditor
