package com.mejdi14.kmp_ar_playground

import java.io.File
import java.io.IOException

internal data class SavedScene(val exists: Boolean, val preset: SkylinePreset?)

/** Single private slot. Android's same-directory rename atomically replaces the old file. */
internal class AndroidPreset(directory: File) {
    private val scene = directory.resolve("skyline.json")
    private val pending = directory.resolve("skyline.tmp")

    fun read(): SavedScene = synchronized(monitor) {
        if (pending.exists()) pending.delete()
        val decoded = if (scene.length() in 1L..SkylinePresetCodec.MAX_BYTES.toLong()) {
            SkylinePresetCodec.decode(scene.readText())
        } else null
        SavedScene(scene.exists(), decoded)
    }

    fun save(preset: SkylinePreset) = synchronized(monitor) {
        val bytes = SkylinePresetCodec.encode(preset).encodeToByteArray()
        if (bytes.size > SkylinePresetCodec.MAX_BYTES) throw IOException()
        try {
            pending.outputStream().use {
                it.write(bytes)
                it.fd.sync()
            }
            if (!pending.renameTo(scene)) throw IOException()
        } finally {
            pending.delete()
        }
    }

    fun delete() = synchronized(monitor) {
        for (file in listOf(pending, scene)) if (file.exists() && !file.delete()) throw IOException()
    }

    private companion object {
        val monitor = Any()
    }
}
