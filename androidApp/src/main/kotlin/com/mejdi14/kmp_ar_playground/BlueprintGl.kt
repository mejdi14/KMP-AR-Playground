package com.mejdi14.kmp_ar_playground

import android.opengl.GLES30.*
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Draws the lines and panels of a [BlueprintFrame]. Matches Blueprint.metal. */
internal object BlueprintShaders {
    const val VERTEX = """#version 300 es
precision highp float;
precision highp sampler2D;
// A panel is four corners, then their opacities. A line is its ends, then half width,
// 1 for text and the middle of the label, then color.
layout(location = 0) in vec4 first;
layout(location = 1) in vec4 second;
layout(location = 2) in vec4 third;
uniform vec2 size;
uniform bool panels, masked;
uniform sampler2D visibility;
flat out vec3 shape; // half length, half width, 1 for text
out vec2 local;
out vec4 tint;
void main() {
    vec2 at = vec2(gl_VertexID & 1, gl_VertexID >> 1);
    vec2 p;
    if (panels) {
        vec3 corner = mix(mix(vec3(first.xy, third.x), vec3(first.zw, third.y), at.x),
            mix(vec3(second.xy, third.z), vec3(second.zw, third.w), at.x), at.y);
        p = corner.xy;
        tint = vec4(0.75, 0.87, 1., corner.z);
        shape = vec3(0., 0., -1.);
        local = vec2(0.);
    } else {
        vec2 along = first.zw - first.xy;
        float reach = length(along);
        along = reach > 0.0001 ? along / reach : vec2(1., 0.);
        shape = vec3(reach / 2., second.xy);
        local = (at * 2. - 1.) * vec2(shape.x + shape.y + 1., shape.y + 1.);
        p = (first.xy + first.zw) / 2. + along * local.x + vec2(-along.y, along.x) * local.y;
        tint = third;
        // Half a number would read as another number. Show a label whole or not at all.
        if (masked && shape.z > 0.) {
            vec2 middle = clamp(second.zw, vec2(0.), size - 1.);
            tint.a *= step(0.5, texelFetch(visibility, ivec2(middle.x, size.y - 1. - middle.y), 0).r);
        }
    }
    gl_Position = vec4(p / size * vec2(2., -2.) + vec2(-1., 1.), 0., 1.);
}"""
    const val FRAGMENT = """#version 300 es
precision highp float;
precision highp sampler2D;
flat in vec3 shape;
in vec2 local;
in vec4 tint;
uniform bool masked;
uniform sampler2D visibility;
out vec4 color;
// Walls, curtains and people hide the drawing as they hide the sphere.
void main() {
    float alpha = tint.a;
    if (shape.z >= 0.) {
        vec2 over = abs(local) - vec2(shape.x, 0.);
        // Joined segments meet without overlapping. Text strokes have round ends.
        float edge = shape.z > 0. ? length(max(over, 0.)) - shape.y : over.y - shape.y;
        alpha *= clamp(0.5 - edge, 0., 1.);
        if (shape.z == 0.) alpha *= clamp(0.5 - over.x, 0., 1.);
    }
    if (masked && shape.z <= 0.) alpha *= texelFetch(visibility, ivec2(gl_FragCoord.xy), 0).r;
    color = vec4(tint.rgb * alpha, alpha);
}"""
}

/** Owned by one EGL context. */
internal class BlueprintGl {
    private val shader = program(BlueprintShaders.VERTEX, BlueprintShaders.FRAGMENT)
    private val size = glGetUniformLocation(shader, "size")
    private val panels = glGetUniformLocation(shader, "panels")
    private val masked = glGetUniformLocation(shader, "masked")
    private val vao: Int
    private val buffer: Int
    private var bytes = ByteBuffer.allocateDirect(2048 * STRIDE).order(ByteOrder.nativeOrder())

    init {
        val id = IntArray(1)
        glGenVertexArrays(1, id, 0)
        vao = id[0]
        glGenBuffers(1, id, 0)
        buffer = id[0]
        glUseProgram(shader)
        glUniform1i(glGetUniformLocation(shader, "visibility"), 0)
    }

    /** The visibility mask, if any, is bound to unit 0. */
    fun draw(frame: BlueprintFrame, viewport: ArViewport, hasMask: Boolean) {
        val floats = frame.panels.size + frame.lines.size
        if (floats == 0) return
        if (bytes.capacity() < floats * 4) bytes = ByteBuffer.allocateDirect(floats * 6).order(ByteOrder.nativeOrder())
        bytes.asFloatBuffer().put(frame.panels).put(frame.lines)
        glUseProgram(shader)
        glUniform2f(size, viewport.width.toFloat(), viewport.height.toFloat())
        glUniform1i(masked, if (hasMask) 1 else 0)
        glEnable(GL_BLEND)
        glBlendFunc(GL_ONE, GL_ONE_MINUS_SRC_ALPHA)
        glBindVertexArray(vao)
        glBindBuffer(GL_ARRAY_BUFFER, buffer)
        // A new store each frame, so the last one can still be read by the GPU.
        glBufferData(GL_ARRAY_BUFFER, floats * 4, bytes, GL_STREAM_DRAW)
        for ((first, count, isPanel) in arrayOf(
            Triple(0, frame.panels.size / 12, 1), Triple(frame.panels.size * 4, frame.lines.size / 12, 0),
        )) {
            if (count == 0) continue
            for (i in 0 until 3) {
                glEnableVertexAttribArray(i)
                glVertexAttribPointer(i, 4, GL_FLOAT, false, STRIDE, first + i * 16)
                glVertexAttribDivisor(i, 1)
            }
            glUniform1i(panels, isPanel)
            glDrawArraysInstanced(GL_TRIANGLE_STRIP, 0, 4, count)
        }
        glBindVertexArray(0)
        glBindBuffer(GL_ARRAY_BUFFER, 0)
        glDisable(GL_BLEND)
    }

    private companion object {
        const val STRIDE = 48
    }
}
