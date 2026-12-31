package com.mejdi14.kmp_ar_playground

/** Aspect-fit the photo into a square. Overlay both markers in that same square. */
object FormaCatalog {
    val products: List<FormaProduct> = listOf(
        FormaProduct("halo", "Halo", "Table lamp", "Vermilion lacquer", "#e63716", 181, 846),
        FormaProduct("cove", "Cove", "Lounge chair", "Cobalt wool", "#2652ae", 302, 713, shadowRadius = 0.44f),
        FormaProduct("reed", "Reed", "Ribbed vase", "Sage stoneware", "#91a68a", 455, 568),
        FormaProduct("island", "Island", "Diorama", "Turquoise water", "#28b9b4", 127, 352, shadowRadius = 0.44f),
    )

    fun product(id: String): FormaProduct? = products.firstOrNull { it.id == id }
}

class FormaProduct internal constructor(
    val id: String,
    val name: String,
    val type: String,
    val finish: String,
    val colorHex: String,
    firstCode: Int,
    secondCode: Int,
    // Fraction of the photo width at 1×. Broad bases need a wider contact shadow.
    val shadowRadius: Float = 0.30f,
) {
    val topLeft = FormaMarker(firstCode, second = false)
    val bottomRight = FormaMarker(secondCode, second = true)
}

/**
 * All lengths are fractions of the photo width. Starting at (origin, origin)
 * from the photo's top left, fill a solid white [side] square. Draw black
 * cells at column/row offsets times [cellSize], without interpolation.
 * The 9×9 grid includes the one-cell white quiet zone on all four sides.
 */
class FormaMarker internal constructor(val code: Int, second: Boolean) {
    val gridSize = 9
    val cellSize = 0.028
    val side = gridSize * cellSize
    val origin = if (second) 1.0 - 0.012 - side else 0.012

    // In board coordinates, measure the black border, excluding the quiet zone.
    internal val start = origin + cellSize - 0.5
    internal val end = origin + side - cellSize - 0.5

    // Original ArUco dictionary. Each two-bit symbol selects one five-bit row.
    // Bit 0 in the packed payload is its top left white/black sample.
    internal val whiteBits: Int = run {
        val rows = intArrayOf(0b10000, 0b10111, 0b01001, 0b01110)
        var bits = 0
        for (y in 0..4) {
            val row = rows[(code shr (8 - 2 * y)) and 3]
            for (x in 0..4) {
                if (row and (16 shr x) != 0) bits = bits or (1 shl (5 * y + x))
            }
        }
        bits
    }

    fun isBlack(column: Int, row: Int): Boolean {
        if (column !in 1..7 || row !in 1..7) return false
        if (column == 1 || column == 7 || row == 1 || row == 7) return true
        val index = (row - 2) * 5 + column - 2
        return whiteBits and (1 shl index) == 0
    }
}
