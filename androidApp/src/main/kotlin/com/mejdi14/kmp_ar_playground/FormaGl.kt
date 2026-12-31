package com.mejdi14.kmp_ar_playground

import android.content.res.AssetManager
import android.opengl.GLES30.*
import android.opengl.Matrix
import android.os.SystemClock
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.max
import kotlin.math.sin

/** All names belong to one non-preserved EGL context and die together on pause or context loss. */
internal class FormaGl(assets: AssetManager) {
    private val preview = program(FormaShaders.PREVIEW_VERTEX, FormaShaders.PREVIEW_FRAGMENT)
    private val crop = glGetUniformLocation(preview, "crop")
    private val turns = glGetUniformLocation(preview, "turns")
    private val stride = glGetUniformLocation(preview, "stride")
    private val textures = IntArray(3)
    private val widths = IntArray(3)
    private var imageHeight = 0

    private val shadow = program(FormaShaders.SHADOW_VERTEX, FormaShaders.SHADOW_FRAGMENT)
    private val clip = glGetUniformLocation(shadow, "clip")
    private val radius = glGetUniformLocation(shadow, "radius")
    private val boardClip = FloatArray(16)
    private val model = program(FormaShaders.MODEL_VERTEX, FormaShaders.MODEL_FRAGMENT)
    private val projection = glGetUniformLocation(model, "projection")
    private val modelToCamera = glGetUniformLocation(model, "modelToCamera")
    private val meshes = FormaCatalog.products
        .filter { it.id != "island" }
        .associate { it.id to ProductMesh(assets, it.id) }
    private val island = IslandScene(assets)
    private var camera: FormaCamera? = null
    private var display = -1
    private var pose: FormaPose? = null

    init {
        glUseProgram(preview)
        glGenTextures(3, textures, 0)
        glPixelStorei(GL_UNPACK_ALIGNMENT, 1)
        listOf("luma", "cb", "cr").forEachIndexed { index, name ->
            glUniform1i(glGetUniformLocation(preview, name), index)
            glActiveTexture(GL_TEXTURE0 + index)
            glBindTexture(GL_TEXTURE_2D, textures[index])
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR)
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR)
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE)
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE)
        }
        check(glGetError() == GL_NO_ERROR) { "Unable to initialize the Forma scene" }
    }

    fun resetPreview() {
        camera = null
        pose = null
    }

    private fun upload(frame: FormaCapture.Frame) {
        val image = frame.image
        val planes = image.planes
        glUseProgram(preview)
        glUniform1i(stride, planes[1].pixelStride)
        for (i in 0..2) {
            val divisor = if (i == 0) 1 else 2
            val plane = planes[i]
            // For interleaved U/V, upload each plane through its last actual sample. Do not
            // assume padding after the last row, or which component comes first in memory.
            val width = (image.width / divisor - 1) * plane.pixelStride + 1
            val height = image.height / divisor
            glActiveTexture(GL_TEXTURE0 + i)
            glPixelStorei(GL_UNPACK_ROW_LENGTH, plane.rowStride)
            if (widths[i] != width || imageHeight != image.height) {
                glTexImage2D(GL_TEXTURE_2D, 0, GL_R8, width, height, 0, GL_RED, GL_UNSIGNED_BYTE, null)
                widths[i] = width
            }
            glTexSubImage2D(GL_TEXTURE_2D, 0, 0, 0, width, height, GL_RED, GL_UNSIGNED_BYTE, plane.buffer)
        }
        glPixelStorei(GL_UNPACK_ROW_LENGTH, 0)
        imageHeight = image.height
        camera = frame.camera
        pose = frame.pose
        display = frame.displayDegrees
    }

    fun draw(capture: FormaCapture, width: Int, height: Int): FormaProduct? {
        capture.consume(::upload)
        val lens = camera?.takeIf { display == capture.displayDegrees } ?: return null
        val rotated = lens.rotationDegrees % 180 != 0
        val w = if (rotated) lens.height else lens.width
        val h = if (rotated) lens.width else lens.height
        val scale = max(width.toFloat() / w, height.toFloat() / h)
        glUseProgram(preview)
        glUniform2f(crop, width / (scale * w), height / (scale * h))
        glUniform1i(turns, lens.rotationDegrees / 90)
        glDrawArrays(GL_TRIANGLES, 0, 3)

        val tracked = pose?.takeIf { it.isFresh(SystemClock.elapsedRealtime()) } ?: return null
        val p = tracked.camera.projection(width, height, zeroToOneDepth = false) ?: return null
        Matrix.multiplyMM(boardClip, 0, p, 0, tracked.boardToCamera, 0)
        glUseProgram(shadow)
        glUniformMatrix4fv(clip, 1, false, boardClip, 0)
        glUniform1f(radius, tracked.product.shadowRadius)
        glEnable(GL_BLEND)
        glBlendFunc(GL_SRC_ALPHA, GL_ONE_MINUS_SRC_ALPHA)
        glDrawArrays(GL_TRIANGLE_STRIP, 0, 4)
        glDisable(GL_BLEND)

        glEnable(GL_DEPTH_TEST)
        glEnable(GL_CULL_FACE)
        try {
            if (tracked.product.id == "island") {
                island.draw(p, tracked.modelToCamera)
            } else {
                glUseProgram(model)
                glUniformMatrix4fv(projection, 1, false, p, 0)
                glUniformMatrix4fv(modelToCamera, 1, false, tracked.modelToCamera, 0)
                meshes.getValue(tracked.product.id).draw()
            }
        } finally {
            glDisable(GL_CULL_FACE)
            glDisable(GL_DEPTH_TEST)
        }
        return tracked.product
    }
}

private class IslandScene(assets: AssetManager) {
    private val shader = program(FormaIslandShaders.VERTEX, FormaIslandShaders.FRAGMENT)
    private val projection = glGetUniformLocation(shader, "projection")
    private val modelToCamera = glGetUniformLocation(shader, "modelToCamera")
    private val part = glGetUniformLocation(shader, "part")
    private val time = glGetUniformLocation(shader, "time")
    private val boatPose = glGetUniformLocation(shader, "boatPose")
    private val land = ProductMesh(assets, "island")
    private val boat = ProductMesh(assets, "island_boat")
    private val water = ProductMesh(assets, "island_water")
    private val glass = ProductMesh(assets, "island_glass")
    private val pose = FloatArray(16)
    private val start = SystemClock.elapsedRealtimeNanos()

    fun draw(p: FloatArray, transform: FloatArray) {
        val seconds = (SystemClock.elapsedRealtimeNanos() - start) * 1e-9
        val f = 30.0 * seconds
        val bob = 0.018 * sin(f * 0.071) + 0.007 * sin(f * 0.19 + 1.3)
        val yaw = -0.209439516 + 0.03 * sin(f * 0.021)
        val pitch = 0.02 * sin(f * 0.083 + 2.1)
        val roll = 0.03 + 0.035 * sin(f * 0.055 + 0.7)
        // In the exported Y-up frame, Blender's ZYX rotation becomes Y, -Z, X.
        Matrix.setIdentityM(pose, 0)
        Matrix.translateM(pose, 0, 3.25f, (bob - 0.16).toFloat(), 0.45f)
        Matrix.rotateM(pose, 0, Math.toDegrees(yaw).toFloat(), 0f, 1f, 0f)
        Matrix.rotateM(pose, 0, Math.toDegrees(-pitch).toFloat(), 0f, 0f, 1f)
        Matrix.rotateM(pose, 0, Math.toDegrees(roll).toFloat(), 1f, 0f, 0f)

        glUseProgram(shader)
        glUniformMatrix4fv(projection, 1, false, p, 0)
        glUniformMatrix4fv(modelToCamera, 1, false, transform, 0)
        glUniformMatrix4fv(boatPose, 1, false, pose, 0)
        glUniform1f(time, seconds.toFloat())
        glUniform1i(part, FormaIslandShaders.LAND)
        land.draw()
        glUniform1i(part, FormaIslandShaders.BOAT)
        boat.draw()

        // Test against opaque geometry. Keep the camera composite opaque under translucent layers.
        glDepthMask(false)
        glEnable(GL_BLEND)
        glBlendFuncSeparate(GL_SRC_ALPHA, GL_ONE_MINUS_SRC_ALPHA, GL_ONE, GL_ONE_MINUS_SRC_ALPHA)
        try {
            glUniform1i(part, FormaIslandShaders.WATER)
            water.draw()
            glUniform1i(part, FormaIslandShaders.GLASS)
            glass.draw()
        } finally {
            glDisable(GL_BLEND)
            glDepthMask(true)
        }
    }
}

private class ProductMesh(assets: AssetManager, id: String) {
    private val vao = IntArray(1)
    private val count: Int

    init {
        val bytes = assets.open("forma/forma_$id.mesh").use { it.readBytes() }
        val data = ByteBuffer.allocateDirect(bytes.size).order(ByteOrder.LITTLE_ENDIAN)
        data.put(bytes).rewind()
        require(data.int == 0x314d5246) // FRM1
        val vertices = data.int
        count = data.int
        val stride = data.int
        require(vertices in 1..65536 && count > 0 && count % 3 == 0 && stride == 32)
        require(data.remaining().toLong() == vertices * stride + count * 2L)
        val buffers = IntArray(2)
        glGenVertexArrays(1, vao, 0)
        glBindVertexArray(vao[0])
        glGenBuffers(2, buffers, 0)
        glBindBuffer(GL_ARRAY_BUFFER, buffers[0])
        glBufferData(GL_ARRAY_BUFFER, vertices * stride, data, GL_STATIC_DRAW)
        glVertexAttribPointer(0, 3, GL_FLOAT, false, stride, 0)
        glVertexAttribPointer(1, 3, GL_FLOAT, false, stride, 12)
        glVertexAttribPointer(2, 4, GL_UNSIGNED_BYTE, true, stride, 24)
        glVertexAttribPointer(3, 4, GL_UNSIGNED_BYTE, true, stride, 28)
        for (attribute in 0..3) glEnableVertexAttribArray(attribute)
        data.position(16 + vertices * stride)
        glBindBuffer(GL_ELEMENT_ARRAY_BUFFER, buffers[1])
        glBufferData(GL_ELEMENT_ARRAY_BUFFER, count * 2, data, GL_STATIC_DRAW)
        glBindVertexArray(0)
    }

    fun draw() {
        glBindVertexArray(vao[0])
        glDrawElements(GL_TRIANGLES, count, GL_UNSIGNED_SHORT, 0)
        glBindVertexArray(0)
    }
}
