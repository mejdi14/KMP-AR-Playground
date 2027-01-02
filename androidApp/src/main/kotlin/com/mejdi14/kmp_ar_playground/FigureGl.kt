package com.mejdi14.kmp_ar_playground

import android.content.res.AssetManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.opengl.GLES30.*
import android.opengl.GLUtils
import android.util.Log
import java.util.concurrent.Executors
import java.util.concurrent.FutureTask
import kotlin.math.exp

internal object FigureShaders {
    const val VERTEX = """#version 300 es
layout(location=0) in vec3 point;
layout(location=1) in vec3 normal;
layout(location=2) in vec2 st;
layout(location=3) in vec4 tangent;
uniform mat4 clip;
uniform vec2 sizeGround;
out vec3 local, side;
out vec4 along;
out vec2 uv;
void main() {
    local = point * sizeGround.x + vec3(0.,sizeGround.y,0.);
    gl_Position = clip * vec4(local,1.);
    side = normal;
    along = tangent;
    uv = st;
}"""

    const val FRAGMENT = NightShaders.HEADER + """
layout(location=1) out float emitter;
in vec3 local, side;
in vec4 along;
in vec2 uv;
uniform vec4 finish;
uniform float metallic;
uniform vec3 eye;
uniform float daylight, haze;
uniform vec2 texel, sizeGround;
uniform bool hasRoof;
uniform sampler2D roof, paint, bumps, surfaceMap;

void main() {
    vec3 n = normalize(side);
    vec3 base = finish.rgb;
    float rough = finish.w, metal = metallic;
    if (rough < 0.) {
        base = texture(paint,uv).rgb;
        vec2 xy = texture(bumps,uv).rg * 2. - 1.;
        vec3 t = normalize(along.xyz);
        n = normalize(t * xy.x + cross(n,t) * along.w * xy.y + n * sqrt(max(.05,1.-dot(xy,xy))));
        vec2 rm = texture(surfaceMap,uv).gb;
        rough = rm.x;
        metal = rm.y;
    }
    if (!gl_FrontFacing) n = -n;
    vec3 dx = dFdx(n), dy = dFdy(n);
    rough = sqrt(saturate(rough*rough + min(.25,.5*(dot(dx,dx)+dot(dy,dy)))));
    vec3 v = normalize(eye-local);
    vec3 sun = normalize(vec3(-.45,.75,.55)), sunlight = vec3(1.35,1.25,1.10);
    vec3 sky = vec3(.62,.70,.80), ground = vec3(.13,.125,.11);
    vec3 h = normalize(sun+v);
    float nl = saturate(dot(n,sun)), nv = max(.02,saturate(dot(n,v))), nh = saturate(dot(n,h));
    float a = max(.03,rough*rough), a2 = a*a, d = nh*nh*(a2-1.)+1., k = .5*a;
    float gloss = a2 / (4.*d*d*(nl*(1.-k)+k)*(nv*(1.-k)+k));
    vec3 mirror = mix(vec3(.04),base,metal);
    float edge = pow(1.-saturate(dot(v,h)),5.);
    float rim = pow(1.-nv,5.)*(1.-rough);
    vec3 above = mix(ground,sky,smoothstep(-.25-rough,.25+rough,reflect(-v,n).y));
    vec3 lit = base*(1.-metal)*(mix(ground,sky,.5+.5*n.y)+sunlight*nl)
        + (mirror+(1.-mirror)*rim*.3)*above
        + (mirror+(1.-mirror)*edge)*sunlight*min(gloss,8.)*nl;
    lit *= mix(.72,1.,smoothstep(0.,.9,local.y-sizeGround.y));
    lit = mix(lit,vec3(.52,.56,.61),haze)*daylight;
    float seen = hasRoof ? texture(roof,gl_FragCoord.xy*texel).r : 1.;
    emitter = 0.;
    outputColor = packEnergy(vec4(lit,1.)*seen);
}"""
}

/** CPU work happens off the camera thread. Upload only on the owning EGL context. */
internal class FigureGl(
    val model: SkylineModel,
    private val assets: AssetManager,
    private val hdr: Boolean,
    shaderProgram: () -> Int,
) {
    // A rapid series of taps must not decode several 4K atlases at once.
    private companion object {
        val decoder = Executors.newSingleThreadExecutor { Thread(it, "Skyline model") }
    }

    private class Decoded(val asset: FigureAsset, val images: List<Bitmap>)
    private var pending: FutureTask<Decoded>? = null
    private var pendingWorld = -1L
    private val pose = AndroidSkyline.ModelPose()
    private var parts = emptyList<FigureAsset.Part>()
    private var scale = 1f
    private var arrays = IntArray(0)
    private val textures = IntArray(3)
    private val buffer = IntArray(1)
    private val shader by lazy(LazyThreadSafetyMode.NONE, shaderProgram)
    private val uniforms = mutableMapOf<String, Int>()
    private fun location(name: String) = uniforms.getOrPut(name) { glGetUniformLocation(shader, name) }

    fun prepare(snapshot: AndroidExperienceSnapshot, maxSize: Int, state: AndroidNightSphereState, world: Long) {
        if (parts.isNotEmpty()) return
        if (pending != null && pendingWorld != world) release()
        if (model in snapshot.failedModels || (model != snapshot.model && snapshot.placementFor(model) == null)) {
            if (pending != null) release()
            return
        }
        if (pending == null) {
            val file = checkNotNull(model.file)
            val job = FutureTask {
                val bytes = assets.open(file).use { it.readBytes() }
                val asset = FigureAsset(bytes)
                val images = mutableListOf<Bitmap>()
                try {
                    for ((index, view) in asset.maps.withIndex()) {
                        if (Thread.interrupted()) throw InterruptedException()
                        val options = BitmapFactory.Options().apply {
                            inPreferredConfig = Bitmap.Config.ARGB_8888
                            if (index == 0 && model == SkylineModel.SHINJI && maxSize < 4096) inSampleSize = 2
                        }
                        images += requireNotNull(BitmapFactory.decodeByteArray(bytes, view.offset, view.length, options))
                    }
                    if (Thread.interrupted()) throw InterruptedException()
                    Decoded(asset, images)
                } catch (failure: Exception) {
                    images.forEach { it.recycle() }
                    throw failure
                }
            }
            pending = job
            pendingWorld = world
            decoder.execute(job)
        }
        val job = pending ?: return
        if (!job.isDone) return
        pending = null
        try {
            val decoded = job.get()
            try { upload(decoded) } finally { decoded.images.forEach { it.recycle() } }
        } catch (failure: Exception) {
            Log.e("Skyline", "Could not load ${model.title}", failure)
            release()
            state.rejectModel(model, world, snapshot.alignmentRevision)
        }
    }

    private fun release() {
        pending?.let { job ->
            if (!job.cancel(true)) runCatching { job.get() }.getOrNull()?.images?.forEach { it.recycle() }
        }
        pending = null
        if (arrays.isNotEmpty()) {
            glDeleteVertexArrays(arrays.size, arrays, 0)
            glDeleteBuffers(1, buffer, 0)
            glDeleteTextures(3, textures, 0)
            arrays = IntArray(0)
            parts = emptyList()
        }
        glActiveTexture(GL_TEXTURE0)
    }

    private fun upload(decoded: Decoded) {
        val asset = decoded.asset
        parts = asset.parts
        scale = 2f / asset.height
        arrays = IntArray(parts.size)
        glGenVertexArrays(arrays.size, arrays, 0)
        glGenBuffers(1, buffer, 0)
        glBindBuffer(GL_ARRAY_BUFFER, buffer[0])
        glBufferData(GL_ARRAY_BUFFER, asset.geometry.remaining(), asset.geometry, GL_STATIC_DRAW)
        for ((i, part) in parts.withIndex()) {
            glBindVertexArray(arrays[i])
            glBindBuffer(GL_ELEMENT_ARRAY_BUFFER, buffer[0])
            part.attributes.forEachIndexed { slot, offset ->
                glEnableVertexAttribArray(slot)
                glVertexAttribPointer(slot, when (slot) { 2 -> 2; 3 -> 4; else -> 3 }, GL_FLOAT, false, 0, offset)
            }
        }
        glBindVertexArray(0)
        glBindBuffer(GL_ARRAY_BUFFER, 0)
        glUseProgram(shader)
        glUniform1i(location("lowRange"), if (hdr) 0 else 1)
        glUniform1i(location("roof"), 0)
        glGenTextures(3, textures, 0)
        for ((i, name) in listOf("paint", "bumps", "surfaceMap").withIndex()) {
            glUniform1i(location(name), i + 1)
            glActiveTexture(GL_TEXTURE1 + i)
            glBindTexture(GL_TEXTURE_2D, textures[i])
            val image = decoded.images[i]
            val levels = Int.SIZE_BITS - maxOf(image.width, image.height).countLeadingZeroBits()
            glTexStorage2D(GL_TEXTURE_2D, levels, if (i == 0) GL_SRGB8_ALPHA8 else GL_RGBA8, image.width, image.height)
            GLUtils.texSubImage2D(GL_TEXTURE_2D, 0, 0, 0, image)
            glGenerateMipmap(GL_TEXTURE_2D)
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR_MIPMAP_LINEAR)
        }
        glActiveTexture(GL_TEXTURE0)
        check(glGetError() == GL_NO_ERROR) { "Figure upload failed" }
    }

    fun draw(scene: AndroidSkyline, placement: SpherePlacement, width: Int, height: Int, masked: Boolean, light: Float) {
        if (parts.isEmpty()) return
        scene.position(placement, pose)
        glUseProgram(shader)
        glUniformMatrix4fv(location("clip"), 1, false, pose.clip, 0)
        glUniform2f(location("sizeGround"), scale, SphereMesh.CUT - SphereMesh.BASE_HEIGHT)
        glUniform3fv(location("eye"), 1, pose.eye, 0)
        glUniform1f(location("daylight"), light)
        glUniform1f(location("haze"), 1f - exp(-0.0002f * pose.distance))
        glUniform2f(location("texel"), 1f / width, 1f / height)
        glUniform1i(location("hasRoof"), if (masked) 1 else 0)
        for (i in textures.indices) {
            glActiveTexture(GL_TEXTURE1 + i)
            glBindTexture(GL_TEXTURE_2D, textures[i])
        }
        for ((i, part) in parts.withIndex()) {
            if (part.doubleSided) glDisable(GL_CULL_FACE) else glEnable(GL_CULL_FACE)
            glUniform4fv(location("finish"), 1, part.finish, 0)
            glUniform1f(location("metallic"), part.metallic)
            glBindVertexArray(arrays[i])
            glDrawElements(GL_TRIANGLES, part.count, part.type, part.indices)
        }
        glActiveTexture(GL_TEXTURE0)
    }
}
