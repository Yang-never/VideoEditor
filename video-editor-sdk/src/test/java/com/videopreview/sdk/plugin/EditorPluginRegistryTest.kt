package com.videopreview.sdk.plugin

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class EditorPluginRegistryTest {

    @Test
    fun registersFindsAndRemovesByType() {
        val registry = EditorPluginRegistry()
        val preview = FakePlugin("preview", setOf(EditorCapability.PREVIEW))
        val filter = FakePlugin("filter", setOf(EditorCapability.FILTER))

        registry.register(preview)
        registry.register(filter)

        assertSame(preview, registry.find(FakePlugin::class.java, "preview"))
        assertSame(preview, registry.find(FakePlugin::class.java))
        assertEquals(2, registry.all(FakePlugin::class.java).size)

        assertSame(filter, registry.unregister("filter"))
        assertNull(registry.find(FakePlugin::class.java, "filter"))
    }

    @Test
    fun findsByCapability() {
        val registry = EditorPluginRegistry()
        registry.register(FakePlugin("preview", setOf(EditorCapability.PREVIEW)))
        registry.register(FakePlugin("filter", setOf(EditorCapability.FILTER)))
        registry.register(
            FakePlugin("both", setOf(EditorCapability.FILTER, EditorCapability.CAPTURE))
        )

        assertEquals(
            listOf("filter", "both"),
            registry.byCapability(EditorCapability.FILTER).map { it.id },
        )
        assertEquals(
            listOf("both"),
            registry.byCapability(EditorCapability.CAPTURE).map { it.id },
        )
        assertTrue(registry.byCapability(EditorCapability.MASK).isEmpty())
    }

    private class FakePlugin(
        override val id: String,
        override val capabilities: Set<EditorCapability>,
    ) : EditorPlugin
}