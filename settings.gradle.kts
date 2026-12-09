// 每个功能分支都只有 :app，功能代码全部放在 app 模块里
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
include(":video-codec-ffmpeg")
include(":video-editor-crop")