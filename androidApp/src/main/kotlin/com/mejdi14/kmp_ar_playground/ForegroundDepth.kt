package com.mejdi14.kmp_ar_playground

import android.media.Image
import android.opengl.GLES30.*
import com.google.ar.core.Coordinates2d
import com.google.ar.core.Frame
import com.google.ar.core.exceptions.NotTrackingException
import com.google.ar.core.exceptions.NotYetAvailableException
import com.google.ar.core.exceptions.ResourceExhaustedException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.roundToInt

/** Sample the ARCore quad, including display rotation and crop. Coordinates outside
 * the sensor are unknown, never smear a border sample across the display. */
internal fun samplePlane(bytes: ByteBuffer, stride: Int, step: Int, width: Int, height: Int,
                         uv: FloatArray, w: Int, h: Int, out: IntArray, d16: Boolean): Boolean {
    val n = if (d16) 2 else 1
    val row = (width-1L)*step+n
    if (width <= 0 || height <= 0 || step < n || stride < row ||
        (height-1L)*stride + row > bytes.remaining() || !uv.all { it.isFinite() }) return false
    val base = bytes.position()
    bytes.order(ByteOrder.nativeOrder())
    for (y in 0 until h) {
        val t = (y+.5f)/h
        val left = uv[0] + (uv[4]-uv[0])*t
        val top = uv[1] + (uv[5]-uv[1])*t
        val dx = (uv[2] + (uv[6]-uv[2])*t - left)/w
        val dy = (uv[3] + (uv[7]-uv[3])*t - top)/w
        for (x in 0 until w) {
            val u = left + dx*(x+.5f)
            val v = top + dy*(x+.5f)
            out[y*w+x] = if (u >= 0 && u < 1 && v >= 0 && v < 1) {
                val index = base + (v*height).toInt()*stride + (u*width).toInt()*step
                if (d16) bytes.getShort(index).toInt() and 65535 else bytes.get(index).toInt() and 255
            } else 0
        }
    }
    return true
}

internal class SensorClock {
    var stamp = 0L
    var repeats = 0
    var rejected = 0
    var reason = "none"
    fun check(frame: Long, time: Long, maxAge: Long): Boolean {
        reason = when {
            time <= 0 -> "zero"
            time > frame -> "future"
            time < stamp -> "reversed"
            frame-time > maxAge -> "stale"
            time == stamp -> "repeat"
            else -> "new"
        }
        if (reason == "repeat") repeats++ else if (reason != "new") rejected++
        return reason == "new" || reason == "repeat"
    }
}

// ARCore may timestamp the raw measurement at its original capture and the
// corresponding confidence map at this frame's reprojection. Both must come
// from this very Frame, with identical dimensions and a bounded raw age.
internal fun pairedConfidence(raw: Long, confidence: Long, camera: Long) =
    raw > 0 && camera-raw in 0..120_000_000L && (confidence == raw || confidence == camera)

private class Sensor {
    val clock = SensorClock()
    var time = 0L
    var width = 0
    var height = 0
    var valid = false

    inline fun read(frame: Long, age: Long, uv: FloatArray, grid: ForegroundFusion,
                    data: IntArray, d16: Boolean, acquire: () -> Image) {
        time = 0
        valid = false
        data.fill(0)
        val image = try {
            acquire()
        } catch (_: NotYetAvailableException) {
            return reject("absent")
        } catch (_: NotTrackingException) {
            return reject("tracking")
        } catch (_: ResourceExhaustedException) {
            return reject("busy")
        }
        image.use {
            time = it.timestamp
            width = it.width
            height = it.height
            if (!clock.check(frame, time, age)) return
            val plane = it.planes.firstOrNull() ?: return reject("no plane")
            if (!samplePlane(plane.buffer, plane.rowStride, plane.pixelStride, width, height,
                    uv, grid.w, grid.h, data, d16)) return reject("layout")
            valid = true
            clock.stamp = time
        }
    }

    fun reject(why: String) {
        clock.reason = why
        clock.rejected++
        valid = false
    }

    override fun toString() = "$time ${clock.reason} ×${clock.repeats} !${clock.rejected}"
}

/** EGL-owned. No retained AR images, GL readback, inference queue or per-pulse accumulation. */
internal class ForegroundDepth {
    private val dense = Sensor()
    private val raw = Sensor()
    private val conf = Sensor()
    private val image = Sensor()
    private val imageUv = FloatArray(8)
    private var timestamp = 0L
    private var previousWall = 0L
    private lateinit var grid: ForegroundFusion
    private lateinit var bytes: ByteBuffer
    private val textures = IntArray(2).also { glGenTextures(2, it, 0) }
    private val full = program(NightShaders.QUAD, NightShaders.FOREGROUND)
    private val mesh by lazy { program(SkylineShaders.SPHERE_VERTEX, NightShaders.FOREGROUND) }
    private val overlay by lazy { program(NightShaders.QUAD, NightShaders.DIAGNOSTIC) }
    private var timer = 0
    private var pending = false
    private val result = IntArray(1)
    private var gpu = "n/a"
    private val timerSupported by lazy { glGetString(GL_EXTENSIONS).contains("GL_EXT_disjoint_timer_query") }

    fun reset() {
        if (timestamp == 0L) return
        timestamp = 0L
        if (::grid.isInitialized) grid.reset()
        for (source in listOf(dense, raw, conf, image)) source.clock.stamp = 0L
    }

    private fun bind(index: Int, unit: Int) {
        glActiveTexture(GL_TEXTURE0+unit)
        glBindTexture(GL_TEXTURE_2D, textures[index])
    }

    fun update(frame: Frame, scene: AndroidSkyline, viewport: ArViewport, corners: FloatArray,
               uv: FloatArray, depthSupported: Boolean, debug: OcclusionDiagnostics) {
        val now = frame.timestamp
        if (timestamp == now) return
        val start = System.nanoTime()
        val interval = if (timestamp == 0L) 0L else start-previousWall
        if (interval > FRAME_TIMEOUT_NS || now-timestamp !in 1..FRAME_TIMEOUT_NS) reset()
        previousWall = start
        timestamp = now
        val scale = 160f / maxOf(viewport.width, viewport.height)
        val w = maxOf(16, (viewport.width*scale).roundToInt())
        val h = maxOf(16, (viewport.height*scale).roundToInt())
        if (!::grid.isInitialized || grid.w != w || grid.h != h) {
            grid = ForegroundFusion(w, h)
            bytes = ByteBuffer.allocateDirect(w*h*4)
            for (i in textures.indices) {
                bind(i, 0)
                glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_NEAREST)
                glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_NEAREST)
                glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE)
                glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE)
                glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA8, w, h, 0, GL_RGBA, GL_UNSIGNED_BYTE, null)
            }
        }
        grid.camera.set(scene.view, scene.projection)
        frame.transformCoordinates2d(Coordinates2d.OPENGL_NORMALIZED_DEVICE_COORDINATES, corners,
            Coordinates2d.IMAGE_NORMALIZED, imageUv)
        // Frame.timestamp is the AR clock, not necessarily the camera image clock.
        val capture = frame.androidCameraTimestamp.takeIf { it > 0 } ?: now
        // Some devices provide adjusted frame times. Accept only sub-frame
        // timestamp jitter for the current Y plane, never a previous exposure.
        image.read(capture + 1_000_000L, 2_000_000L, imageUv, grid, grid.luma, false) {
            frame.acquireCameraImage()
        }
        val sensorTime = if (image.valid) image.time else capture
        if (depthSupported) {
            dense.read(sensorTime, 50_000_000L, uv, grid, grid.dense, true) { frame.acquireDepthImage16Bits() }
            raw.read(sensorTime, 120_000_000L, uv, grid, grid.raw, true) { frame.acquireRawDepthImage16Bits() }
            if (raw.valid) {
                conf.read(sensorTime, 120_000_000L, uv, grid, grid.confidence, false) {
                    frame.acquireRawDepthConfidenceImage()
                }
            } else {
                conf.valid = false
                conf.time = 0L
                conf.clock.reason = "no raw"
            }
            if (!raw.valid || !conf.valid || !pairedConfidence(raw.time, conf.time, sensorTime) ||
                raw.width != conf.width || raw.height != conf.height) {
                if (raw.valid && conf.valid) conf.reject("unpaired")
                grid.raw.fill(0)
                grid.confidence.fill(0)
            }
        } else {
            grid.raw.fill(0)
            grid.confidence.fill(0)
            grid.dense.fill(0)
        }
        grid.process(now, image.valid, depthSupported && dense.clock.reason == "new",
            depthSupported && raw.clock.reason == "new" && conf.valid)
        grid.pack(bytes, image.valid)
        bind(0, 0)
        glTexSubImage2D(GL_TEXTURE_2D, 0, 0, 0, w, h, GL_RGBA, GL_UNSIGNED_BYTE, bytes)
        if (debug.mode.value == OcclusionDiagnostics.View.OFF) return
        val cpu = (System.nanoTime()-start)/1000
        bytes.clear()
        var area = 0
        var blocked = 0f
        var supported = 0
        val clip = scene.clip
        val radius = scene.model[5]
        for (i in grid.coverage.indices) {
            val d = grid.dense[i]
            val r = grid.raw[i]
            if (r > 0 && grid.confidence[i] >= 128) supported++
            bytes.put((d/40).coerceIn(0,255).toByte()).put((r/40).coerceIn(0,255).toByte())
                .put(grid.confidence[i].toByte()).put(0)
            val x = ((i%w+.5f)*2/w-1f)*clip[15]-clip[12]
            val y = ((i/w+.5f)*2/h-1f)*clip[15]-clip[13]
            val dx = x / scene.projection[0]
            val dy = y / scene.projection[5]
            if (clip[15] > 0 && dx*dx+dy*dy <= radius*radius && dy >= -.42f*radius) {
                area++
                blocked += grid.coverage[i]
            }
        }
        bytes.flip()
        bind(1, 0)
        glTexSubImage2D(GL_TEXTURE_2D, 0, 0, 0, w, h, GL_RGBA, GL_UNSIGNED_BYTE, bytes)
        val i = h/2*w+w/2
        debug.sensor = "Android $capture • Y $image\nD $dense\nR $raw\nC $conf • raw≥50% $supported"
        debug.probe = "Center D/R mm ${grid.dense[i]}/${grid.raw[i]} C ${grid.confidence[i]} M ${(grid.coverage[i]*100).toInt()}%\n" +
            "rigid ${grid.rigid} motion ${grid.motion} • shell ≈${(blocked*100/maxOf(1,area)).roundToInt()}%"
        debug.timing = "CPU $cpu µs • mask GPU $gpu • Δ ${interval/1_000_000} ms"
    }

    private val edges = FloatArray(6)

    /** A [count] of zero leaves the sphere out. Only things nearer than any building hide anything then. */
    fun draw(scene: AndroidSkyline, viewport: ArViewport, vao: Int, count: Int, diagnostics: Boolean, bar: WindowBar?) {
        edges.fill(0f)
        bar?.project(scene.viewProjection, edges)
        // EXT_disjoint_timer_query, poll availability only. No glFinish or blocking fetch.
        val elapsed = 0x88BF
        val timing = diagnostics && timerSupported
        if (timing) {
            if (timer == 0) {
                glGenQueries(1, result, 0)
                timer = result[0]
            }
            if (pending) {
                glGetQueryObjectuiv(timer, GL_QUERY_RESULT_AVAILABLE, result, 0)
                if (result[0] != 0) {
                    glGetIntegerv(0x8FBB, result, 0)
                    val disjoint = result[0] != 0
                    glGetQueryObjectuiv(timer, GL_QUERY_RESULT, result, 0)
                    gpu = if (disjoint) "disjoint" else "${result[0]/1000} µs"
                    pending = false
                }
            }
            if (!pending) glBeginQuery(elapsed, timer)
        }
        bind(0, 0)
        fun use(shader: Int, exact: Boolean) {
            glUseProgram(shader)
            glUniform3fv(glGetUniformLocation(shader, "leftEdge"), 1, edges, 0)
            glUniform3fv(glGetUniformLocation(shader, "rightEdge"), 1, edges, 3)
            glUniform1i(glGetUniformLocation(shader, "camera"), 1)
            glUniform1i(glGetUniformLocation(shader, "guided"), if (image.valid) 1 else 0)
            glUniform1i(glGetUniformLocation(shader, "surfacePass"), if (exact) 1 else 0)
            glUniform2f(glGetUniformLocation(shader, "pixel"), 1f/viewport.width, 1f/viewport.height)
        }
        use(full, false)
        glDrawArrays(GL_TRIANGLES, 0, 3)
        // Unit mesh (including the projecting lip) fits in a 1.1-radius ball.
        // MAX chooses the nearest surface: smaller virtual Z gives higher visibility.
        if (count > 0 && scene.clip[15] - 1.1f*scene.model[5] < 11f) {
            use(mesh, true)
            glUniformMatrix4fv(glGetUniformLocation(mesh, "clip"), 1, false, scene.clip, 0)
            glBindVertexArray(vao)
            glEnable(GL_CULL_FACE)
            glEnable(GL_BLEND)
            glBlendEquation(GL_MAX)
            glDrawElements(GL_TRIANGLES, count, GL_UNSIGNED_SHORT, 0)
            glBlendEquation(GL_FUNC_ADD)
            glDisable(GL_BLEND)
            glDisable(GL_CULL_FACE)
            glBindVertexArray(0)
        }
        if (timing && !pending) {
            glEndQuery(elapsed)
            pending = true
        }
    }

    fun overlay(view: OcclusionDiagnostics.View) {
        glUseProgram(overlay)
        bind(1, 1)
        glUniform1i(glGetUniformLocation(overlay, "samplesMap"), 1)
        glUniform1i(glGetUniformLocation(overlay, "mask"), 4)
        glUniform1i(glGetUniformLocation(overlay, "layer"), view.ordinal)
        glDrawArrays(GL_TRIANGLES, 0, 3)
    }
}
