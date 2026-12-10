// :app 负责接入与 UI；:video-editor-sdk 负责预览/导出；:video-editor-crop 是独立裁剪 SDK 依赖
pluginManagement {
    repositories { google(); mavenCentral(); gradlePluginPortal() }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.PREFER_SETTINGS)
    repositories { google(); mavenCentral() }
}
rootProject.name = "VideoPreview"
include(":app")
include(":video-editor-sdk")
include(":video-editor-crop")