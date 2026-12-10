# 视频自由裁剪 SDK 动态扩展方案

## 1. 目标

在 `video+clip` 的同步命令式 MVI 架构上增加裁剪能力，不破坏原有：

- 播放 / 暂停
- 循环
- 精确 Seek
- 导出
- 缩略图时间轴
- 黄色导出区间

新增：

- 自由裁剪框
- 裁剪框向内/向外拖动
- 裁剪框拖动时纹理同步缩放
- 单指拖动 + 回弹
- 双指缩放
- 水平旋转
- 镜像翻转
- 重置
- 裁剪后导出以裁剪框内纹理为准
- 所有交互带 ValueAnimator 动画

## 2. 分层

```text
app/
  TransformCropView          裁剪框、手势、动画、矩阵生成
  PreviewActivity            组件编排
  CropRegion                 app 侧裁剪区域数据（不进入 SDK）

video-editor-sdk/
  core/                      命令与状态
  preview/                   SurfaceView / GL 预览
  exporting/                 MP4 编码

video-editor-crop/           独立裁剪依赖
  com.videopreview.crop/     CropTransformSdk，纯矩阵计算，不持有 Rect
```

裁剪框区域由接入工程持有，SDK 只接收归一化参数或最终矩阵。

## 3. 矩阵语义

SDK 消费 content-relative 4x4 NDC 矩阵：

```text
video content NDC (-1..1)
    -> app 传入矩阵
    -> TextureRenderer uTransform
    -> 预览 / 导出
```

裁剪矩阵：

```text
crop = [L,T,R,B] normalized content
x' = (x - (L+R-1)) / (R-L)
y' = (y + (T+B-1)) / (B-T)
```

对应 `CropTransformSdk.buildCropMatrix()`。

## 4. 预览层

```text
previewContainer
  videoViewport（10dp inset，居中）
    SurfaceView           match_parent，upload texture
    TransformCropView     match_parent，覆盖同一矩形
```

关键约束：

- SurfaceView 和裁剪框必须使用同一个 `videoViewport` 矩形；
- 水平旋转时改变 `videoViewport` 宽高比，而不是对矩阵二次旋转；
- 裁剪框初始状态完整包裹视频；
- 视频纹理不能被页面背景覆盖。

## 5. 时间轴约束

黄色区间是导出区间，游标和播放必须落在：

```text
trim.startUs .. trim.endUs
```

SDK 层：

- `SeekTo` / `ScrubTo` clamp 到 trim；
- `TogglePlay` 从 trim.start 开始；
- Position 事件到达 trim.end：
  - 循环开启：seek 回 trim.start；
  - 循环关闭：暂停并停在 trim.end。

UI 层：

- `ThumbnailTrackView` 游标 clamp 到 selectionStart..selectionEnd；
- Activity progress 映射 clamp 到 trim。

## 6. 导出

导出复用同一矩阵：

```text
crop 选中 -> app 生成最终矩阵 -> ExportConfig.transform
-> VideoExporter -> TextureRenderer -> MP4
```

裁剪区域由接入工程持有，SDK 不保存 Rect。

## 7. 动画

- 裁剪框拖动：实时纹理缩放
- 单指松手：越界回弹 ValueAnimator
- 双指缩放：ScaleGesture + 回弹
- 水平旋转：0/90 切换 + 320ms 动画
- 镜像：Camera rotateY + 透视 4x4 + 420ms
- 重置：动画回到初始矩阵和裁剪框

## 8. 当前实现状态

- [x] 从 video+clip 重新拉分支
- [x] 恢复 transform/crop 基础矩阵链路
- [x] SDK 裁剪矩阵工具 `CropTransformSdk`
- [x] 游标 clamp 到黄色区间
- [x] SDK Seek / Scrub clamp 到 trim
- [x] 播放结束按 trim 循环或暂停
- [x] 裁剪框可见并与视频 viewport 一致
- [x] 裁剪框拖动时纹理实时缩放
- [x] 裁剪导出真机验证
- [x] 重置动画
- [ ] 旋转后比例与裁剪框严格对齐
- [ ] 双指缩放回弹真机自检
- [ ] 全量截图自检与最终文档收尾

## 9. 自检清单

```text
1. 播放/暂停不崩溃
2. 游标不越出黄色区间
3. 循环在黄色区间内
4. 精确 seek 不越界
5. 裁剪框内外拖动
6. 纹理跟随裁剪框缩放
7. 单指回弹
8. 双指缩放
9. 水平旋转
10. 镜像
11. 重置
12. 导出内容 = 裁剪框纹理
```