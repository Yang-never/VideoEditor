# VideoEditor SDK：HDR + LivePhoto 编辑 / 预览 / 导出

> 分支：`video+livephoto`（从 `video+hdr` 拉出）  
> 工程：app + video-editor-sdk；MVI 命令驱动；预览/导出 OpenGL ES + MediaCodec

## 1. 能力范围

| 能力 | 实现 |
|---|---|
| HDR 识别 | SDR / HLG / HDR10 / DV 分类，HLG 10bit 直通 |
| 普通视频 | 播放、暂停、静音、循环、trim、Seek、导出 |
| LivePhoto 解析 | JPEG + 追加 MP4；XMP Container 读取 video 长度/封面 PTS |
| LivePhoto 编辑 | 复用 VideoEditor 播放/暂停/静音/trim/Seek |
| 换封面 | 新增封面选区框；长按显示“设置封面”；当前帧设为封面，Seek 限制在 trim 内 |
| LivePhoto 导出 | 导出 MP4（HDR 保留），取/复用封面，写 XMP，追加 MP4，落 MediaStore |
| HDR 封面 | HDR 源 + API 34+：10bit 帧 + gain map → Ultra HDR JPEG；否则回退 SDR |
| 失败回退 | HDR 编码失败自动 SDR；解析失败清理缓存并提示 |

不做：

```text
多 Clip 拼接
LivePhoto 内变速（因此不涉及插帧/抽帧）
HEIC MotionPhoto
```

## 2. LivePhoto 格式

```text
JPEG 主图 + EXIF + ICC + XMP
  + 追加 MP4（video/mp4 / MotionPhoto）
```

解析目标：

```text
JPEG 主图（Exif / ICC / XMP）
追加 MP4（video/mp4 / MotionPhoto）
封面 PTS 由 XMP 提供
```

解析入口：

```text
LivePhotoParser.parse(context, uri)
  → 复制原 JPEG 到 cache
  → 解析 APP1 XMP
  → 计算 videoOffset = fileSize - Item:Length
  → 拆出 primaryFile / videoFile
```

## 3. 组件结构

```text
app/
├── MainActivity.kt                 # 视频/实况照片入口
├── PreviewActivity.kt              # 预览 + 封面选区 + 导出
└── ui/LivePhotoCoverView.kt        # 长按设置封面的选区框

video-editor-sdk/
├── core/                           # EditorState / TimeRange / HdrInfo
├── editor/VideoEditor.kt           # 原 MVI 门面，未改动
├── preview/                        # 解码 / EGL / TextureRenderer
├── exporting/VideoExporter.kt      # 新增 exportToFile()
└── livephoto/
    ├── LivePhotoParser.kt          # XMP / JPEG / MP4 拆解与 XMP 注入
    ├── LiveImporter.kt             # LivePhoto 导入/编辑状态
    └── LivePhotoExporter.kt        # 视频导出 + 封面 + 封装
```

`VideoEditor` 的 MVI 状态机不变；LivePhoto 通过 `LiveImporter`
组合现有播放/裁剪能力，属于外层扩展，低耦合。

## 4. 换封面流程

```text
缩略图轨道
封面选区框（跟随 seek，框内显示当前帧）
  长按 → 显示“设置封面”
  点击 → LiveImporter.setCover(positionUs.coerceIn(trim.startUs, trim.endUs))
```

Seek 游标被限制在黄色 trim 区间内，不能在区间外设置封面。
调整 trim 时不会主动移动 Seek 游标；只有游标落在新 trim 外才夹到边界。
播放循环也以 trim 区间为准：到 trim.end 回到 trim.start，不回到 0。

导出时：

```text
coverChanged = false 且封面在 trim 内 → 复用原 JPEG 主图（保留原始 EXIF/ICC）
否则 → 从导出视频取当前帧
  HDR + API 34+ → 10bit 帧 + gain map → Ultra HDR JPEG
  其他 → JPEG 95
```

## 5. 导出流程

```text
1. VideoExporter.exportToFile(temp.mp4, trim, mute)
     HLG 源 → HEVC Main10 + 10bit EGL → HLG
2. 取封面 / 复用原封面
3. 生成 XMP：
     coverPts = coverPositionUs - trimStartUs
     videoLength = temp.mp4.length
     ResetCover = 1
     Edit = 1
4. 旧 XMP APP1 替换为新 XMP
5. JPEG + MP4 追加
6. MediaStore.Images 插入
```

## 6. 关键结论

```text
LivePhoto 编辑不涉及插帧/抽帧：
  视频段是普通 30fps 视频
  只做 trim/封面替换
  没有变速和帧率转换
  → 不需要 native SO / RIFE / 光流
```

只有未来给 LivePhoto 增加慢动作，才需要复用慢动作分支的插帧/抽帧能力。

## 7. 构建

```powershell
cd <repo>
.\gradlew.bat :app:assembleDebug :video-editor-sdk:testDebugUnitTest --console=plain
```
