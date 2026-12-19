package com.mejdi14.kmp_ar_playground

import com.google.ar.core.Coordinates2d
import com.google.ar.core.Frame
import com.google.ar.core.exceptions.NotYetAvailableException
import com.google.ar.core.exceptions.ResourceExhaustedException
import java.nio.ByteBuffer

/** The CPU crop and rotation can differ from the external texture. Transform this frame's view. */
internal fun Frame.scanLuma(): ByteArray? {
    val image = try {
        acquireCameraImage()
    } catch (_: NotYetAvailableException) {
        return null
    } catch (_: ResourceExhaustedException) {
        return null
    }
    return image.use {
        val corners = FloatArray(6)
        transformCoordinates2d(
            Coordinates2d.VIEW_NORMALIZED, floatArrayOf(0f, 0f, 1f, 0f, 0f, 1f),
            Coordinates2d.IMAGE_PIXELS, corners,
        )
        val plane = it.planes.first()
        sampleLuma(plane.buffer, plane.rowStride, plane.pixelStride, it.width, it.height, corners)
    }
}

internal fun sampleLuma(
    bytes: ByteBuffer, stride: Int, step: Int, width: Int, height: Int, corners: FloatArray,
): ByteArray {
    val n = SkylineScan.SIDE
    val dx = (corners[2] - corners[0]) / n
    val dy = (corners[3] - corners[1]) / n
    val ex = (corners[4] - corners[0]) / n
    val ey = (corners[5] - corners[1]) / n
    val origin = bytes.position()
    fun read(x: Float, y: Float): Int {
        val offset = x.toInt().coerceIn(0, width - 1) * step + y.toInt().coerceIn(0, height - 1) * stride
        return bytes.get(origin + offset).toInt() and 255
    }
    return ByteArray(n * n) {
        val u = it % n + .25f
        val v = it / n + .25f
        val x = corners[0] + dx * u + ex * v
        val y = corners[1] + dy * u + ey * v
        val sum = read(x, y) + read(x + .5f * dx, y + .5f * dy) + read(x + .5f * ex, y + .5f * ey) +
            read(x + .5f * (dx + ex), y + .5f * (dy + ey))
        (sum / 4).toByte()
    }
}
