package com.mejdi14.kmp_ar_playground

/** Sphere in Las Vegas is 366 ft tall including the base and 516 ft across.
 * Keep the display spherical at every placement scale. Local +Y points up.
 */
object SphereProfile {
    // Both apps use the original procedural sphere. Enable only for mesh comparisons.
    const val USE_IMPORTED_MESH = false
    const val CENTER_ABOVE_GROUND = 2.0 * 366.0 / 516.0 - 1.0 // in radii
    // Keep the entire open eye above the lower rim at neutral gaze.
    const val CUT = -0.36f
    const val BASE_HEIGHT = CENTER_ABOVE_GROUND.toFloat() + CUT
}
