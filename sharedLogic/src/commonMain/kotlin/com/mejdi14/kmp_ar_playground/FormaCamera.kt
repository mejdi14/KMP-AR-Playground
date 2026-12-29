package com.mejdi14.kmp_ar_playground

import kotlin.math.max
import kotlin.math.sqrt

/**
 * Intrinsics in pixels of the raw, unmirrored rear-camera luma plane, before
 * cropping or rotating. (0,0) is its upper left corner, pixel centers are at
 * half integers. [rotationDegrees] rotates that plane clockwise to the display
 * (0, 90, 180 or 270). Use 0 for an already display-oriented image.
 *
 * The tracker returns a display-oriented right-handed camera pose, +X right,
 * +Y up, looking down -Z. Depth is -Z. Before rotation and cropping the pixel
 * projection is (cx + fx * X / depth, cy - fy * Y / depth).
 */
class FormaCamera(
    val width: Int,
    val height: Int,
    val fx: Double,
    val fy: Double,
    val cx: Double,
    val cy: Double,
    val rotationDegrees: Int,
) {
    companion object {
        /** Fallback for an uncalibrated frame, assuming 60° along the longer axis. */
        fun approximate(width: Int, height: Int, rotationDegrees: Int): FormaCamera {
            val focal = max(width, height) * sqrt(3.0) / 2
            return FormaCamera(width, height, focal, focal, width * 0.5, height * 0.5, rotationDegrees)
        }
    }

    internal val valid: Boolean
        get() = width in 32..16384 && height in 32..16384 &&
            rotationDegrees in 0..270 && rotationDegrees % 90 == 0 &&
            cx in 0.0..width.toDouble() && cy in 0.0..height.toDouble() &&
            fx in 1.0..1e7 && fy in 1.0..1e7

    private val swapAxes = rotationDegrees == 90 || rotationDegrees == 270
    internal val displayFx = if (swapAxes) fy else fx
    internal val displayFy = if (swapAxes) fx else fy

    // Rotate only the detected rays, never the entire image.
    internal fun ray(point: FormaPoint): FormaPoint {
        val x = (point.x - cx) / fx
        val y = (cy - point.y) / fy
        return when (rotationDegrees) {
            90 -> FormaPoint(y, -x)
            180 -> FormaPoint(-x, -y)
            270 -> FormaPoint(-y, x)
            else -> FormaPoint(x, y)
        }
    }

    /**
     * Column-major 4×4 perspective for a centered aspect-fill preview of the
     * oriented image. Multiply projection * modelToCamera * localPosition.
     * Use [zeroToOneDepth] for Metal, false for OpenGL. Clip distances are
     * 0.01 and 100 photo widths. Invalid calibration or viewport returns null.
     */
    fun projection(viewWidth: Int, viewHeight: Int, zeroToOneDepth: Boolean): FloatArray? {
        if (!valid || viewWidth <= 0 || viewHeight <= 0) return null
        val w = if (swapAxes) height else width
        val h = if (swapAxes) width else height
        val scale = max(viewWidth.toDouble() / w, viewHeight.toDouble() / h)
        val center = ray(FormaPoint(width * 0.5, height * 0.5))
        val p00 = 2 * displayFx * scale / viewWidth
        val p11 = 2 * displayFy * scale / viewHeight
        val near = 0.01
        val far = 100.0
        val p22 = -(if (zeroToOneDepth) far else far + near) / (far - near)
        val p23 = -near * far * (if (zeroToOneDepth) 1 else 2) / (far - near)
        return floatArrayOf(
            p00.toFloat(), 0f, 0f, 0f,
            0f, p11.toFloat(), 0f, 0f,
            (p00 * center.x).toFloat(), (p11 * center.y).toFloat(), p22.toFloat(), -1f,
            0f, 0f, p23.toFloat(), 0f,
        )
    }
}
