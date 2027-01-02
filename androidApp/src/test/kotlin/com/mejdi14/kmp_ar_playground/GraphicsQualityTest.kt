package com.mejdi14.kmp_ar_playground

import kotlin.test.Test
import kotlin.test.assertEquals

class GraphicsQualityTest {
    @Test fun scalesAndLimits() {
        assertEquals(720, GraphicsQuality.PERFORMANCE.size(1080))
        assertEquals(918, GraphicsQuality.BALANCED.size(1080))
        assertEquals(1080, GraphicsQuality.HIGH.size(1080))
        assertEquals(1620, GraphicsQuality.ULTRA.size(1080))
        assertEquals(GraphicsQuality.ULTRA, GraphicsQuality.ULTRA.supported(1440, 3200, 8192))
        assertEquals(GraphicsQuality.HIGH, GraphicsQuality.ULTRA.supported(1440, 3200, 4096))
        assertEquals(GraphicsQuality.HIGH, GraphicsQuality.ULTRA.supported(3840, 2160, 8192))
    }

    @Test fun adaptsOnlyAfterSustainedChanges() {
        val pacing = GraphicsPacing()
        var now = 1L
        var quality = pacing.sample(GraphicsQuality.AUTO, now)
        fun frames(count: Int, interval: Long) {
            repeat(count) {
                now += interval
                quality = pacing.sample(GraphicsQuality.AUTO, now)
            }
        }
        frames(50, 20_000_000)
        assertEquals(GraphicsQuality.HIGH, quality)
        frames(50, 20_000_000)
        assertEquals(GraphicsQuality.BALANCED, quality)
        frames(100, 20_000_000)
        assertEquals(GraphicsQuality.PERFORMANCE, quality)
        frames(600, 16_666_667)
        assertEquals(GraphicsQuality.BALANCED, quality)
        frames(600, 16_666_667)
        assertEquals(GraphicsQuality.HIGH, quality)
        assertEquals(GraphicsQuality.ULTRA, pacing.sample(GraphicsQuality.ULTRA, now + 1_000_000_000))
    }
}
