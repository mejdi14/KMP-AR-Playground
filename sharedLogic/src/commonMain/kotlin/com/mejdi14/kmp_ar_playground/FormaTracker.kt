package com.mejdi14.kmp_ar_playground

private const val HOLD_MILLIS = 240L
private const val PARTIAL_MILLIS = 450L
private const val HANDHELD_PARTIAL_MILLIS = 900L
private const val HANDHELD_HOLD_MILLIS = 260L
private const val HANDHELD_EXPIRY_MILLIS = 420L

/**
 * Snapshot for a renderer. Treat both column-major matrices as read-only.
 * Units are square photo widths, not meters. The board origin is the center
 * of the photo with +X right, +Z toward the bottom edge and +Y out of the
 * screen. Both matrices map directly into [camera]'s display camera space.
 *
 * [boardToCamera] is rigid and can place a contact shadow on the image.
 * [modelToCamera] already includes a 0.085 lift along +Y and uniform 0.64
 * scale. Supply a +Y-up mesh with its base centered at (0,0,0) and longest
 * dimension 1. Use [FormaCamera.projection] with the same preview crop.
 */
class FormaPose internal constructor(
    val product: FormaProduct,
    val camera: FormaCamera,
    val timestampMillis: Long,
    val markerCount: Int,
    internal val transform: FormaTransform,
    private val handheld: Boolean = false,
) {
    val boardToCamera: FloatArray = transform.matrix(lift = 0.0, scale = 1.0)
    val modelToCamera: FloatArray = transform.matrix(lift = 0.085, scale = 0.64)

    /** Check every draw, even when frames stop. Use the same monotonic clock as track. */
    fun isFresh(nowMillis: Long): Boolean = visibility(nowMillis) > 0f

    /** Opacity for both model and shadow, measured from the last accepted observation. */
    fun visibility(nowMillis: Long): Float {
        if (nowMillis < timestampMillis) return 0f
        val age = nowMillis - timestampMillis
        if (!handheld) return if (age <= HOLD_MILLIS) 1f else 0f
        return when {
            age <= HANDHELD_HOLD_MILLIS -> 1f
            age >= HANDHELD_EXPIRY_MILLIS -> 0f
            else -> (HANDHELD_EXPIRY_MILLIS - age).toFloat() /
                (HANDHELD_EXPIRY_MILLIS - HANDHELD_HOLD_MILLIS)
        }
    }
}

/** Opt in to bounded one-marker tilt correction and a short fade through tracking gaps. */
fun handheldFormaTracker(): FormaTracker = FormaTracker(handheld = true)

/**
 * Confine each tracker and reset() to a single serial camera worker. Drop
 * queued frames if the worker is busy. Only pass the resulting snapshot to
 * the renderer. Reset when pausing, replacing the camera or changing clocks.
 */
class FormaTracker internal constructor(private val handheld: Boolean) {
    constructor() : this(handheld = false)

    private val detector = FormaDetector()
    private var lastFrame = -1L
    private var lastPair: FormaPose? = null
    private var locked: FormaPose? = null

    fun reset() {
        lastFrame = -1L
        lastPair = null
        locked = null
    }

    /**
     * Read unsigned 8-bit luma at offset + y * rowStride + x * pixelStride,
     * in bytes, synchronously. The source buffer is never retained. Pass
     * strictly increasing, nonnegative monotonic milliseconds at capture.
     * A missing or malformed frame can briefly return the previous snapshot
     * with its original timestamp. Null means hide the model.
     */
    fun track(
        luma: ByteArray,
        rowStride: Int,
        pixelStride: Int,
        offset: Int,
        camera: FormaCamera,
        timestampMillis: Long,
    ): FormaPose? = process(rowStride, pixelStride, offset, luma.size.toLong(), camera, timestampMillis) {
        luma[it]
    }

    internal inline fun process(
        rowStride: Int,
        pixelStride: Int,
        offset: Int,
        byteCount: Long,
        camera: FormaCamera,
        timestampMillis: Long,
        read: (Int) -> Byte,
    ): FormaPose? {
        if (timestampMillis <= lastFrame) return locked
        lastFrame = timestampMillis
        if (!camera.valid) {
            locked = null
            lastPair = null
            return null
        }
        locked = locked?.takeIf {
            it.isFresh(timestampMillis) && it.camera.rotationDegrees == camera.rotationDegrees &&
                it.camera.width == camera.width && it.camera.height == camera.height
        }
        if (locked == null) lastPair = null
        val markers = detector.detect(
            camera.width, camera.height, rowStride, pixelStride, offset, byteCount, read,
        )
        return update(camera, timestampMillis, markers)
    }

    private fun update(
        camera: FormaCamera,
        now: Long,
        markers: Map<FormaMarker, Array<FormaPoint>>,
    ): FormaPose? {
        val previous = locked
        // Prefer a complete pair. Never assemble a pair across frames or
        // products, and keep an existing lock if both boards are in view.
        fun paired(p: FormaProduct) = p.topLeft in markers && p.bottomRight in markers
        val pair = previous?.product?.takeIf(::paired) ?: FormaCatalog.products.firstOrNull(::paired)
        val product = pair ?: previous?.product ?: return null
        if (pair == null) {
            val anchor = lastPair ?: return previous
            val limit = if (handheld) HANDHELD_PARTIAL_MILLIS else PARTIAL_MILLIS
            if (anchor.product !== product || now - anchor.timestampMillis > limit) return previous
            if (product.topLeft !in markers && product.bottomRight !in markers) return previous
        }

        val continuing = previous?.takeIf { it.product === product }
        val measured = estimateFormaTransform(
            camera, product, markers, continuing?.transform,
            pairedAnchor = if (handheld && pair == null) lastPair?.transform else null,
        ) ?: return previous
        val pose = continuing?.let { it.transform.smooth(measured, now - it.timestampMillis) } ?: measured
        val snapshot = FormaPose(product, camera, now, if (pair == null) 1 else 2, pose, handheld)
        if (pair != null) lastPair = snapshot
        locked = snapshot
        return snapshot
    }
}
