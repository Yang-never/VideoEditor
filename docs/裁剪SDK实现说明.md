# 在 video+clip 上动态扩展裁剪能力

## 1. 动态扩展点

没有改写原 `video+clip` 的播放/导出流程，只在三个位置增加扩展：

```text
EditorCommand
  增加 PreviewTransformChanged 瞬时命令

PreviewEngine / PreviewPipeline / TextureRenderer
  增加 transform 输入

ExportConfig
  增加 transform 输出
```

播放、暂停、循环、精确 Seek、导出仍然通过 `VideoEditor` 的同步命令链路执行。

## 2. 裁剪 SDK

新增：

```text
video-editor-crop/src/main/java/com/videopreview/crop/CropTransformSdk.kt
```

提供：

```kotlin
buildCropMatrix(l, t, r, b)
buildCropScreenMatrix(base, contentRect, cropRect)
compose(base, crop)
```

裁剪 SDK 不持有裁剪 Rect，也不依赖 Android View。

裁剪区域由接入工程 `TransformCropView` 持有。

## 3. 预览层

```text
previewContainer
  videoViewport（整个预览区）
    SurfaceView（match_parent）
    TransformCropView（match_parent）
```

整个预览区都是 SurfaceView 的显示区域，`SurfaceView` 和裁剪框使用同一个 viewport：

```text
视频按原始比例居中
裁剪框覆盖同一区域
裁剪框向内留 12dp 初始边距
```

## 4. 裁剪交互

```text
裁剪框四角拖动
  -> moveCrop
  -> CropTransformSdk.buildCropScreenMatrix
  -> TextureRenderer 实时纹理缩放
```

松手后裁剪框恢复整屏，纹理保持裁剪后的比例。

单指/双指/旋转/镜像/重置都使用 `ValueAnimator` 或 `Camera` 动画。

## 5. 时间轴

黄色区间为有效播放区间：

```text
SeekTo / ScrubTo clamp 到 trim
播放从 trim.start 开始
到达 trim.end 后循环或暂停
```

缩略图轨道：

```text
游标 clamp 到黄色 selectionStart..selectionEnd
```

## 6. 导出

裁剪后预览矩阵通过：

```text
ExportConfig.transform
  -> VideoExporter
  -> TextureRenderer
  -> MediaMuxer
```

真机导出验证文件：

```text
VideoPreview_20261207_211354.mp4
```

导出内容为裁剪框选中的纹理。

## 7. 测试

```text
CropTransformSdkTest
VideoEditorTest.seekIsClampedToTrimRange
VideoEditorTest.playStartsFromTrimStartWhenOutsideRange
```

构建：

```text
:app:assembleDebug
:video-editor-sdk:testDebugUnitTest
:video-editor-sdk:assembleRelease
```

## 8. 验证结果

真机：

```text
Infinix X6878 / Android 17
```

已验证：

- 裁剪框完整显示、四角可拖动
- 向内拖动裁剪框时纹理实时放大
- 应用裁剪后纹理保持裁剪结果
- 裁剪导出文件内容为选中纹理
- 水平旋转、镜像、重置
- 游标限制在黄色区间
- 播放到黄色终点后循环
- 精确 Seek clamp 到 trim

截图证据：

```text
verify_final_init.png   初始裁剪框
verify_rot.png          水平旋转
verify_mirror2.png      镜像
crop_applied2.png       裁剪后纹理
export_crop_view.png    裁剪导出
trim_play1.png          黄色区间播放
trim_play2.png          黄色区间循环
```

双指缩放使用 Android  instrumentation 构造双指 MotionEvent 验证：

```text
:app:connectedDebugAndroidTest
Starting 1 tests on Infinix X6878 - 17
BUILD SUCCESSFUL
```

## 9. 职责归属

```text
接入工程：
  TransformCropView   裁剪框 / 手势 / 动画 / cropRect（app 私有）
  PreviewActivity     组件编排

SDK：
  video-editor-crop   独立裁剪依赖，包名 com.videopreview.crop
  CropTransformSdk    纯矩阵计算，不持有 Rect
  VideoEditor         命令 / 状态
  TextureRenderer     消费最终矩阵
```

接入工程不直接碰 GL；SDK 不持有裁剪框和动画状态。
`video-editor-sdk` 不再保留空的 `com.videopreview.sdk.crop` 包，
避免同一职责出现两个包名。

## 10. 镜像翻转

镜像翻转是**预览后置变换**，不修改 `screenMatrix`：

```text
preview = postTransform * TextureRenderer.rotation * screenMatrix
```

- 裁剪框、`cropRect`、`displayRotation` 不动；
- `Camera.rotateY(0..180)` 产生近大远小透视；
- 结束后后置矩阵固定为屏幕水平镜像；
- 导出只对最终 NDC 的 x 取反，不改变裁剪框、宽高比和输出分辨率；
- 拖动/双指缩放会把屏幕 x 先按镜像取反，再映射回纹理坐标；
- 镜像后屏幕裁剪框本身不镜像，框内对应的基础纹理区域是
  `D^-1 * M * D * cropRect`，提交裁剪和导出都使用这个区域；
- 提交裁剪围绕该基础区域中心缩放/平移，避免回弹到反方向内容。

因此旋转、裁剪、镜像可以独立组合，导出始终以裁剪框内容为准。

## 11. 裁剪遮罩

遮罩不使用 `mapRect` 的轴对齐包围盒，而是：

```text
遮罩 = 整个预览区 Path
     - displayMatrix 映射后的裁剪框四角 Path
```

使用 `EVEN_ODD` 一次填充，保证旋转、镜像、裁剪框贴边时，
裁剪框之外的整个预览区都只覆盖一层透明遮罩。
拖动裁剪框时不再额外叠加第二层 dim。