package com.videopreview.sdk.plugin

/** 所有可替换组件的插件标记。 */
interface EditorPlugin {
    val id: String
}

/**
 * 简单显式注册表，不使用反射扫描。
 *
 * 对 AAR / R8 更安全，也避免 Application 初始化顺序问题。
 */
class EditorPluginRegistry {

    private val plugins = LinkedHashMap<String, EditorPlugin>()

    @Synchronized
    fun register(plugin: EditorPlugin) {
        plugins[plugin.id] = plugin
    }

    @Synchronized
    fun unregister(id: String): EditorPlugin? = plugins.remove(id)

    @Synchronized
    fun <T : EditorPlugin> get(id: String, type: Class<T>): T? {
        val plugin = plugins[id] ?: return null
        return if (type.isInstance(plugin)) type.cast(plugin) else null
    }

    @Synchronized
    fun all(): List<EditorPlugin> = plugins.values.toList()
}