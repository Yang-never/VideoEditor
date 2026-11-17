# VideoPreview（音画同步 + 视频缩略图）

> 分支：`videoThumbnail`，基于 `video+audio+preview`
>
> 模块：只有 `app`；音画同步、缩略图轨道代码全部在 `app/src/main` 下。
>
> 每个功能分支都只改 `app`，不新增模块。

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

底部：ThumbnailLoader → 正方形 centerCrop 缩略图 → ThumbnailTrackView + 游标
```

音画同步：

- 以 `AudioTrack.playbackHeadPosition` 作为主时钟；
- 视频帧的 PTS 等到音频播放头到达后再 `releaseOutputBuffer`；
- 音频循环/seek 时 `generation + 1` 并记录 `seekTargetUs`，视频到同一目标；
- 没有音频轨时回退系统墙钟 PTS 节流；
- 暂停/恢复同时作用于 `AudioTrack` 和视频解码线程。

## 功能

- Photo Picker 选视频，无需存储权限；
- 视频：硬解优先、ES3 + VAO、原始比例完整居中，不裁剪不拉伸；
- 音频：AAC/MP3/Opus 等，`AudioTrack` 流式播放；
- 音画同步：音频主时钟；
- 导入后默认暂停，首帧显示、缩略图后台加载，游标不动；
- 底部正方形缩略图轨道：动态张数、centerCrop、点击吸附、拖动 seek；
- 播放/暂停、循环开/关、重播；
- 顶部信息条显示视频与音频信息。

## 工程结构

```
VideoPreview
├── settings.gradle.kts          # 只有 :app
├── build.gradle.kts
├── gradle.properties
└── app
    ├── build.gradle.kts         # applicationId com.transsion.videopreview
    └── src/main
        ├── AndroidManifest.xml
        ├── java/com/transsion/videopreview
        │   ├── MainActivity.kt
        │   ├── PreviewActivity.kt
        │   ├── PreviewPipeline.kt
        │   ├── gl/EglCore.kt
        │   ├── gl/TextureRenderer.kt
        │   ├── ui
        │   │   └── ThumbnailTrackView.kt
        │   └── media
        │       ├── AudioInfo.kt
        │       ├── AudioPlayer.kt
        │       ├── PlaybackClock.kt
        │       ├── ThumbnailLoader.kt
        │       ├── VideoDecoder.kt
        │       └── VideoInfo.kt
        └── res
            ├── layout/activity_main.xml
            ├── layout/activity_preview.xml
            └── values/{strings,colors,themes,dimens}.xml
```

## 构建

```powershell
cd E:\VideoPreview
& "C:\Users\yang.guo\.gradle\wrapper\dists\gradle-8.2-bin\bbg7u40eoinfdyxsxr3z4i7ta\gradle-8.2\bin\gradle.bat" :app:assembleDebug --no-daemon --console=plain
```

产物：

```
app\build\outputs\apk\debug\app-debug.apk
```

安装：

```powershell
& "C:\Program Files\ADB\adb.exe" install -r -t `
  app\build\outputs\apk\debug\app-debug.apk
```

## 线程

| 线程 | 负责 |
|---|---|
| 主线程 | UI、按钮、游标 vsync 刷新、Surface 生命周期 |
| `VideoPreviewRender` | EGL/GL、`updateTexImage`、`drawFrame`、`swapBuffers` |
| `VideoDecoder` | 视频 dequeue/queue、精确 seek、等音频时钟 |
| `AudioPlayer` | 音频 dequeue/queue、`AudioTrack.write`、seek |
| `thumbnail` | `ThumbnailLoader` 单线程取帧，不参与播放 |

## 已知边界

- 没有音频焦点/ducking 处理；
- 没有精确的音频时钟漂移校正；
- 音频输出格式变化只记录日志；
- 缩略图最多 20 张，长视频按时间间隔抽帧；
- Seek 会从前一个同步帧解码并丢帧到目标，GOP 很长时首帧会略慢；
- 4K 软解可能低于实时帧率。