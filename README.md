# VideoPreview —— MediaExtractor + MediaCodec + SurfaceView（自建 EGL/GLES）视频预览 Demo

一个**单模块、Kotlin、XML 布局（无 Compose）**的 Android 演示工程，用最底层的一条链路做视频预览：

```
Photo Picker 选视频
      ↓ content:// URI
MediaExtractor（选视频轨）
      ↓ MediaFormat（MIME / 宽高 / rotation / 时长）
MediaCodec 解码器（零拷贝直写 Surface）
      ↓ 压缩数据 → 解码 → Output Surface
SurfaceTexture（GL_TEXTURE_EXTERNAL_OES）
      ↓ updateTexImage + getTransformMatrix
OpenGL ES（VBO + ES3 着色器）→ EGLSurface
      ↓ eglSwapBuffers
SurfaceView 显示
```

> 本 demo **只做视频预览，不解码音频**；也**不做导出/转码**。
>
> **当前简化版说明（以此为准）**：已移除 FIT / CROP 切换，画面固定按视频原始宽高比
> **完整、居中、不裁剪、不拉伸**；`EglCore` 只创建 OpenGL ES 3.0 上下文，不再做 ES2 回退；
> `TextureRenderer` 使用 VAO + VBO。
> README 下面涉及 FIT/CROP/ES2 的段落属于早期版本记录，源码以当前 Kotlin 文件为准。

---

## 1. 工程结构

```
E:\VideoPreview
├── settings.gradle.kts                 # 单模块 :app，仓库与 E:\EditDemo\Videodemo 一致
├── build.gradle.kts                    # AGP 8.2.0 + Kotlin 1.9.22（与参考工程完全一致，复用本机缓存）
├── gradle.properties                   # AndroidX / JVM 参数
├── local.properties                    # sdk.dir=D:\AndroidSDK
├── .gitignore
├── README.md
└── app
    ├── build.gradle.kts                # compileSdk 34 / minSdk 24 / targetSdk 34，依赖仅 3 个
    ├── proguard-rules.pro
    └── src/main
        ├── AndroidManifest.xml         # 无任何存储权限；hardwareAccelerated=true；两个 Activity
        ├── res
        │   ├── layout/activity_main.xml
        │   ├── layout/activity_preview.xml
        │   └── values/{strings.xml, colors.xml, themes.xml}
        └── java/com/transsion/videopreview
            ├── MainActivity.kt         # Photo Picker 选视频 → 跳预览
            ├── PreviewActivity.kt      # 预览页 UI + 生命周期 → 转发给 Pipeline
            ├── PreviewPipeline.kt      # 渲染线程、Surface 生命周期、EGL+Renderer+Decoder 串联
            ├── gl/EglCore.kt           # EGL14 封装：ES3 单上下文、1×1 pbuffer
            ├── gl/TextureRenderer.kt   # OES 纹理、SurfaceTexture、ES3 Shader、VAO+VBO、居中显示、UV 旋转
            └── media
                ├── VideoDecoder.kt     # MediaExtractor + MediaCodec 解码循环（独立线程）
                └── VideoInfo.kt        # 静态视频信息（mime/宽高/rotation/时长/解码器名）
```

包结构：`com.transsion.videopreview` / `.gl` / `.media`，与需求一致。

---

## 2. 构建

项目自带 Gradle Wrapper（Gradle 8.11.1，`distributionUrl` 指向内网镜像，本机已缓存，无需联网下载）：

```powershell
cd E:\VideoPreview
.\gradlew.bat :app:assembleDebug --console=plain
```

> **不要用 Gradle 9.x 构建本工程**：AGP 8.2.0 会在 `beforeResolve` 里给 `debugCompileClasspath`
> 补依赖约束，而 Gradle 9 已禁止「configuration 解析后再改依赖」，会抛
> `Cannot mutate the dependencies of configuration ':app:debugCompileClasspath' after the configuration was resolved`。

产物：

```
E:\VideoPreview\app\build\outputs\apk\debug\app-debug.apk
```

工具链（全部沿用本机已缓存版本，避免联网下载失败）：

| 项 | 版本 |
|---|---|
| Gradle | 8.11.1（wrapper，内网镜像；Gradle 9.x 与 AGP 8.2.0 不兼容） |
| AGP | 8.2.0 |
| Kotlin | 1.9.22 |
| JDK | 17（Gradle 8.11.1 同时支持 Studio 自带 JBR 21） |
| compileSdk / targetSdk / minSdk | 34 / 34 / 24 |
| androidx.core:core-ktx | 1.12.0 |
| androidx.appcompat:appcompat | 1.6.1 |
| androidx.activity:activity-ktx | 1.8.2（PickVisualMedia 需要 ≥1.7） |

---

## 3. 运行方式

1. 安装 `app-debug.apk`；
2. 打开「视频预览」；
3. 点「选择视频」→ 系统 Photo Picker（只列视频）→ 选中任意视频；
4. 自动进入预览页：
   - 顶部信息条：`文件名 / MIME / 分辨率 / 旋转 / 时长 / 解码器名`；
   - 底部按钮：`播放|暂停`、`循环：开|关`；
   - 画面按原始宽高比完整居中显示，不裁剪、不拉伸；
5. 旋转屏幕会走 Activity 重建（并未配置 `configChanges`），可验证整条 EGL/解码链路的重建。

---

## 4. 覆盖的能力

### 4.1 选择视频
- `ActivityResultContracts.PickVisualMedia` + `PickVisualMediaRequest(VideoOnly)`，Google 原生 Photo Picker；
- **不需要任何存储权限**（系统进程读媒体库，把 `content://` 的临时读权限授予本应用），Manifest 里没有 `READ_MEDIA_VIDEO` / `READ_EXTERNAL_STORAGE`；
- Activity 1.8.2 的 `PickVisualMedia` 在系统不支持 Photo Picker 时会**自动回退**到 `ACTION_OPEN_DOCUMENT`（即规格里的原生 Intent 备选方案），所以一份代码覆盖 API 24+；
- 选中后把 `content://` URI 字符串 + `displayName` 通过 Intent extra 传进 `PreviewActivity`。

### 4.2 解码（`media/VideoDecoder.kt`）
- `ContentResolver.openAssetFileDescriptor(uri, "r")` → `fd + startOffset + declaredLength` → `MediaExtractor.setDataSource(fd, offset, length)`；任一环节失败回退 `setDataSource(context, uri, null)`；
- 遍历 `trackCount` 按 `KEY_MIME.startsWith("video/")` 选轨（**不写死 `video/avc`**，avc/hevc/vp9/av01 同一链路）；
- `MediaCodecList(MediaCodecList.REGULAR_CODECS).findDecoderForFormat(format)` 选解码器，为 null 时抛「该格式没有可用解码器」；
- `configure(format, inputSurface, null, 0)`：**零拷贝**，解码结果直写 SurfaceTexture 的 Surface；
- 独立解码线程：`dequeueInputBuffer` / `readSampleData` / `queueInputBuffer(pts, flags)` / `advance`；`dequeueOutputBuffer` → `releaseOutputBuffer(idx, true)`；
- `INFO_OUTPUT_FORMAT_CHANGED`：读取真实输出宽高、**crop 区域**（用于计算显示比例，避免 1920×1088 这类对齐导致变形）以及 `KEY_STRIDE` / `KEY_SLICE_HEIGHT`（记录到日志），并回调给渲染器重算比例；
- EOS → 默认**回到 0 循环播放**：`extractor.seekTo(0, SEEK_TO_PREVIOUS_SYNC)` + `codec.flush()` + 重置 `inputDone`；关闭循环则停在最后一帧；
- `pause()/resume()/seekTo(us)`（seek 内部 `codec.flush()`）/`release()`；
- 所有异常通过 `Listener.onDecodeError` 冒到 UI。

### 4.3 渲染（`gl/EglCore.kt` + `gl/TextureRenderer.kt` + `PreviewPipeline.kt`）
- **EGL**：固定 OpenGL ES 3.0（`EGL_OPENGL_ES3_BIT_KHR = 0x40` + `EGL_CONTEXT_CLIENT_VERSION = 3`）；同时创建 **1×1 pbuffer**，保证没有预览窗口时也有 current 上下文；
- **纹理**：`glGenTextures` → `GL_TEXTURE_EXTERNAL_OES` → `SurfaceTexture` → `Surface(inputSurface)`，供 MediaCodec 写入；
- **单套 ES3 着色器**：`#version 300 es` + `GL_OES_EGL_image_external_essl3` + `out vec4` + `texture()`；
- **VAO + VBO**：顶点数据只上传到 VBO；属性指针在初始化时记录进 VAO，每帧只 bind VAO + draw；
- **显示策略**：保持视频原始宽高比，用 `glViewport` 算一个居中的矩形，先清黑再画；**完整显示、不裁剪、不拉伸**；比例按旋转后的宽高计算；
- **rotation**：`MediaFormat.KEY_ROTATION`（缺失时回退 `MediaMetadataRetriever`），归一化到 0/90/180/270；如果 SurfaceTexture 矩阵已经带旋转，就不再在 UV 域重复旋转；
- **每帧顺序**：`eglMakeCurrent(windowSurface)` → `updateTexImage()` → `getTransformMatrix()` → 清黑 → 算居中视口 → 绑 Program/OES 纹理 → 传 `uTextureMatrix/uRotation` → `glDrawArrays(TRIANGLE_STRIP,0,4)` → `eglPresentationTimeANDROID(..., surfaceTexture.timestamp)` → `eglSwapBuffers()`；
- **无窗口也消费帧**：SurfaceView 不在时在 pbuffer 上 `updateTexImage()`，否则 BufferQueue 填满会把解码线程卡死；
- **生命周期**：
  - `surfaceCreated` → 建 EGLWindowSurface + makeCurrent；
  - `surfaceChanged` → 只记录尺寸；真正的居中视口在每帧 `drawFrame()` 里按当前 Surface 尺寸计算；
  - `surfaceDestroyed` → 先 `makeCurrent(pbuffer)` 再 `destroyWindowSurface`；
  - `release()` → 停解码器（生产者）→ 切回 pbuffer → detach/release SurfaceTexture → 销毁窗口面 → 销毁 context。

### 4.4 不同画幅 / 格式
- 固定按视频原始宽高比完整居中显示，不提供 FIT/CROP 切换，不裁剪、不拉伸；
- rotation 90/270 宽高互换后再算比例；
- 未知尺寸先按铺满处理，拿到真实尺寸后重算；
- MIME 动态取自 `KEY_MIME`，解码器硬解优先、软解兜底，失败给可读错误；
- 顶部信息条显示 `mime / 宽×高 / rotation / 时长 / 解码器名`；
- 支持 surface 尺寸变化、Activity 前后台切换（`onStop` 暂停喂帧、`onStart` 恢复）。

### 4.5 线程模型
| 线程 | 负责 |
|---|---|
| 主线程 | UI、SurfaceHolder 回调（只记录状态 + post）、生命周期转发 |
| `VideoPreviewRender`（HandlerThread） | **所有 EGL/GLES 调用**、`updateTexImage`、`eglSwapBuffers`、资源销毁 |
| `VideoDecoder` | MediaExtractor/MediaCodec 的 dequeue/queue 循环 |

EGLContext 与创建它的线程绑定，因此 GL 调用绝不能跨线程。

---

## 5. 已知限制

1. **无音频**：只选视频轨，不解码/播放音频，也没有音画同步逻辑（本 demo 只演示视频预览管线）；
2. **无导出**：不做转码、不写文件、不提供 `MediaMuxer` 路径；
3. **无进度条与手势 seek**：`VideoDecoder.seekTo(us)` 已实现（含 `flush()`），但 UI 上没有时间轴控件去触发；
4. 循环为硬切（EOS → seek 0 → flush），不做无缝循环；
5. 音频/视频轨道混合、HDR、广色域、多视角等不做特殊处理，按系统默认 SDR 输出；
6. 旋转依赖容器元数据（`KEY_ROTATION`），极少数既没有 rotation 元数据也没写在 MP4 box 里的文件可能方向不正确；
7. 首次 `prepare()`（打开数据源 + 选解码器）在渲染线程同步执行，超大文件/慢速 provider 时首帧会稍慢；
8. 因为只有一路 Surface 输出，绝大部分视频走硬件解码器，但软解（`c2.android.*`）同样可用，只是功耗更高。

---

## 6. 代码导读（关键签名）

```kotlin
class EglCore(sharedContext: EGLContext? = null, flags: Int = FLAG_TRY_GLES3) {
    val glVersion: Int                                   // 3 或 2
    fun createWindowSurface(surface: Any): EGLSurface
    fun makeCurrent(surface: EGLSurface)
    fun makeCurrentOffscreen()                           // 1×1 pbuffer
    fun querySurfaceWidth/Height(surface: EGLSurface): Int
    fun setPresentationTime(nsecs: Long)
    fun swapBuffers(): Boolean
    fun releaseSurface(surface: EGLSurface?)
    fun release()
}

class TextureRenderer(eglCore: EglCore) {
    enum class ScaleMode { FIT, CROP }
    val surfaceTexture: SurfaceTexture?
    val inputSurface: Surface?                           // 给 MediaCodec.configure 用
    fun setVideoSize(width: Int, height: Int)
    fun setRotation(degrees: Int)
    fun setScaleMode(mode: ScaleMode) / toggleScaleMode(): ScaleMode
    fun onViewportChanged(width: Int, height: Int)       // surfaceChanged 只走这里
    fun drawFrame(windowSurface: EGLSurface)
    fun consumeFrameOffscreen()                          // 无窗口时消费帧
    fun release()
}

class VideoDecoder(context, uri, outputSurface, listener) {
    interface Listener { onVideoInfo / onOutputFormatChanged / onFirstFrameShown / onDecodeError }
    fun prepare(): VideoInfo
    fun start(); fun pause(); fun resume(); fun seekTo(positionUs: Long); fun release()
    var isLooping: Boolean
}

class PreviewPipeline(context, holder: SurfaceHolder)
        : SurfaceHolder.Callback, SurfaceTexture.OnFrameAvailableListener {
    interface Listener { onVideoInfo / onFirstFrameShown / onScaleModeChanged / onPipelineError }
    fun start(uri: Uri); fun pause(); fun resume(); fun seekTo(us: Long)
    fun toggleScaleMode(): ScaleMode; fun setLooping(enabled: Boolean); fun release()
}
```

---

## 7. 与参考工程的关系

- Gradle/AGP/Kotlin/仓库配置沿用 `E:\EditDemo\Videodemo`（AGP 8.2.0、Kotlin 1.9.22、google()+mavenCentral()）；Gradle 用 wrapper 的 8.11.1（参考工程的 8.2 不认 JDK 21，9.x 又不认 AGP 8.2）；
- 代码**全部重新实现**，没有引用 `E:\EditDemo` 下的任何类或资源；
- 未修改 `E:\Robot` 与 `E:\EditDemo` 中的任何文件。

---

## 修复记录（真机验收阶段发现）

### 1) 画面被"拉伸铺满"（已修）

**现象**：竖拍视频（1920x1080 + rotation=90）在 FIT 模式下横向被拉伸、且几乎铺满整屏。

**根因**：本机（高通 + Adreno）在 MediaCodec 输出到 Surface 时，会把容器旋转角写进
buffer transform，`SurfaceTexture.getTransformMatrix()` **已经包含 90° 旋转**。
渲染器又按 `KEY_ROTATION` 手动旋转 UV，等于旋转做了两次（多转 90°），
同时四边形按"旋转后宽高"缩放，二者不一致 → 看起来就是"拉伸铺满"。

**修法**（TextureRenderer）：
- 每帧从矩阵判定是否已含旋转：`|m[1]| > 0.1 || |m[4]| > 0.1`（sin 分量）；
- 已含旋转 → `uRotation` 传 0（不再叠加）；未含旋转 → 按 metadata 手动旋转（兼容老设备）；
- 宽高比始终按 metadata 的旋转角交换宽高（与谁负责旋转无关）。

**验证**：竖拍 1920x1080@90°、1080p@90°、4K@90° 三种素材，渲染内容比例实测 0.5567
（期望 0.5625，误差 1.03%）；1294x2556@0° 素材正常。

### 2) 播放速度不对（约 6.6 倍速，已修）

**根因**：解码循环 `releaseOutputBuffer(idx, true)` 直接投递，解码多快就播多快（实测 3.49s 素材 0.53s 播完）。

**修法**（VideoDecoder）：按 PTS 节流——记录首帧 PTS 与墙钟，之后每帧等待
`(pts - anchorPts) - elapsed`；seek / 暂停 / 循环时重新锚定；单次睡眠上限 200ms 且可被 release 打断。

**验证**：9.28s 素材两次 EOS 间隔 9.42s。

### 3) 解码器选择（已修）

**根因**：原实现调用 `findDecoderForFormat()` 只是用来打日志，实际用 `createDecoderByType(mime)`，
可能选到软解；4K AVC 就落到了 `c2.android.avc.decoder`。

**修法**：枚举 `MediaCodecList(REGULAR_CODECS).codecInfos`，按"硬解优先 → 软解兜底"构造候选，
用 `createByCodecName()` 真正启用选中的解码器；configure 失败自动尝试下一个。

**验证**：1080p 现已使用硬解 `c2.qti.avc.decoder`；4K（3840x2160）本机扫描不到支持的硬解候选，回退软解并在日志中说明。

### 调试开关

```bash
# 强制覆盖旋转（定位旋转问题）
adb shell am start -n com.transsion.videopreview/.PreviewActivity \
  -a android.intent.action.VIEW -d <content-uri> --grant-read-uri-permission \
  --es extra_video_uri <content-uri> --es force_rotation 0

# 导出一帧参考图（框架按 metadata 旋转，用于比对朝向/比例）
adb shell am start ... --ez dump_ref true
# 产物：/sdcard/Android/data/com.transsion.videopreview/files/ref_frame.png
```
