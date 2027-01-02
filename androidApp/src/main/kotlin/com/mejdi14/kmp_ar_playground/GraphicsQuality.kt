package com.mejdi14.kmp_ar_playground

internal enum class GraphicsQuality(val label: String, val mode: Float) {
    AUTO("Auto", 0f), PERFORMANCE("Performance", -1f), BALANCED("Balanced", -1f),
    HIGH("High", 1f), ULTRA("Ultra", 2f);

    fun size(pixels: Int): Int = when (this) {
        PERFORMANCE -> pixels * 2 / 3
        BALANCED -> pixels * 85 / 100
        ULTRA -> pixels * 3 / 2
        else -> pixels
    }.coerceAtLeast(1)

    fun supported(width: Int, height: Int, maxDimension: Int): GraphicsQuality {
        // Bound the supersampled color and depth surfaces to 12 megapixels.
        if (this == ULTRA && (size(width).toLong() * size(height) > 12_000_000 ||
                size(maxOf(width, height)) > maxDimension)) return HIGH
        return this
    }
}

// Measure submitted building frames, independent of ARCore camera cadence.
internal class GraphicsPacing {
    private var automatic = GraphicsQuality.HIGH
    private var start = 0L
    private var last = 0L
    private var frames = 0
    private var slow = 0
    private var fast = 0

    fun sample(request: GraphicsQuality, now: Long): GraphicsQuality {
        if (request != GraphicsQuality.AUTO || last == 0L || now - last !in 1..500_000_000L) {
            start = now
            frames = 0
            slow = 0
            fast = 0
        } else {
            frames++
            val elapsed = now - start
            if (elapsed >= 1_000_000_000L) {
                val rate = frames * 1e9 / elapsed
                slow = if (rate < 53) slow + 1 else 0
                fast = if (rate >= 57) fast + 1 else 0
                if (slow >= 2 || fast >= 10) {
                    automatic = when (automatic) {
                        GraphicsQuality.HIGH -> if (slow >= 2) GraphicsQuality.BALANCED else automatic
                        GraphicsQuality.PERFORMANCE -> if (fast >= 10) GraphicsQuality.BALANCED else automatic
                        else -> if (slow >= 2) GraphicsQuality.PERFORMANCE else GraphicsQuality.HIGH
                    }
                    slow = 0
                    fast = 0
                }
                frames = 0
                start = now
            }
        }
        last = now
        return if (request == GraphicsQuality.AUTO) automatic else request
    }
}
