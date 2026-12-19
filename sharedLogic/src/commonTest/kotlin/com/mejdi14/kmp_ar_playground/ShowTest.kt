package com.mejdi14.kmp_ar_playground

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ShowTest {
    private fun at(time: Double, reduced: Boolean = false) = CharacterAnimation(14).apply {
        style = NightSphereStyle.LIGHT_SHOW
        reducedMotion = reduced
        update(0.0)
        update(time)
    }

    private fun CharacterAnimation.values() = listOf(
        emission, yaw, pitch, roll, arch, leftOpen, rightOpen, eyeOpacity, visor, streaks, forms,
        spinRadians, driftSeconds, red, green, blue, monochrome,
    )

    @Test
    fun posesBeatsAndSpillCues() {
        assertEquals(0f, at(0.0).emission)
        assertEquals(1f, at(0.5).emission)
        assertEquals(0f, at(8.99).visor)
        assertEquals(1f, at(11.0).visor)
        assertTrue(at(13.0).yaw > 0.8f)
        assertTrue(at(19.0).yaw < -1.45f)
        assertTrue(at(25.0).leftOpen < 0.3f && at(25.0).roll < -0.15f)
        assertTrue(at(28.0).spinRadians > 2 * at(27.0).spinRadians)
        assertEquals(1f, at(28.0).streaks)
        assertEquals(1f, at(29.5).streaks)
        assertEquals(0f, at(31.0).streaks)
        for (t in listOf(31.0, 35.0, 39.0, 43.0, 50.0)) {
            assertEquals(1f, at(t).forms)
            assertEquals(if (t in 35.0..43.0) 1f else 0f, at(t).monochrome)
        }
        assertTrue(at(35.0).blue > at(35.0).green && at(35.0).green > 0.5f)
        assertEquals(DisplayPalette.VIOLET.red, at(39.0).red)
        assertEquals(DisplayPalette.AMBER.blue, at(43.0).blue)
        assertEquals(0.5f, at(54.0).forms)
        assertEquals(0f, at(54.0).eyeOpacity)
        assertEquals(1f, at(55.1).eyeOpacity)
        assertEquals(0f, at(55.0).forms)
        assertTrue(at(59.0).emission in 0.5f..0.9f)
        assertEquals(0f, at(59.99).emission)
    }

    @Test
    fun cadenceLoopsPauseAndModes() {
        for (reduced in listOf(false, true)) {
            val show = at(0.0, reduced)
            for (frame in 1..60 * 60) {
                if (frame % 11 == 5) continue
                val time = frame / 60.0
                show.update(time)
                if (reduced) {
                    assertEquals(0f, show.streaks)
                    assertEquals(0f, show.spinRadians)
                    assertTrue(show.yaw in -0.16f..0.16f)
                }
                if (frame % 15 == 0) {
                    val reference = at(time, reduced).values()
                    assertEquals(reference, show.values())
                    assertEquals(reference, at(time + 120.0, reduced).values())
                }
                for (value in listOf(show.emission, show.visor, show.streaks, show.forms,
                        show.red, show.green, show.blue, show.monochrome)) {
                    assertTrue(value in 0f..1f)
                }
            }
        }
        val show = at(39.0)
        val paused = show.values()
        show.pause()
        show.update(80.0)
        show.resume()
        show.update(90.0)
        assertEquals(paused, show.values())
        show.update(94.0)
        assertEquals(at(43.0).values(), show.values())
        show.restart()
        assertEquals(at(0.0).values(), show.values())
        show.style = NightSphereStyle.BLUE_CHARACTER
        show.update(100.0)
        show.update(139.0)
        assertEquals(0f, show.forms)
        assertEquals(1f, show.emission)
        assertEquals(DisplayPalette.BLUE.red, show.red)
    }
}
