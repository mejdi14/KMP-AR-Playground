package com.mejdi14.kmp_ar_playground

import android.content.res.AssetManager
import android.opengl.GLES30.*
import android.opengl.Matrix
import android.os.SystemClock
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.max

internal data class FormaTracking(val product: FormaProduct, val markerCount: Int, val canHideCodes: Boolean)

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
    private val meshes = FormaCatalog.products.associate { it.id to ProductMesh(assets, it.id) }
    private var camera: FormaCamera? = null
    private var display = -1
    private var frameMillis = -1L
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
        frameMillis = frame.timestampMillis
        display = frame.displayDegrees
    }

    fun draw(capture: FormaCapture, selection: FormaCapture.Selection, width: Int, height: Int): FormaTracking? {
        capture.consume(selection, ::upload)
        val lens = camera?.takeIf { display == capture.displayDegrees } ?: return null
        val rotated = lens.rotationDegrees % 180 != 0
        val w = if (rotated) lens.height else lens.width
        val h = if (rotated) lens.width else lens.height
        val scale = max(width.toFloat() / w, height.toFloat() / h)
        glUseProgram(preview)
        glUniform2f(crop, width / (scale * w), height / (scale * h))
        glUniform1i(turns, lens.rotationDegrees / 90)
        glDrawArrays(GL_TRIANGLES, 0, 3)

        val now = SystemClock.elapsedRealtime()
        val tracked = pose?.takeIf { it.isFresh(now) } ?: return null
        val p = tracked.camera.projection(width, height, zeroToOneDepth = false) ?: return null
        Matrix.multiplyMM(boardClip, 0, p, 0, tracked.boardToCamera, 0)
        glUseProgram(shadow)
        glUniformMatrix4fv(clip, 1, false, boardClip, 0)
        glUniform1f(radius, if (tracked.product.id == "cove") 0.44f else 0.30f)
        glEnable(GL_BLEND)
        glBlendFunc(GL_SRC_ALPHA, GL_ONE_MINUS_SRC_ALPHA)
        glDrawArrays(GL_TRIANGLE_STRIP, 0, 4)
        glDisable(GL_BLEND)

        glUseProgram(model)
        glUniformMatrix4fv(projection, 1, false, p, 0)
        glUniformMatrix4fv(modelToCamera, 1, false, tracked.modelToCamera, 0)
        glEnable(GL_DEPTH_TEST)
        glEnable(GL_CULL_FACE)
        meshes.getValue(tracked.product.id).draw()
        glDisable(GL_CULL_FACE)
        glDisable(GL_DEPTH_TEST)
        return FormaTracking(tracked.product, tracked.markerCount, tracked.canHideCodes(frameMillis, now))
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
