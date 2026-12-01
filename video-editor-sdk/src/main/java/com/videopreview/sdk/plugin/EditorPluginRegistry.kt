package com.videopreview.sdk.plugin

/** 组件能力，用于按能力查找，不绑定具体实现。 */
enum class EditorCapability {
    IMPORT,
    PREVIEW,
    THUMBNAIL,
    EXPORT,
    TRIM,
    IMAGE,
    LIVE_PHOTO,
    FILTER,
    ADJUSTMENT,
    TRANSFORM,
    MASK,
    CAPTURE,
}

/** 所有可替换组件的插件标记。 */
interface EditorPlugin {
    val id: String
    val capabilities: Set<EditorCapability>
        get() = emptySet()
}

/**
 * 显式注册表，不使用反射扫描。
 *
 * 同一 id 后注册者覆盖前者；默认组件与宿主扩展走同一条注册路径。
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
    fun <T : EditorPlugin> find(type: Class<T>, id: String? = null): T? {
        if (id != null) {
            return get(id, type)
        }
        return plugins.values.firstOrNull { type.isInstance(it) }?.let(type::cast)
    }

    @Synchronized
    fun <T : EditorPlugin> all(type: Class<T>): List<T> =
        plugins.values.filterIsInstance(type)

    @Synchronized
    fun byCapability(capability: EditorCapability): List<EditorPlugin> =
        plugins.values.filter { capability in it.capabilities }

    @Synchronized
    fun all(): List<EditorPlugin> = plugins.values.toList()
}