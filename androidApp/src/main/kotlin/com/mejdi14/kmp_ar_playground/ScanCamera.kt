package com.mejdi14.kmp_ar_playground

import com.google.ar.core.Frame
import com.google.ar.core.Pose
import com.google.ar.core.exceptions.NotYetAvailableException
import com.google.ar.core.exceptions.ResourceExhaustedException
import java.nio.ByteBuffer
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/** One image to measure, with the lens and pose it was taken with. */
internal class SurveyImage(val luma: ByteArray, val width: Int, val height: Int, val tint: SurveyTint? = null)

/** Looks for buildings away from the render thread, one camera image at a time. Only settled edges survive. */
internal class SurveyFeed {
    private companion object {
        val worker = Executors.newSingleThreadExecutor { Thread(it, "Building survey").apply { isDaemon = true } }
    }

    /** Belongs to the worker while busy, to the render thread otherwise. */
    private val surveyor = SiteSurveyor()
    private val busy = AtomicBoolean()

    /** Ignored while the last image is still being read. The image is copied out only when it adds something. */
    fun offer(camera: PlacementCamera, image: () -> SurveyImage?, found: (SiteSurvey) -> Unit) {
        if (busy.get() || !surveyor.needs(camera)) return
        val view = image() ?: return
        busy.set(true)
        worker.execute {
            try {
                surveyor.survey(view.luma, view.width, view.height, camera, view.tint)
            } finally {
                busy.set(false)
            }?.let(found)
        }
    }
}

// ARCore's usual 640 × 480 image is just fine enough for window rows. Only large images are reduced.
private fun surveyStep(width: Int) = if (width >= 1600) 2 else 1

/** The unrotated sensor camera, in the coordinates of [reference]. */
internal fun Frame.surveyCamera(reference: Pose): PlacementCamera? {
    val lens = camera.imageIntrinsics
    val size = lens.imageDimensions
    return sensorCamera(reference.inverse().compose(camera.pose), lens.focalLength, lens.principalPoint,
        size[0], size[1], surveyStep(size[0]))
}

internal fun sensorCamera(pose: Pose, focal: FloatArray, principal: FloatArray, width: Int, height: Int, step: Int): PlacementCamera? {
    if (!pose.validPose() || width < step || height < step) return null
    val eye = WorldPoint.create(pose.tx().toDouble(), pose.ty().toDouble(), pose.tz().toDouble()) ?: return null
    return PlacementCamera.create(
        eye, pose.qx().toDouble(), pose.qy().toDouble(), pose.qz().toDouble(), pose.qw().toDouble(),
        (width / step).toDouble(), (height / step).toDouble(),
        2.0 * focal[0] / width, 2.0 * focal[1] / height,
        1 - 2.0 * principal[0] / width, 2.0 * principal[1] / height - 1,
        NEAR_METERS.toDouble(), FAR_METERS.toDouble(),
    )
}

internal fun Frame.surveyImage(): SurveyImage? {
    val image = try {
        acquireCameraImage()
    } catch (_: NotYetAvailableException) {
        return null
    } catch (_: ResourceExhaustedException) {
        return null
    }
    return image.use {
        val (y, u, v) = it.planes
        val luma = reducedLuma(y.buffer, y.rowStride, y.pixelStride, it.width, it.height, surveyStep(it.width))
        val tint = packedTint(u.buffer, v.buffer, u.rowStride, u.pixelStride, it.width / 2, it.height / 2)
        SurveyImage(luma.luma, luma.width, luma.height, SurveyTint(tint, it.width / 2, it.height / 2))
    }
}

/** Cb and Cr in turn, without padding. Both planes share one layout in ARCore's YUV_420_888 images. */
internal fun packedTint(u: ByteBuffer, v: ByteBuffer, stride: Int, pixel: Int, width: Int, height: Int): ByteArray {
    val out = ByteArray(2 * width * height)
    val row = ByteArray((width - 1) * pixel + 1)
    for ((offset, plane) in listOf(u, v).withIndex()) {
        val source = plane.duplicate()
        val origin = source.position()
        for (y in 0 until height) {
            source.position(origin + y * stride)
            source.get(row)
            for (x in 0 until width) out[2 * (y * width + x) + offset] = row[x * pixel]
        }
    }
    return out
}

/** Copy without row padding. A [step] of two averages each block of four pixels. */
internal fun reducedLuma(bytes: ByteBuffer, stride: Int, pixel: Int, width: Int, height: Int, step: Int): SurveyImage {
    val w = width / step
    val h = height / step
    val out = ByteArray(w * h)
    val source = bytes.duplicate()
    val origin = source.position()
    val rows = Array(step) { ByteArray((width - 1) * pixel + 1) }
    for (y in 0 until h) {
        for (i in 0 until step) {
            source.position(origin + (y * step + i) * stride)
            source.get(rows[i])
        }
        for (x in 0 until w) {
            out[y * w + x] = if (step == 1) rows[0][x * pixel] else {
                val a = 2 * x * pixel
                val b = a + pixel
                ((rows[0][a].toInt() and 255) + (rows[0][b].toInt() and 255) +
                    (rows[1][a].toInt() and 255) + (rows[1][b].toInt() and 255) + 2 shr 2).toByte()
            }
        }
    }
    return SurveyImage(out, w, h)
}
