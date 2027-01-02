package com.mejdi14.kmp_ar_playground

import android.content.res.AssetManager
import android.graphics.BitmapFactory
import android.opengl.GLES11Ext.GL_TEXTURE_EXTERNAL_OES
import android.opengl.GLES30.*
import android.opengl.GLUtils
import android.util.Log
import com.google.ar.core.Frame
import com.google.ar.core.LightEstimate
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
}

internal fun program(vertex: String, fragment: String): Int {
    val result = glCreateProgram()
    val ok = IntArray(1)
    fun attach(type: Int, source: String) {
        val shader = glCreateShader(type)
        glShaderSource(shader, source)
        glCompileShader(shader)
        glGetShaderiv(shader, GL_COMPILE_STATUS, ok, 0)
        if (ok[0] == 0) {
            val log = glGetShaderInfoLog(shader)
            glDeleteShader(shader)
            glDeleteProgram(result)
            error(log)
        }
        glAttachShader(result, shader)
        glDeleteShader(shader)
    }
    attach(GL_VERTEX_SHADER, vertex)
    attach(GL_FRAGMENT_SHADER, fragment)
    glBindAttribLocation(result, 0, "point")
    glLinkProgram(result)
    glGetProgramiv(result, GL_LINK_STATUS, ok, 0)
    if (ok[0] == 0) {
        val log = glGetProgramInfoLog(result)
        glDeleteProgram(result)
        error(log)
    }
    return result
}

/** Upload the same animation sample for both the mesh and the unoccluded light map. */
private class ShowUniforms(private val shader: Int) {
    private val face = glGetUniformLocation(shader, "face")
    private val vectors = listOf("viewer", "material", "eyes", "palette", "layers", "motion")
        .map { glGetUniformLocation(shader, it) }.toIntArray()

    init {
        glUseProgram(shader)
        glUniform1i(glGetUniformLocation(shader, "globe"), 1)
        glUniform4fv(glGetUniformLocation(shader, "seeds[0]"), 96, formSeeds(), 0)
    }

    fun bind(scene: AndroidSkyline) {
        glUseProgram(shader)
        glUniformMatrix3fv(face, 1, false, scene.face, 0)
        for (i in vectors.indices) glUniform4fv(vectors[i], 1, scene.uniforms, i * 4)
    }
}

/** Fixed size across screen rotations and quality changes. Allocate once per EGL context. */
private class ShowMap(shader: Int) {
    private val show = ShowUniforms(shader)
    private val map = Target(128, 64, GL_RGBA8, mipLevels = 8, wrapS = GL_REPEAT)

    // Called after the shell with its globe bound on unit 1, depth and culling off.
    // The following bloom or final pass always binds its own viewport and framebuffer.
    fun draw(scene: AndroidSkyline): Target? {
        map.bind()
        show.bind(scene)
        glDrawArrays(GL_TRIANGLES, 0, 3)
        glBindFramebuffer(GL_FRAMEBUFFER, 0)
        map.sample(5)
        glGenerateMipmap(GL_TEXTURE_2D)
        return if (glGetError() == GL_NO_ERROR) map else null
    }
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
internal class SkylineGl(
    scanSource: String, displaySource: String, streetSource: String, data: SphereMesh, private val assets: AssetManager,
) {
    val corners = floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)
    val uv = FloatArray(8)
    val texture: Int
    private val camera = program(SkylineShaders.CAMERA_VERTEX, SkylineShaders.CAMERA_FRAGMENT)
    private val rows = glGetUniformLocation(camera, "uvRows[0]")
    private val quad = arrayObject(corners, 2)
    private val sphere = program(SkylineShaders.SPHERE_VERTEX, NightShaders.sphere(displaySource))
    private val transform = glGetUniformLocation(sphere, "clip")
    private val show = ShowUniforms(sphere)
    private val unlit: Int
    private val showMap by lazy(LazyThreadSafetyMode.NONE) {
        var shader = 0
        try {
            shader = program(NightShaders.QUAD, NightShaders.showMap(displaySource))
            ShowMap(shader)
        } catch (failure: IllegalStateException) {
            if (shader != 0) glDeleteProgram(shader)
            Log.w("SkylineGl", "Using palette lighting (GL error ${glGetError()})", failure)
            null
        }
    }
    private val texel = glGetUniformLocation(sphere, "texel")
    private val sphereRoof = glGetUniformLocation(sphere, "hasRoof")
    private val globeMaps = mutableMapOf<String, Int>()

    // Keep decode and mip generation out of normal camera startup. Cache per EGL context.
    private fun bindGlobe(name: String) {
        glActiveTexture(GL_TEXTURE1)
        val id = globeMaps.getOrPut(name) {
            val bitmap = assets.open(name).use { checkNotNull(BitmapFactory.decodeStream(it)) }
            val ids = IntArray(1)
            glGenTextures(1, ids, 0)
            glBindTexture(GL_TEXTURE_2D, ids[0])
            GLUtils.texImage2D(GL_TEXTURE_2D, 0, bitmap, 0)
            bitmap.recycle()
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR_MIPMAP_LINEAR)
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR)
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_REPEAT)
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE)
            glGenerateMipmap(GL_TEXTURE_2D)
            ids[0]
        }
        glBindTexture(GL_TEXTURE_2D, id)
    }

    private val roof = program(NightShaders.ROOF_VERTEX, NightShaders.ROOF)
    private val depth = lazy { ForegroundDepth() }
    private val foreground by depth
    private var maskStamp = 0L
    private var previousBar: WindowBar? = null
    private var previousLine: Roofline? = null
    private var previousPlacement: SpherePlacement? = null

    fun resetForeground() {
        maskStamp = 0L
        if (depth.isInitialized()) foreground.reset()
    }
    private val guide = glGetUniformLocation(roof, "guide")
    private val selected = glGetUniformLocation(roof, "selected")
    private val points = glGetUniformLocation(roof, "corners[0]")
    private val projection = glGetUniformLocation(roof, "clip")
    private val reduce = program(NightShaders.QUAD, NightShaders.REDUCE)
    private val first = glGetUniformLocation(reduce, "first")
    private val mixedScene = glGetUniformLocation(reduce, "mixedScene")
    private val emitters = glGetUniformLocation(reduce, "emitters")
    private val composite = program(NightShaders.QUAD, NightShaders.composite(scanSource, streetSource))
    private val scanData = glGetUniformLocation(composite, "scan[0]")
    private val inactiveScan = FloatArray(8)
    private val blueprint by lazy { BlueprintGl() }
    private val optics = glGetUniformLocation(composite, "optics")
    private val tint = glGetUniformLocation(composite, "tint")
    private val streetEye = glGetUniformLocation(composite, "streetEye")
    private val showInfo = glGetUniformLocation(composite, "showInfo")
    private val street = glGetUniformLocation(composite, "street[0]")
    private var previousStreet: FloatArray? = null
    private val compositeRoof = glGetUniformLocation(composite, "hasRoof")
    private val wall = glGetUniformLocation(composite, "wall")
    private val wallResponse = glGetUniformLocation(composite, "wallResponse")
    private val footprint = glGetUniformLocation(composite, "footprint")
    private val road = glGetUniformLocation(composite, "road")
    private val roadResponse = glGetUniformLocation(composite, "roadResponse")
    private val hdr = glGetString(GL_EXTENSIONS).let {
        it.contains("GL_EXT_color_buffer_half_float") || it.contains("GL_EXT_color_buffer_float")
    }
    private val maxDimension = IntArray(1).let {
        glGetIntegerv(GL_MAX_TEXTURE_SIZE, it, 0)
        val textureLimit = it[0]
        glGetIntegerv(GL_MAX_RENDERBUFFER_SIZE, it, 0)
        minOf(textureLimit, it[0])
    }
    private val figureShader by lazy(LazyThreadSafetyMode.NONE) {
        program(FigureShaders.VERTEX, FigureShaders.FRAGMENT)
    }
    private val figures = SkylineModel.entries.filter { it.file != null }.map { model ->
        FigureGl(model, assets, hdr) { figureShader }
    }
    private var daylight = 1f

    fun prepareFigures(snapshot: AndroidExperienceSnapshot, state: AndroidNightSphereState, world: Long) {
        for (figure in figures) figure.prepare(snapshot, maxDimension, state, world)
    }

    private var ultraAllocationFailed = false
    private var buffers: OpticalTargets? = null
    private val mesh: Int
    private val count: Int

    init {
        for (shader in listOf(sphere, reduce, composite)) {
            glUseProgram(shader)
            glUniform1i(glGetUniformLocation(shader, "lowRange"), if (hdr) 0 else 1)
        }
        listOf("camera", "building", "tight", "wide", "roof", "showMap").forEachIndexed { index, name ->
            glUniform1i(glGetUniformLocation(composite, name), index)
        }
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
        // Keep a complete trilinear sampler on unit 5 even when the pass is off.
        // Switching to a single-level camera texture can fault on SwiftShader.
        glGenTextures(1, id, 0)
        unlit = id[0]
        glBindTexture(GL_TEXTURE_2D, unlit)
        glTexStorage2D(GL_TEXTURE_2D, 2, GL_RGBA8, 2, 2)
        val black = ByteBuffer.allocateDirect(16)
        glTexSubImage2D(GL_TEXTURE_2D, 0, 0, 0, 2, 2, GL_RGBA, GL_UNSIGNED_BYTE, black)
        glTexSubImage2D(GL_TEXTURE_2D, 1, 0, 0, 1, 1, GL_RGBA, GL_UNSIGNED_BYTE, black)
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR_MIPMAP_LINEAR)
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE)
        check(glGetError() == GL_NO_ERROR) { "Could not allocate skyline resources" }
    }

    private fun bindShowMap(artwork: Target?, power: Float) {
        if (artwork != null) {
            artwork.sample(5)
        } else {
            glActiveTexture(GL_TEXTURE5)
            glBindTexture(GL_TEXTURE_2D, unlit)
        }
        glUniform4f(showInfo, power, 1f, 0f, if (artwork != null) 1f else 0f)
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

    private fun capture(viewport: ArViewport, quality: GraphicsQuality = GraphicsQuality.PERFORMANCE): OpticalTargets {
        val width = viewport.width
        val height = viewport.height
        val previous = buffers
        val targets = if (previous != null && previous.width == width && previous.height == height && previous.quality == quality) {
            previous
        } else {
            previous?.release()
            maskStamp = 0L
            buffers = null
            val allocated = try {
                OpticalTargets(width, height, hdr, quality)
            } catch (failure: TargetAllocationFailure) {
                if (quality != GraphicsQuality.ULTRA) throw failure
                ultraAllocationFailed = true
                OpticalTargets(width, height, hdr, GraphicsQuality.HIGH)
            }
            allocated.also { buffers = it }
        }
        // Render the external image once. ES 3 devices need not support external samplers in ESSL 3.
        targets.camera.bind()
        background()
        return targets
    }

    /** The scan before a sphere stands. Its drawing passes behind walls and people too. */
    fun scan(scene: AndroidSkyline, viewport: ArViewport, snapshot: AndroidExperienceSnapshot, scan: BlueprintFrame,
             frame: Frame, debug: OcclusionDiagnostics) {
        val targets = capture(viewport)
        val masked = snapshot.automaticOcclusion
        if (masked) {
            foreground.update(frame, scene, viewport, corners, uv, snapshot.depthSupported, debug)
            targets.mask.bind()
            targets.camera.sample(1)
            foreground.draw(scene, viewport, mesh, 0, false, snapshot.bar)
            // The sphere needs its own mask.
            maskStamp = 0L
        } else resetForeground()
        glBindFramebuffer(GL_FRAMEBUFFER, 0)
        glViewport(0, 0, viewport.width, viewport.height)
        glUseProgram(composite)
        bindShowMap(null, 0f)
        glUniform4f(streetEye, 0f, 0f, 0f, 0f)
        targets.camera.sample(0)
        glUniform4fv(scanData, 2, scan.uniforms, 0)
        glDrawArrays(GL_TRIANGLES, 0, 3)
        if (masked) targets.mask.sample(0)
        blueprint.draw(scan, viewport, masked)
    }

    fun building(scene: AndroidSkyline, viewport: ArViewport, snapshot: AndroidExperienceSnapshot,
                 scan: BlueprintFrame?, frame: Frame, debug: OcclusionDiagnostics, request: GraphicsQuality) {
        val width = viewport.width
        val height = viewport.height
        val supported = request.supported(width, height, maxDimension)
        val targets = capture(viewport, if (ultraAllocationFailed && supported == GraphicsQuality.ULTRA) {
            GraphicsQuality.HIGH
        } else supported)
        val quality = targets.quality
        val hasSphere = snapshot.sphere != null
        val hasFigures = !hasSphere || snapshot.modelCount > 1
        val n = snapshot.roofline.count
        val automatic = snapshot.automaticOcclusion
        val rebuild = !automatic || maskStamp != frame.timestamp || snapshot.bar !== previousBar ||
            snapshot.roofline !== previousLine || snapshot.sphere !== previousPlacement
        if (automatic) {
            foreground.update(frame, scene, viewport, corners, uv, snapshot.depthSupported, debug)
        } else resetForeground()
        val masked = n > 1 || automatic
        val mask = if (masked) targets.mask else targets.camera
        if (masked && rebuild) {
            (if (n > 1) targets.maskSamples else mask).bind()
            if (automatic) {
                targets.camera.sample(1)
                foreground.draw(scene, viewport, mesh, if (hasSphere) count else 0, debug.mode.value != OcclusionDiagnostics.View.OFF,
                    snapshot.bar)
            } else {
                glClearColor(1f, 1f, 1f, 1f)
                glClear(GL_COLOR_BUFFER_BIT)
            }
        }
        if (n > 0) {
            glUseProgram(roof)
            glUniformMatrix4fv(projection, 1, false, scene.viewProjection, 0)
            glUniform4fv(points, n, scene.corners, 0)
        }
        if (n > 1 && rebuild) {
            glUniform1i(guide, 0)
            glDrawArrays(GL_TRIANGLES, 0, (n - 1) * 3)
            glBindFramebuffer(GL_DRAW_FRAMEBUFFER, mask.fbo)
            glBlitFramebuffer(0, 0, width, height, 0, 0, width, height, GL_COLOR_BUFFER_BIT, GL_NEAREST)
        }
        if (automatic) {
            maskStamp = frame.timestamp
            previousBar = snapshot.bar
            previousLine = snapshot.roofline
            previousPlacement = snapshot.sphere
        }
        val shell = targets.shell
        // Only the nearest visible sphere pixels feed bloom. Disable it if the extra
        // attachment does not fit, keeping every model and the camera visible.
        val mixed = hasSphere && hasFigures && scene.uniforms[24] > 0f
        if (mixed && !shell.enableEmitters()) scene.uniforms[24] = 0f
        shell.bind()
        glClearColor(0f, 0f, 0f, 0f)
        glClear(GL_COLOR_BUFFER_BIT or GL_DEPTH_BUFFER_BIT)
        glClearColor(0f, 0f, 0f, 1f)
        glEnable(GL_CULL_FACE)
        glEnable(GL_DEPTH_TEST)
        mask.sample(0)
        if (hasSphere) {
            show.bind(scene)
            snapshot.style.globeMap?.let { bindGlobe(it) } ?: mask.sample(1)
            glUniformMatrix4fv(transform, 1, false, scene.clip, 0)
            glUniform2f(texel, 1f / shell.width, 1f / shell.height)
            glUniform1i(sphereRoof, if (masked) 1 else 0)
            glBindVertexArray(mesh)
            glDrawElements(GL_TRIANGLES, count, GL_UNSIGNED_SHORT, 0)
        }
        if (hasFigures) {
            val estimate = frame.lightEstimate
            if (estimate.state == LightEstimate.State.VALID) {
                val intensity = estimate.pixelIntensity
                if (intensity.isFinite()) daylight += (intensity.coerceIn(.12f, 1.15f) - daylight) * .05f
            }
            for (figure in figures) {
                val placement = snapshot.placementFor(figure.model) ?: continue
                figure.draw(scene, placement, shell.width, shell.height, masked, daylight)
            }
        }
        glBindVertexArray(0)
        glDisable(GL_CULL_FACE)
        glDisable(GL_DEPTH_TEST)

        // Figure textures occupy units 1–3. Restore the sphere's globe for the lighting pass.
        val artwork = if (scene.streetNight > 0f) {
            snapshot.style.globeMap?.let { bindGlobe(it) } ?: mask.sample(1)
            showMap?.draw(scene)
        } else null
        val bloom = scene.uniforms[24] > 0f
        if (bloom) {
            glUseProgram(reduce)
            glUniform1i(mixedScene, if (mixed) 1 else 0)
            glUniform1i(emitters, if (mixed) 1 else 0)
            if (mixed) shell.sampleEmitters()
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
        (if (bloom) targets.levels[if (quality == GraphicsQuality.ULTRA) 0 else 1] else shell).sample(2)
        (if (bloom) targets.levels.last() else shell).sample(3)
        bindShowMap(artwork, scene.streetPower)
        mask.sample(4)
        scene.uniforms[27] = quality.mode
        glUniform4fv(scanData, 2, scan?.uniforms ?: inactiveScan, 0)
        glUniform4fv(optics, 1, scene.uniforms, 24)
        glUniform4fv(tint, 1, scene.uniforms, 28)
        glUniform4f(streetEye, scene.uniforms[0], scene.uniforms[1], scene.uniforms[2], scene.streetNight)
        val geometry = snapshot.streetLight
        if (scene.streetNight > 0f && geometry != null && geometry !== previousStreet) {
            glUniform4fv(street, 17, geometry, 0)
            previousStreet = geometry
        }
        glUniform1i(compositeRoof, if (masked) 1 else 0)
        glUniformMatrix3fv(wall, 1, false, scene.wall.inverse, 0)
        glUniform4fv(wallResponse, 1, scene.wall.response, 0)
        glUniformMatrix3fv(footprint, 1, false, scene.footprint.inverse, 0)
        glUniformMatrix3fv(road, 1, false, scene.road.inverse, 0)
        glUniform4fv(roadResponse, 1, scene.road.response, 0)
        glDrawArrays(GL_TRIANGLES, 0, 3)
        if (scan != null) {
            if (masked) mask.sample(0)
            blueprint.draw(scan, viewport, masked)
        }
        val view = debug.mode.value
        if (automatic && view >= OcclusionDiagnostics.View.DENSE) foreground.overlay(view)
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
private class OpticalTargets(val width: Int, val height: Int, hdr: Boolean, val quality: GraphicsQuality) {
    private val format = if (hdr) GL_RGBA16F else GL_RGBA8
    val camera: Target
    val shell: Target
    val levels: Array<Target>

    init {
        val allocated = mutableListOf<Target>()
        try {
            camera = Target(width, height, GL_RGBA8).also(allocated::add)
            shell = Target(quality.size(width), quality.size(height), format, depth = true).also(allocated::add)
            levels = Array(if (quality.mode < 0) 3 else 4) {
                val scale = 4 shl it
                Target(maxOf(1, shell.width / scale), maxOf(1, shell.height / scale), format).also(allocated::add)
            }
        } catch (failure: TargetAllocationFailure) {
            allocated.forEach { it.release() }
            throw failure
        }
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

private class TargetAllocationFailure : IllegalStateException("Incomplete optical target")

private class Target(
    val width: Int,
    val height: Int,
    format: Int,
    depth: Boolean = false,
    multisample: Boolean = false,
    mipLevels: Int = 1,
    wrapS: Int = GL_CLAMP_TO_EDGE,
) {
    private val ids = IntArray(4)
    private var emitterFailed = false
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
            glTexStorage2D(GL_TEXTURE_2D, mipLevels, format, width, height)
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, if (mipLevels > 1) GL_LINEAR_MIPMAP_LINEAR else GL_LINEAR)
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR)
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, wrapS)
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE)
            glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, ids[2], 0)
        }
        if (glCheckFramebufferStatus(GL_FRAMEBUFFER) != GL_FRAMEBUFFER_COMPLETE) {
            release()
            throw TargetAllocationFailure()
        }
    }

    fun bind() {
        glBindFramebuffer(GL_FRAMEBUFFER, fbo)
        glViewport(0, 0, width, height)
    }

    fun sample(unit: Int) {
        glActiveTexture(GL_TEXTURE0 + unit)
        glBindTexture(GL_TEXTURE_2D, ids[2])
    }

    /** Optional R8 output of the same depth-tested draws, allocated once per shell. */
    fun enableEmitters(): Boolean {
        if (emitterFailed) return false
        if (ids[3] != 0) return true
        bind()
        glGenTextures(1, ids, 3)
        sampleEmitters()
        glTexStorage2D(GL_TEXTURE_2D, 1, GL_R8, width, height)
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR)
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE)
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE)
        glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT1, GL_TEXTURE_2D, ids[3], 0)
        val outputs = intArrayOf(GL_COLOR_ATTACHMENT0, GL_COLOR_ATTACHMENT1)
        glDrawBuffers(2, outputs, 0)
        if (glGetError() == GL_NO_ERROR && glCheckFramebufferStatus(GL_FRAMEBUFFER) == GL_FRAMEBUFFER_COMPLETE) {
            return true
        }
        glDrawBuffers(1, outputs, 0)
        glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT1, GL_TEXTURE_2D, 0, 0)
        glDeleteTextures(1, ids, 3)
        ids[3] = 0
        emitterFailed = true
        return false
    }

    fun sampleEmitters() {
        glActiveTexture(GL_TEXTURE1)
        glBindTexture(GL_TEXTURE_2D, ids[3])
    }

    fun release() {
        glDeleteFramebuffers(1, ids, 0)
        glDeleteRenderbuffers(1, ids, 1)
        glDeleteTextures(2, ids, 2)
    }
}
