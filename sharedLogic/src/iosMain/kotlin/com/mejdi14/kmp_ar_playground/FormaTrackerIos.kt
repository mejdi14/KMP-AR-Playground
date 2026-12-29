package com.mejdi14.kmp_ar_playground

import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.get
import kotlinx.cinterop.reinterpret
import platform.Foundation.NSData

/**
 * Swift entry point for [FormaTracker.track]. While the pixel buffer is
 * locked for reading, wrap plane 0 in Data(bytesNoCopy:count:deallocator:)
 * with .none and count = bytesPerRow * height. Use pixelStride 1, offset 0.
 * Reads finish before return, so the caller can then unlock the buffer.
 */
@OptIn(ExperimentalForeignApi::class)
fun FormaTracker.trackData(
    luma: NSData,
    rowStride: Int,
    pixelStride: Int,
    offset: Int,
    camera: FormaCamera,
    timestampMillis: Long,
): FormaPose? {
    val bytes = luma.bytes?.reinterpret<ByteVar>()
        ?: return track(byteArrayOf(), rowStride, pixelStride, offset, camera, timestampMillis)
    return process(rowStride, pixelStride, offset, luma.length.toLong(), camera, timestampMillis) {
        bytes[it]
    }
}
