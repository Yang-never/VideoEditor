# VideoEditor

Android 视频编辑 Demo / SDK，基于 Kotlin、MediaExtractor、MediaCodec、EGL/GLES、MediaMuxer，实现从视频预览、音画同步、缩略图、裁剪到多段视频合成的完整链路。

仓库以分支形式保留各阶段实现，默认分支为 `video+composition`。

## 分支与功能

| 分支 | 功能 |
|---|---|
| `video+preview` | MediaExtractor + MediaCodec + SurfaceView + 自建 EGL/GLES 视频预览 |
| `video+audio+preview` | 在视频预览基础上加入音频轨、AudioTrack 播放与音画同步 |
| `videoThumbnail` | 视频缩略图时间轴、拖动 Seek、精确预览 |
| `videoexport` | 视频重新编码导出，支持静音导出 |
| `video+clip` | 收拢为单一 `VideoEditor` 同步命令式 MVI SDK，支持单视频裁剪 |
| `video+composition` | 两个视频导入、缩略图横向浏览、两段完整视频硬切合成、MediaStore 发布 |

## 技术栈

```text
Kotlin
MediaExtractor
MediaCodec
EGL / OpenGL ES
AudioTrack
MediaMuxer
MediaStore
```

## 工程结构

```text
app/                    UI、Activity、缩略图 View
video-editor-sdk/       预览、缩略图、导入、导出、合成 SDK
```

## 当前分支重点

`video+composition`：

- Photo Picker 最多选择两个视频
- 两个缩略图在同一行，可横向滚动
- 两段完整视频硬切合成
- 一个 VideoEncoder + 一个 AAC Encoder + 一个 MediaMuxer
- 不同画幅使用 GL letterbox
- 输出 MP4 发布到 MediaStore

## 构建

```bash
./gradlew :app:assembleDebug
./gradlew :video-editor-sdk:testDebugUnitTest
./gradlew :video-editor-sdk:assembleRelease
```

## 说明

本仓库用于技术演示与实现记录。不同分支对应不同功能阶段，建议切换到对应分支查看完整实现。