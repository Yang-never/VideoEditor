# VideoEditor SDK：HLG HDR + LUT 滤镜

> 分支：`video+filter`（从 `video+hdr` 拉出）  
> 工程形态：app + video-editor-sdk；命令驱动 MVI；纯应用层 OpenGL ES，无 native SO

在 `video+hdr` 的 HDR 导入 / 预览 / 导出能力上，增加 **基于 LUT 图的视频滤镜**：
8 个滤镜、预览切换、最多 4 层叠加、封面缩略图、重置、带滤镜导出；HDR 元数据保持不变。

## 1. 范围

| 做 | 不做 |
|---|---|
| 8 个 LUT 滤镜（33×33×33） | 动态写 shader 的滤镜 |
| 滤镜预览 / 切换 / 叠加 / 重置 | 实时滤镜缩略图 |
| 封面图 + 单滤镜缩略图 | 画幅裁剪 / 旋转 |
| 带滤镜的 HDR 导出 | HDR10 静态元数据 / Dolby Vision |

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

## 3. 多滤镜叠加：单 Pass 多 LUT 链

不是乒乓 FBO，也不是 CPU 预合成，而是 **单 Pass + 4 个 LUT 采样槽**：

```text
源纹理 → LUT0(按强度 mix) → LUT1 → LUT2 → LUT3 → 输出
```

- 原因：HDR 中间 FBO 需要 10bit/16F，乒乓会增加 2 次离屏渲染与格式适配；
- 4 个槽位足够覆盖常用叠加，且预览与导出共用同一条 shader；
- 滤镜以资源 + `FilterId` 动态插拔，增删滤镜只改 LUT 资源与枚举，不改 shader；
- 超过 4 层由 `FilterState.MAX_LAYERS` 限制并在 UI 提示。

## 4. 工程结构

```text
app/
├── MainActivity.kt
└── PreviewActivity.kt       # 滤镜条 / 缩略图 / 重置 / 导出
video-editor-sdk/
├── core/                    # EditorState / EditorCommand / FilterState
├── editor/VideoEditor.kt    # MVI 门面
├── filter/                  # LutData / LutRepository / LutComposer / LutTexture / 缩略图
├── preview/                 # EglCore / TextureRenderer（LUT 链）/ PreviewPipeline
├── exporting/               # VideoExporter（带滤镜 HLG 导出）
└── assets/luts/             # 8 张 LUT 图
```

## 5. 关键实现

| 能力 | 实现 |
|---|---|
| 滤镜预览 | `TextureRenderer` 单 pass 采样 4 个 LUT，按 intensity 混合 |
| 滤镜切换 | MVI `FilterToggled`；状态变化后重传 LUT 纹理 |
| 多滤镜叠加 | `FilterState.layers` 顺序链；渲染器 `setLuts()` |
| 滤镜缩略图 | 封面帧 + 单滤镜 CPU 查表（`DefaultFilterThumbnailEngine`） |
| 重置 | `FiltersReset` 清空栈，shader `uLutCount=0` |
| 导出 | `ExportConfig.filters` → `VideoExporter` 上传 LUT 链后重编码 |

## 6. 构建

```powershell
cd E:\VideoPreview-filter
.\gradlew.bat :app:assembleDebug :video-editor-sdk:testDebugUnitTest --console=plain
```
