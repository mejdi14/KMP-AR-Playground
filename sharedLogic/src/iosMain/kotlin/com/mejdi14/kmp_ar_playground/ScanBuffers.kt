@file:OptIn(ExperimentalForeignApi::class)

package com.mejdi14.kmp_ar_playground

import kotlinx.cinterop.COpaquePointer
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.FloatVar
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.convert
import kotlinx.cinterop.plus
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.usePinned
import platform.posix.memcpy

/** One copy of [count] image bytes, instead of one call from Swift for each of them. */
fun imageBytes(source: COpaquePointer, count: Int): ByteArray = ByteArray(count).also { bytes ->
    if (count > 0) bytes.usePinned { memcpy(it.addressOf(0), source, count.convert()) }
}

/** Panels first, then lines. [target] needs room for both lists. */
fun BlueprintFrame.copyDrawing(target: COpaquePointer) {
    val start = target.reinterpret<FloatVar>()
    fun put(values: FloatArray, offset: Int) {
        if (values.isNotEmpty()) values.usePinned { memcpy(start + offset, it.addressOf(0), (values.size * 4).convert()) }
    }
    put(panels, 0)
    put(lines, panels.size)
}
