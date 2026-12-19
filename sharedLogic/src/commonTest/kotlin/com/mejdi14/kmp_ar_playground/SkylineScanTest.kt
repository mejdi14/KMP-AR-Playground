package com.mejdi14.kmp_ar_playground

import kotlin.test.*

class SkylineScanTest {
    private fun camera(x: Double = 0.0) = PlacementCamera.create(
        WorldPoint.create(x, 0.0, 0.0)!!, 0.0, 0.0, 0.0, 1.0,
        1000.0, 1000.0, 2.0, 2.0, 0.0, 0.0, .5, 3000.0,
    )!!

    private fun skyline(offset: Int = 0, count: Int = 3) = ByteArray(160 * 160) {
        val x = it % 160
        val y = it / 160
        val i = (x + 1) / 54
        if (i < count && x % 54 in 13..38 && y >= 80 + offset + i * 6)
            (if (x % 5 < 2 && (y - offset) % 6 < 3) 120 else 40).toByte() else 10
    }

    private fun SkylineScan.complete(image: ByteArray, prior: ByteArray = image): ScanFrame {
        advance(camera(), 0.0, false, prior)
        advance(camera(), 4.6, false, image)
        return advance(camera(), 5.6, false, null)
    }

    @Test
    fun rejectsWeakSparseChangedAndStaleImages() {
        for (image in listOf(ByteArray(25600), skyline(count = 2), ByteArray(25600) { (it * 127).toByte() })) {
            assertEquals(ScanPhase.WEAK, SkylineScan().complete(image).phase)
        }
        assertEquals(ScanPhase.WEAK, SkylineScan().complete(skyline(), skyline(23)).phase)
        val scan = SkylineScan()
        scan.advance(camera(), 0.0, false, skyline())
        scan.advance(camera(), 1.0, false, skyline())
        assertEquals(ScanPhase.WEAK, scan.advance(camera(), 5.0, false, null).phase)
    }

    @Test
    fun reducedMotionKeepsAllThreeTargetsAndSkipsTheSweepAndGrowth() {
        for (i in 0..2) {
            val scan = SkylineScan()
            scan.advance(camera(), 0.0, true, skyline())
            val frame = scan.advance(camera(), .81, true, skyline())
            assertEquals(ScanPhase.CHOOSING, frame.phase)
            val u = frame.uniforms
            assertEquals(0f, u[4])
            val j = 8 + 4 * i
            val choice = assertNotNull(scan.choose(frame, u[j].toDouble(), u[j+1].toDouble(), 1.0))
            assertEquals(u[j].toDouble(), camera().project(choice.center)!!.xPixels, .01)
            assertEquals(ScanPhase.FINISHED, scan.advance(camera(), 1.0, true, null).phase)
        }
    }

    @Test
    fun followsFeaturesAndLocksTheDisplayedRay() {
        val scan = SkylineScan()
        val frame = scan.complete(skyline())
        assertEquals(ScanPhase.CHOOSING, frame.phase)
        val shifted = SkylineScan().complete(skyline(15))
        val moved = scan.advance(camera(2.0), 5.7, false, null)
        for (j in listOf(8, 12, 16)) {
            assertTrue(moved.uniforms[j] < frame.uniforms[j])
            assertEquals(93.75f, shifted.uniforms[j + 1] - frame.uniforms[j + 1], 3f)
            if (j > 8) assertTrue(frame.uniforms[j] - frame.uniforms[j - 4] > 250)
        }
        val x = frame.uniforms[12].toDouble()
        val y = frame.uniforms[13].toDouble()
        assertNull(scan.choose(shifted, x, y, 6.0))
        assertNull(scan.choose(frame, 0.0, 0.0, 6.0))
        val lock = assertNotNull(scan.choose(frame, x, y - frame.uniforms[14] - 67, 6.0))
        assertNull(scan.choose(frame, x, y, 6.0))
        val early = scan.advance(camera(), 6.1, false, null)
        val reveal = scan.advance(camera(), 8.0, false, null)
        assertFalse(early.showBuilding)
        assertTrue(reveal.showBuilding)
        assertTrue(reveal.uniforms[14] > early.uniforms[14])
        assertEquals(camera().project(lock.center)!!.xPixels, reveal.uniforms[12].toDouble(), .01)
        assertEquals(ScanPhase.FINISHED, scan.advance(camera(), 10.0, false, null).phase)
    }
}
