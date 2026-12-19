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
    const val SPHERE_FRAGMENT = """#version 300 es
precision highp float;
in vec4 surface;
uniform float visibility;
out vec4 color;
void main() {
    vec3 n = normalize(surface.xyz);
    float diffuse = 0.4 + 0.6 * max(dot(n, normalize(vec3(-0.4, 0.6, 1.))), 0.);
    color = vec4(surface.w > 0.5 ? vec3(0.07) : vec3(0.65, 0.72, 0.8) * diffuse, visibility);
}"""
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
internal class SkylineGl {
    val corners = floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)
    val uv = FloatArray(8)
    val texture: Int
    private val camera = program(SkylineShaders.CAMERA_VERTEX, SkylineShaders.CAMERA_FRAGMENT)
    private val rows = glGetUniformLocation(camera, "uvRows[0]")
    private val quad = arrayObject(corners, 2)
    private val sphere = program(SkylineShaders.SPHERE_VERTEX, SkylineShaders.SPHERE_FRAGMENT)
    private val transform = glGetUniformLocation(sphere, "clip")
    private val opacity = glGetUniformLocation(sphere, "visibility")
    private val mesh: Int
    private val count: Int

    init {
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

    fun building(skyline: AndroidSkyline, visibility: Float) {
        if (visibility <= 0f) return
        glEnable(GL_CULL_FACE)
        glEnable(GL_DEPTH_TEST)
        glUseProgram(sphere)
        glUniformMatrix4fv(transform, 1, false, skyline.clip, 0)
        glUniform1f(opacity, visibility)
        glBindVertexArray(mesh)
        if (visibility < 1f) {
            // Avoid double exposure where the lip and shell overlap.
            glColorMask(false, false, false, false)
            glDrawElements(GL_TRIANGLES, count, GL_UNSIGNED_SHORT, 0)
            glColorMask(true, true, true, true)
            glDepthFunc(GL_EQUAL)
            glEnable(GL_BLEND)
            glBlendFuncSeparate(GL_SRC_ALPHA, GL_ONE_MINUS_SRC_ALPHA, GL_ONE, GL_ONE_MINUS_SRC_ALPHA)
        }
        glDrawElements(GL_TRIANGLES, count, GL_UNSIGNED_SHORT, 0)
        glBindVertexArray(0)
        glDepthFunc(GL_LESS)
        glDisable(GL_BLEND)
    }
}
