# VideoEditor SDK：HLG HDR + 单选 LUT 滤镜

> 分支：`video+filter`（从 `video+hdr` 拉出）  
> 工程形态：app + video-editor-sdk；命令驱动 MVI；纯应用层 OpenGL ES，无 native SO

在 `video+hdr` 的 HDR 导入 / 预览 / 导出能力上，增加 **基于 LUT 图的视频滤镜**：
8 个滤镜、单选切换、再次点击取消、封面缩略图、重置、带滤镜导出；HDR 元数据保持不变。

## 1. 范围

| 做 | 不做 |
|---|---|
| 8 个 LUT 滤镜（33×33×33） | 多滤镜叠加 |
| 单滤镜预览 / 切换 / 取消 | 动态写 shader 的滤镜 |
| 封面图 + 单滤镜缩略图 | 实时滤镜缩略图 |
| 带滤镜的 HDR 导出 | 画幅裁剪 / 旋转 |
| 重置清空滤镜 | HDR10 静态元数据 / Dolby Vision |

## 2. 滤镜清单

| 资源 | 名称 | 风格 |
|---|---|---|
| `cinematic.png` | 电影感 | 青影调 + 橙色高光 + S 曲线 |
| `warm.png` | 暖阳 | 暖白平衡 + 柔和对比 |
| `cool.png` | 冷调 | 冷白平衡 + 蓝色暗部 |
| `vintage.png` | 复古 | 褪色 + 棕褐 + 低饱和 |
| `mono.png` | 黑白 | 亮度提取 + 高对比 |
| `vivid.png` | 鲜艳 | 高饱和 + 高对比 |
| `faded.png` | 褪色 | 抬黑 + 低对比 + 粉彩 |
| `night.png` | 夜色 | 冷紫 + 压暗部 + 提亮高光 |

LUT 规格：33×33×33，2D 图集 198×198，6×6 个 33×33 tile；tile 索引 = b，tile 内 x = r，y = g。

## 3. 单选与取消

- 任何时刻最多一个滤镜。
- 点击未选中的滤镜：切换为它。
- 再次点击当前滤镜：取消，回到无滤镜。
- 右侧「重置」：清空当前滤镜。

切换过程使用 **LUT 双缓冲**：新滤镜上传到非活动纹理，上传完成后在渲染线程原子切换 LUT 纹理 ID，并立即用新 LUT 重画上一帧；连续点击会合并为最新状态，避免黑帧或旧滤镜闪一下。

## 4. 工程结构

```text
app/
├── MainActivity.kt
└── PreviewActivity.kt       # 滤镜条 / 缩略图 / 重置 / 导出
video-editor-sdk/
├── core/                    # EditorState / EditorCommand / FilterState
├── editor/VideoEditor.kt    # MVI 门面
├── filter/                  # LutData / LutRepository / LutComposer / LutTexture / 缩略图
├── preview/                 # EglCore / TextureRenderer（单 LUT）/ PreviewPipeline
├── exporting/               # VideoExporter（带滤镜 HLG 导出）
└── assets/luts/             # 8 张 LUT 图
```

## 5. 关键实现

| 能力 | 实现 |
|---|---|
| 滤镜预览 | `TextureRenderer` 单 pass 采样一张 LUT |
| 滤镜切换 | MVI `FilterToggled`；状态变化后重传 LUT 纹理 |
| 再次点击取消 | `FilterState.toggle()` 命中当前滤镜时清空 |
| 滤镜缩略图 | 封面帧 + 单滤镜 CPU 查表（`DefaultFilterThumbnailEngine`） |
| 重置 | `FiltersReset` 清空，shader `uLutEnabled=0` |
| 导出 | `ExportConfig.filters` → `VideoExporter` 上传 LUT 后重编码 |

## 6. 构建

```powershell
cd E:\VideoPreview-filter
.\gradlew.bat :app:assembleDebug :video-editor-sdk:testDebugUnitTest --console=plain
```
