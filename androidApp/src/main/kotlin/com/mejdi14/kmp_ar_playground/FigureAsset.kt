package com.mejdi14.kmp_ar_playground

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlinx.serialization.json.*

/** The two bundled, static GLBs use identity nodes, tightly packed attributes and
 * one embedded PBR texture set. Keep the original indices, including Shinji's uint32s. */
internal class FigureAsset(bytes: ByteArray) {
    class Slice(val offset: Int, val length: Int)
    class Part(
        val attributes: List<Int>, val indices: Int, val count: Int, val type: Int,
        val finish: FloatArray, val metallic: Float, val doubleSided: Boolean,
    )

    val parts: List<Part>
    val maps: List<Slice>
    val height: Float
    val geometry: ByteBuffer

    init {
        val data = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        require(data.int == 0x46546c67 && data.int == 2 && data.int == bytes.size)
        val length = data.int
        require(data.int == 0x4e4f534a && length in 1..bytes.size - 28)
        val doc = Json.parseToJsonElement(String(bytes, 20, length, Charsets.UTF_8)).jsonObject
        val start = 28 + length
        require(data.getInt(start - 4) == 0x004e4942 && data.getInt(start - 8) == bytes.size - start)
        fun JsonObject.number(name: String) = getValue(name).jsonPrimitive.int
        fun JsonObject.array(name: String) = getValue(name).jsonArray
        fun JsonObject.entry(name: String, index: Int) = array(name)[index].jsonObject
        fun slice(index: Int): Slice {
            val view = doc.entry("bufferViews", index)
            require(view.number("buffer") == 0 && "byteStride" !in view)
            val offset = view["byteOffset"]?.jsonPrimitive?.int ?: 0
            val size = view.number("byteLength")
            require(offset >= 0 && size in 1..bytes.size - start - offset)
            return Slice(start + offset, size)
        }
        val segments = mutableListOf<Slice>()
        var end = 0
        fun offset(accessor: JsonObject, size: Int): Int {
            val view = slice(accessor.number("bufferView"))
            require((accessor["byteOffset"]?.jsonPrimitive?.int ?: 0) == 0)
            require(accessor.number("count").toLong() * size == view.length.toLong())
            val dest = (end + 3) and -4
            end = dest + view.length
            segments.add(view)
            return dest
        }
        var top = 0f
        var bottom = Float.POSITIVE_INFINITY
        var images: List<Slice>? = null
        fun image(ref: JsonElement): Slice {
            val texture = doc.entry("textures", ref.jsonObject.number("index"))
            return slice(doc.entry("images", texture.number("source")).number("bufferView"))
        }
        parts = doc.entry("scenes", doc.number("scene")).array("nodes").flatMap { item ->
            val node = doc.entry("nodes", item.jsonPrimitive.int)
            require(node.keys.all { it == "name" || it == "mesh" })
            doc.entry("meshes", node.number("mesh")).array("primitives").map { primitive ->
                val part = primitive.jsonObject
                val material = doc.entry("materials", part.number("material"))
                val pbr = material.getValue("pbrMetallicRoughness").jsonObject
                val color = pbr["baseColorTexture"]
                val finish = if (color != null) {
                    require(images == null)
                    images = listOf(color, material.getValue("normalTexture"), pbr.getValue("metallicRoughnessTexture")).map(::image)
                    floatArrayOf(0f, 0f, 0f, -1f)
                } else {
                    val rgb = pbr.array("baseColorFactor")
                    FloatArray(4) { if (it == 3) pbr.getValue("roughnessFactor").jsonPrimitive.float else rgb[it].jsonPrimitive.float }
                }
                val attrs = part.getValue("attributes").jsonObject
                val names = if (color != null) listOf("POSITION", "NORMAL", "TEXCOORD_0", "TANGENT")
                    else listOf("POSITION", "NORMAL")
                val attributes = names.map { name ->
                    val acc = doc.entry("accessors", attrs.number(name))
                    require(acc.number("componentType") == 5126)
                    if (name == "POSITION") {
                        top = maxOf(top, acc.array("max")[1].jsonPrimitive.float)
                        bottom = minOf(bottom, acc.array("min")[1].jsonPrimitive.float)
                    }
                    val width = when (name) { "TEXCOORD_0" -> 2; "TANGENT" -> 4; else -> 3 }
                    require(acc.getValue("type").jsonPrimitive.content == "VEC$width")
                    offset(acc, width * 4)
                }
                val indices = doc.entry("accessors", part.number("indices"))
                val type = indices.number("componentType")
                require(type == 5123 || type == 5125)
                Part(attributes, offset(indices, if (type == 5123) 2 else 4), indices.number("count"), type,
                    finish, pbr["metallicFactor"]?.jsonPrimitive?.float ?: 1f,
                    material["doubleSided"]?.jsonPrimitive?.boolean ?: false)
            }
        }
        require(bottom == 0f && top > 0 && top.isFinite())
        height = top
        maps = requireNotNull(images)
        // The GLB interleaves texture and buffer views. Pack just the geometry for the GPU.
        geometry = ByteBuffer.allocateDirect(end).order(ByteOrder.nativeOrder())
        for (view in segments) {
            geometry.position((geometry.position() + 3) and -4)
            geometry.put(bytes, view.offset, view.length)
        }
        geometry.flip()
    }
}
