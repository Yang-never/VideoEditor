# VideoPreview（音画同步版）

> 分支：`video+audio+preview`  
> 模块：只有 `audiopreview`；原来的无声 `app` 模块只在 `videopreview` 分支保留。

一个用底层链路实现的有声视频预览 Demo：

```
Photo Picker 选视频
      ↓ content:// URI
MediaExtractor（视频轨 + 音频轨）
      ↓
MediaCodec（视频解码 → Surface ①）  MediaCodec（音频解码 → PCM）
      ↓                                   ↓
SurfaceTexture → ES3 + VAO 绘制        AudioTrack
      ↓                                   ↓
Surface ② → SurfaceFlinger             扬声器
      ↓
屏幕
```

音画同步：

- 以 `AudioTrack.playbackHeadPosition` 作为主时钟；
- 视频帧的 PTS 等到音频播放头到达后再 `releaseOutputBuffer`；
- 音频循环时 `generation + 1`，视频检测到后 `seek 0`；
- 没有音频轨时回退系统墙钟 PTS 节流；
- 暂停/恢复同时作用于 `AudioTrack` 和视频解码线程。

## 功能

- Photo Picker 选视频，无需存储权限；
- 视频：硬解优先、ES3 + VAO、原始比例完整居中，不裁剪不拉伸；
- 音频：AAC/MP3/Opus 等，`AudioTrack` 流式播放；
- 音画同步：音频主时钟；
- 播放/暂停、循环开/关、重播；
- 顶部信息条显示视频与音频信息。

## 工程结构

```
VideoPreview
├── settings.gradle.kts          # 只有 :audiopreview
├── build.gradle.kts
├── gradle.properties
└── audiopreview
    ├── build.gradle.kts         # applicationId com.transsion.audiopreview
    └── src/main
        ├── AndroidManifest.xml
        ├── java/com/transsion/audiopreview
        │   ├── MainActivity.kt
        │   ├── PreviewActivity.kt
        │   ├── PreviewPipeline.kt
        │   ├── gl/EglCore.kt
        │   ├── gl/TextureRenderer.kt
        │   └── media
        │       ├── AudioInfo.kt
        │       ├── AudioPlayer.kt
        │       ├── PlaybackClock.kt
        │       ├── VideoDecoder.kt
        │       └── VideoInfo.kt
        └── res
            ├── layout/activity_main.xml
            ├── layout/activity_preview.xml
            └── values/{strings,colors,themes}.xml
```

## 构建

```powershell
cd E:\VideoPreview
& "C:\Users\yang.guo\.gradle\wrapper\dists\gradle-8.2-bin\bbg7u40eoinfdyxsxr3z4i7ta\gradle-8.2\bin\gradle.bat" :audiopreview:assembleDebug --no-daemon --console=plain
```

产物：

```
audiopreview\build\outputs\apk\debug\audiopreview-debug.apk
```

安装：

```powershell
& "C:\Program Files\ADB\adb.exe" install -r -t `
  audiopreview\build\outputs\apk\debug\audiopreview-debug.apk
```

## 线程

| 线程 | 负责 |
|---|---|
| 主线程 | UI、按钮、Surface 生命周期 |
| `VideoPreviewRender` | EGL/GL、`updateTexImage`、`drawFrame`、`swapBuffers` |
| `VideoDecoder` | 视频 dequeue/queue、等音频时钟 |
| `AudioPlayer` | 音频 dequeue/queue、`AudioTrack.write` |

## 已知边界

- 没有音频焦点/ ducking 处理；
- 没有精确的音频时钟漂移校正；
- 音频输出格式变化只记录日志；
- 没有进度条/手势 seek；
- 4K 软解可能低于实时帧率。