package com.mejdi14.kmp_ar_playground

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class CharacterAnimationTest {
    private fun at(time: Double, seed: Int = 14) = CharacterAnimation(seed).apply {
        update(0.0)
        update(time)
    }

    private fun CharacterAnimation.values() = listOf(emission, yaw, pitch, roll, leftOpen, rightOpen, arch)

    @Test
    fun wakeAnticipationDartHoldAndExpressions() {
        assertEquals(0f, at(0.0).emission)
        assertEquals(0.5f, at(0.24).emission, 1e-6f)
        assertTrue(at(0.24).leftOpen > at(0.24).rightOpen)
        val start = at(0.48)
        assertEquals(1f, start.emission)
        assertEquals(1f, start.leftOpen)
        assertEquals(1f, start.rightOpen)
        assertTrue(at(1.13).yaw > start.yaw)
        assertTrue(at(1.39).yaw < -0.45f)
        assertTrue(at(1.52).leftOpen < at(1.52).rightOpen)
        assertEquals(0f, at(1.56).rightOpen)
        assertEquals(at(1.56).yaw, at(2.12).yaw)
        assertTrue(at(2.24).yaw - at(2.12).yaw > 0.12f)
        assertEquals(1f, at(3.35).arch)
        assertEquals(0f, at(3.35).leftOpen)
        assertTrue(at(5.2).leftOpen in 0.2f..0.35f && at(5.2).roll > 0.1f)
        assertTrue(at(6.7).yaw > 1.3f)
        assertTrue(at(8.82).leftOpen > at(8.82).rightOpen)
        assertNotEquals(at(6.7).yaw, at(6.7, seed = 15).yaw)
    }

    @Test
    fun frameCadenceAndDroppedFramesDoNotChangePose() {
        for (rate in listOf(24, 30, 60, 120)) {
            val animation = CharacterAnimation(14)
            animation.update(1024.0)
            for (frame in 1..36 * rate) {
                if (frame % 11 == 3) continue
                val elapsed = frame.toDouble() / rate
                animation.update(1024.0 + elapsed)
                val expected = at(elapsed).values()
                animation.values().forEachIndexed { index, value ->
                    assertEquals(expected[index], value, 1e-5f)
                }
                assertTrue(animation.leftOpen in 0f..1f && animation.rightOpen in 0f..1f)
            }
        }
    }

    @Test
    fun loopHasNoSecondWakeOrDiscontinuity() {
        for (loop in 1..5) {
            val t = loop * 12.0
            assertEquals(1f, at(t).emission)
            val before = at(t - 0.0001).values()
            at(t + 0.0001).values().forEachIndexed { i, value ->
                assertEquals(before[i], value, 0.00001f)
            }
            assertEquals(at(1.52).values(), at(t + 1.52).values())
        }
    }

    @Test
    fun pauseResumeAndRestartUseFrameTime() {
        val animation = at(3.25)
        val held = animation.values()
        for (time in listOf(-1.0, 3.25, 2.0, Double.NaN, Double.POSITIVE_INFINITY)) {
            animation.update(time)
            assertEquals(held, animation.values())
        }
        animation.pause()
        animation.update(99.0)
        animation.resume()
        animation.update(100.0)
        assertEquals(held, animation.values())
        animation.resume()
        animation.update(100.75)
        assertEquals(at(4.0).values(), animation.values())
        animation.restart()
        animation.update(110.0)
        assertEquals(at(0.0).values(), animation.values())
        animation.update(110.75)
        assertEquals(at(0.75).values(), animation.values())
    }
}
