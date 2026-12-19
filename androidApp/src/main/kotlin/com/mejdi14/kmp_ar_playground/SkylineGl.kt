package com.mejdi14.kmp_ar_playground

import android.opengl.GLES11Ext.GL_TEXTURE_EXTERNAL_OES
import android.opengl.GLES30.*
import java.nio.ByteBuffer
import java.nio.ByteOrder

internal object SkylineShaders {
    // ES 1.00 shaders run on ES 3 contexts even without the optional external-image ESSL3 extension.
    const val CAMERA_VERTEX = """attribute vec2 point;
uniform vec4 uvRows[2];
varying highp vec2 uv;
void main() {
    vec2 p = point * 0.5 + 0.5;
    vec4 row = mix(uvRows[0], uvRows[1], p.y);
    uv = mix(row.xy, row.zw, p.x);
    gl_Position = vec4(point, 0., 1.);
}"""
    const val CAMERA_FRAGMENT = """#extension GL_OES_EGL_image_external : require
precision highp float;
varying highp vec2 uv;
uniform samplerExternalOES image;
void main() {
    gl_FragColor = vec4(texture2D(image, uv).rgb, 1.);
}"""
    const val SPHERE_VERTEX = """#version 300 es
layout(location = 0) in vec4 point;
uniform mat4 clip;
out vec4 surface;
void main() {
    surface = point;
    gl_Position = clip * vec4(point.xyz, 1.);
}"""
    const val SPHERE_FRAGMENT = NightShaders.SPHERE
}

internal fun program(vertex: String, fragment: String): Int {
    val result = glCreateProgram()
    val ok = IntArray(1)
    fun attach(type: Int, source: String) {
        val shader = glCreateShader(type)
        glShaderSource(shader, source)
        glCompileShader(shader)
        glGetShaderiv(shader, GL_COMPILE_STATUS, ok, 0)
        check(ok[0] != 0) { glGetShaderInfoLog(shader) }
        glAttachShader(result, shader)
        glDeleteShader(shader)
    }
    attach(GL_VERTEX_SHADER, vertex)
    attach(GL_FRAGMENT_SHADER, fragment)
    glBindAttribLocation(result, 0, "point")
    glLinkProgram(result)
    glGetProgramiv(result, GL_LINK_STATUS, ok, 0)
    check(ok[0] != 0) { glGetProgramInfoLog(result) }
    return result
}

private fun arrayObject(points: FloatArray, size: Int, indices: ShortArray? = null): Int {
    val id = IntArray(1)
    glGenVertexArrays(1, id, 0)
    val vao = id[0]
    glBindVertexArray(vao)
    val bytes = ByteBuffer.allocateDirect(points.size * 4).order(ByteOrder.nativeOrder())
    bytes.asFloatBuffer().put(points)
    glGenBuffers(1, id, 0)
    glBindBuffer(GL_ARRAY_BUFFER, id[0])
    glBufferData(GL_ARRAY_BUFFER, bytes.capacity(), bytes, GL_STATIC_DRAW)
    glVertexAttribPointer(0, size, GL_FLOAT, false, 0, 0)
    glEnableVertexAttribArray(0)
    if (indices != null) {
        val elements = ByteBuffer.allocateDirect(indices.size * 2).order(ByteOrder.nativeOrder())
        elements.asShortBuffer().put(indices)
        glGenBuffers(1, id, 0)
        glBindBuffer(GL_ELEMENT_ARRAY_BUFFER, id[0])
        glBufferData(GL_ELEMENT_ARRAY_BUFFER, elements.capacity(), elements, GL_STATIC_DRAW)
    }
    glBindVertexArray(0)
    glBindBuffer(GL_ARRAY_BUFFER, 0)
    return vao
}

/** Owned by one EGL context. Allocate on the first frame and replace on context loss. */
internal class SkylineGl(scanSource: String) {
    val corners = floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)
    val uv = FloatArray(8)
    val texture: Int
    private val camera = program(SkylineShaders.CAMERA_VERTEX, SkylineShaders.CAMERA_FRAGMENT)
    private val rows = glGetUniformLocation(camera, "uvRows[0]")
    private val quad = arrayObject(corners, 2)
    private val sphere = program(SkylineShaders.SPHERE_VERTEX, SkylineShaders.SPHERE_FRAGMENT)
    private val transform = glGetUniformLocation(sphere, "clip")
    private val face = glGetUniformLocation(sphere, "face")
    private val texel = glGetUniformLocation(sphere, "texel")
    private val sphereRoof = glGetUniformLocation(sphere, "hasRoof")
    private val vectors = listOf("viewer", "material", "eyes", "palette", "layers", "motion")
        .map { glGetUniformLocation(sphere, it) }.toIntArray()
    private val roof = program(NightShaders.ROOF_VERTEX, NightShaders.ROOF)
    private val guide = glGetUniformLocation(roof, "guide")
    private val selected = glGetUniformLocation(roof, "selected")
    private val points = glGetUniformLocation(roof, "corners[0]")
    private val projection = glGetUniformLocation(roof, "clip")
    private val reduce = program(NightShaders.QUAD, NightShaders.REDUCE)
    private val first = glGetUniformLocation(reduce, "first")
    private val composite = program(NightShaders.QUAD, NightShaders.composite(scanSource))
    private val scanData = glGetUniformLocation(composite, "scan[0]")
    private val inactiveScan = FloatArray(60)
    private val optics = glGetUniformLocation(composite, "optics")
    private val tint = glGetUniformLocation(composite, "tint")
    private val compositeRoof = glGetUniformLocation(composite, "hasRoof")
    private val wall = glGetUniformLocation(composite, "wall")
    private val wallResponse = glGetUniformLocation(composite, "wallResponse")
    private val footprint = glGetUniformLocation(composite, "footprint")
    private val road = glGetUniformLocation(composite, "road")
    private val roadResponse = glGetUniformLocation(composite, "roadResponse")
    private val hdr = glGetString(GL_EXTENSIONS).let {
        it.contains("GL_EXT_color_buffer_half_float") || it.contains("GL_EXT_color_buffer_float")
    }
    private var buffers: OpticalTargets? = null
    private val mesh: Int
    private val count: Int

    init {
        for (shader in listOf(sphere, reduce, composite)) {
            glUseProgram(shader)
            glUniform1i(glGetUniformLocation(shader, "lowRange"), if (hdr) 0 else 1)
        }
        listOf("camera", "building", "tight", "wide", "roof").forEachIndexed { index, name ->
            glUniform1i(glGetUniformLocation(composite, name), index)
        }
        glUseProgram(sphere)
        glUniform4fv(glGetUniformLocation(sphere, "seeds[0]"), 96, formSeeds(), 0)
        val data = SphereMesh()
        mesh = arrayObject(data.points, 4, data.indices)
        count = data.indices.size
        val id = IntArray(1)
        glGenTextures(1, id, 0)
        texture = id[0]
        glBindTexture(GL_TEXTURE_EXTERNAL_OES, texture)
        glTexParameteri(GL_TEXTURE_EXTERNAL_OES, GL_TEXTURE_MIN_FILTER, GL_LINEAR)
        glTexParameteri(GL_TEXTURE_EXTERNAL_OES, GL_TEXTURE_MAG_FILTER, GL_LINEAR)
        glTexParameteri(GL_TEXTURE_EXTERNAL_OES, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE)
        glTexParameteri(GL_TEXTURE_EXTERNAL_OES, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE)
        check(glGetError() == GL_NO_ERROR) { "Could not allocate skyline resources" }
    }

    fun background() {
        glDisable(GL_DEPTH_TEST)
        glDisable(GL_BLEND)
        glDisable(GL_CULL_FACE)
        glUseProgram(camera)
        glUniform4fv(rows, 2, uv, 0)
        glActiveTexture(GL_TEXTURE0)
        glBindTexture(GL_TEXTURE_EXTERNAL_OES, texture)
        glBindVertexArray(quad)
        glDrawArrays(GL_TRIANGLE_STRIP, 0, 4)
        glBindVertexArray(0)
    }

    private fun capture(viewport: ArViewport): OpticalTargets {
        val width = viewport.width
        val height = viewport.height
        val previous = buffers
        val targets = if (previous != null && previous.width == width && previous.height == height) {
            previous
        } else {
            previous?.release()
            OpticalTargets(width, height, hdr).also { buffers = it }
        }
        // Render the external image once. ES 3 devices need not support external samplers in ESSL 3.
        targets.camera.bind()
        background()
        return targets
    }

    fun scan(viewport: ArViewport, frame: ScanFrame) {
        val targets = capture(viewport)
        glBindFramebuffer(GL_FRAMEBUFFER, 0)
        glUseProgram(composite)
        targets.camera.sample(0)
        glUniform4fv(scanData, 15, frame.uniforms, 0)
        glDrawArrays(GL_TRIANGLES, 0, 3)
    }

    fun building(scene: AndroidSkyline, viewport: ArViewport, snapshot: AndroidExperienceSnapshot, scan: ScanFrame?) {
        val width = viewport.width
        val height = viewport.height
        val targets = capture(viewport)
        val n = snapshot.roofline.count
        if (n > 0) {
            glUseProgram(roof)
            glUniformMatrix4fv(projection, 1, false, scene.viewProjection, 0)
            glUniform4fv(points, n, scene.corners, 0)
        }
        val hasRoof = if (n > 1) 1 else 0
        val mask = if (n > 1) targets.mask else targets.camera
        if (n > 1) {
            targets.maskSamples.bind()
            glClearColor(1f, 1f, 1f, 1f)
            glClear(GL_COLOR_BUFFER_BIT)
            glUniform1i(guide, 0)
            glDrawArrays(GL_TRIANGLES, 0, (n - 1) * 3)
            glBindFramebuffer(GL_DRAW_FRAMEBUFFER, mask.fbo)
            glBlitFramebuffer(0, 0, width, height, 0, 0, width, height, GL_COLOR_BUFFER_BIT, GL_NEAREST)
        }
        val shell = targets.shell
        shell.bind()
        glClearColor(0f, 0f, 0f, 0f)
        glClear(GL_COLOR_BUFFER_BIT or GL_DEPTH_BUFFER_BIT)
        glClearColor(0f, 0f, 0f, 1f)
        glEnable(GL_CULL_FACE)
        glEnable(GL_DEPTH_TEST)
        glUseProgram(sphere)
        glUniformMatrix4fv(transform, 1, false, scene.clip, 0)
        glUniformMatrix3fv(face, 1, false, scene.face, 0)
        for (i in vectors.indices) glUniform4fv(vectors[i], 1, scene.uniforms, i * 4)
        glUniform2f(texel, 1f / shell.width, 1f / shell.height)
        glUniform1i(sphereRoof, hasRoof)
        mask.sample(0)
        glBindVertexArray(mesh)
        glDrawElements(GL_TRIANGLES, count, GL_UNSIGNED_SHORT, 0)
        glBindVertexArray(0)
        glDisable(GL_CULL_FACE)
        glDisable(GL_DEPTH_TEST)

        val bloom = scene.uniforms[24] > 0f
        if (bloom) {
            glUseProgram(reduce)
            for (i in targets.levels.indices) {
                targets.levels[i].bind()
                (if (i == 0) shell else targets.levels[i - 1]).sample(0)
                glUniform1i(first, if (i == 0) 1 else 0)
                glDrawArrays(GL_TRIANGLES, 0, 3)
            }
        }
        glBindFramebuffer(GL_FRAMEBUFFER, 0)
        glViewport(0, 0, width, height)
        glUseProgram(composite)
        targets.camera.sample(0)
        shell.sample(1)
        (if (bloom) targets.levels[1] else shell).sample(2)
        (if (bloom) targets.levels.last() else shell).sample(3)
        mask.sample(4)
        scene.uniforms[27] = if (targets.compact) -1f else 1f
        glUniform4fv(scanData, 15, scan?.uniforms ?: inactiveScan, 0)
        glUniform4fv(optics, 1, scene.uniforms, 24)
        glUniform4fv(tint, 1, scene.uniforms, 28)
        glUniform1i(compositeRoof, hasRoof)
        glUniformMatrix3fv(wall, 1, false, scene.wall.inverse, 0)
        glUniform4fv(wallResponse, 1, scene.wall.response, 0)
        glUniformMatrix3fv(footprint, 1, false, scene.footprint.inverse, 0)
        glUniformMatrix3fv(road, 1, false, scene.road.inverse, 0)
        glUniform4fv(roadResponse, 1, scene.road.response, 0)
        glDrawArrays(GL_TRIANGLES, 0, 3)
        if (n > 0 && snapshot.roofGuide) {
            glUseProgram(roof)
            glUniform1i(guide, 1)
            glUniform1i(selected, snapshot.selected)
            glDrawArrays(GL_LINE_STRIP, 0, n)
            glDrawArrays(GL_POINTS, 0, n)
        }
    }
}

/** Resize by replacing the complete set. Never delete stale names after EGL context loss. */
private class OpticalTargets(val width: Int, val height: Int, hdr: Boolean) {
    val compact = !hdr || width.toLong() * height > 1920 * 1080
    private val format = if (hdr) GL_RGBA16F else GL_RGBA8
    private fun size(n: Int) = if (compact) maxOf(1, n * 2 / 3) else n
    val camera = Target(width, height, GL_RGBA8)
    val shell = Target(size(width), size(height), format, depth = true)
    val levels = Array(if (compact) 3 else 4) {
        val scale = 4 shl it
        Target(maxOf(1, shell.width / scale), maxOf(1, shell.height / scale), format)
    }
    private val resolved = lazy { Target(width, height, GL_R8) }
    private val samples = lazy { Target(width, height, GL_R8, multisample = true) }
    val mask by resolved
    val maskSamples by samples

    fun release() {
        camera.release()
        shell.release()
        levels.forEach { it.release() }
        if (samples.isInitialized()) maskSamples.release()
        if (resolved.isInitialized()) mask.release()
    }
}

private class Target(
    val width: Int,
    val height: Int,
    format: Int,
    depth: Boolean = false,
    multisample: Boolean = false,
) {
    private val ids = IntArray(3)
    val fbo get() = ids[0]

    init {
        glGenFramebuffers(1, ids, 0)
        glBindFramebuffer(GL_FRAMEBUFFER, fbo)
        if (multisample || depth) {
            glGenRenderbuffers(1, ids, 1)
            glBindRenderbuffer(GL_RENDERBUFFER, ids[1])
            if (multisample) {
                glRenderbufferStorageMultisample(GL_RENDERBUFFER, 4, format, width, height)
                glFramebufferRenderbuffer(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_RENDERBUFFER, ids[1])
            } else {
                glRenderbufferStorage(GL_RENDERBUFFER, GL_DEPTH_COMPONENT24, width, height)
                glFramebufferRenderbuffer(GL_FRAMEBUFFER, GL_DEPTH_ATTACHMENT, GL_RENDERBUFFER, ids[1])
            }
        }
        if (!multisample) {
            glGenTextures(1, ids, 2)
            sample(0)
            glTexStorage2D(GL_TEXTURE_2D, 1, format, width, height)
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR)
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR)
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE)
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE)
            glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, ids[2], 0)
        }
        check(glCheckFramebufferStatus(GL_FRAMEBUFFER) == GL_FRAMEBUFFER_COMPLETE) { "Incomplete optical target" }
    }

    fun bind() {
        glBindFramebuffer(GL_FRAMEBUFFER, fbo)
        glViewport(0, 0, width, height)
    }

    fun sample(unit: Int) {
        glActiveTexture(GL_TEXTURE0 + unit)
        glBindTexture(GL_TEXTURE_2D, ids[2])
    }

    fun release() {
        glDeleteFramebuffers(1, ids, 0)
        glDeleteRenderbuffers(1, ids, 1)
        glDeleteTextures(1, ids, 2)
    }
}
