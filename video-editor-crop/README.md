# video-editor-crop

裁剪能力的独立 SDK 依赖。

## 包名与职责

```text
模块：:video-editor-crop
包名：com.videopreview.crop
入口：CropTransformSdk
```

`CropTransformSdk` 只做纯矩阵计算，不持有 `Rect`、不依赖 Android View、不保存裁剪框状态。

```text
buildCropMatrix       归一化裁剪区 -> 完整内容
buildCropScreenMatrix 裁剪框 + 当前预览矩阵 -> 导出矩阵
buildRotationMatrix   绕中心旋转/缩放
rotatedBounds         旋转后的包围盒
multiplyMatrix        3x3 列主序矩阵乘法
compose               4x4 列主序矩阵乘法
```

## 依赖方向

```text
:app
  ├── implementation(:video-editor-sdk)
  └── implementation(:video-editor-crop)
```

`video-editor-crop` 不反向依赖 `:video-editor-sdk` 或 `:app`。
裁剪框、手势、动画和 `cropRect` 由接入工程的 `TransformCropView` 持有；
SDK 只接收最终矩阵。

## 验证

```text
gradlew :video-editor-crop:testDebugUnitTest
gradlew :app:assembleDebug
```