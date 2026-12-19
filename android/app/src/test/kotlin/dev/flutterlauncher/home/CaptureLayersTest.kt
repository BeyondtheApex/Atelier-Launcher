package dev.flutterlauncher.home

import dev.flutterlauncher.home.CaptureLayers.Target
import org.junit.Assert.*
import org.junit.Test

class CaptureLayersTest {
    private val home = Target("a", "launcher", true)
    private val paper = Target("b", "wallpaper", true, -32)
    private fun plan(vararg targets: Target, mode: String = "auto", element: Boolean = false) =
        CaptureLayers.select(targets.first(), targets.toList(), mode, element)

    @Test fun followsVisibleLayersRegardlessOfAnchor() {
        assertEquals(CaptureLayers.Plan("composite", "a", "b", -32), plan(paper, home))
        assertEquals("launcher", plan(home).layer)
        assertEquals("launcher", plan(home, paper.copy(visible = false)).layer)
        assertEquals("wallpaper", plan(home.copy(visible = false), paper).layer)
        assertEquals("launcher", plan(home, paper, paper.copy(session = "c")).layer)
    }

    @Test fun isolatedComponentsAndExplicitTargets() {
        assertEquals("b", plan(paper, home, element = true).front)
        assertNull(plan(home, paper, element = true).back)
        assertEquals("b", plan(home, paper, mode = "wallpaper", element = true).front)
        assertEquals("a", plan(paper, home, mode = "launcher").front)
        assertThrows(HostError::class.java) { plan(home, mode = "wallpaper") }
        assertThrows(HostError::class.java) { plan(home, paper, mode = "composite", element = true) }
    }

    @Test fun preservesOpaqueAndBlendsPremultipliedTransparency() {
        val foreground = byteArrayOf(1,2,3,-1, 0,0,0,0, 100,0,0,-128)
        CaptureLayers.blend(foreground, byteArrayOf(4,5,6,-1, 10,20,30,40, 0,100,0,-128))
        assertArrayEquals(byteArrayOf(1,2,3,-1, 10,20,30,40, 100,50,0,-64), foreground)
    }
}
