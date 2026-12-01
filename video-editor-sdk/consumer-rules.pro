# SDK 公开 API 由 app 直接引用，默认不额外 keep。
# 如果宿主开启 minify，保留公开模型与默认插件入口。
-keep public class com.videopreview.sdk.core.** { public *; }
-keep public interface com.videopreview.sdk.plugin.** { *; }
-keep public interface com.videopreview.sdk.render.** { *; }
-keep public interface com.videopreview.sdk.capture.** { *; }
-keep public class com.videopreview.sdk.editor.VideoEditor { public *; }
-keep public class com.videopreview.sdk.preview.DefaultPreviewEngine { public *; }
-keep public class com.videopreview.sdk.exporting.DefaultExportEngine { public *; }
-keep public class com.videopreview.sdk.thumbnail.DefaultThumbnailEngine { public *; }