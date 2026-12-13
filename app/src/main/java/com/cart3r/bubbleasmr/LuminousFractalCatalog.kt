package com.cart3r.bubbleasmr

/** Complete 67-preset catalog from the supplied Luminous Realms list.
 * engineId selects a bounded 2D complex-plane implementation; variantId changes
 * constants/transform behavior so repeated entries are not aliases.
 */
internal data class LuminousFractalPreset(
    val id: Int, val name: String, val family: String, val engineId: Int, val variantId: Int,
    val moodWeights: IntArray
 )

internal object LuminousFractalCatalog {
    val all: List<LuminousFractalPreset> = listOf(
        LuminousFractalPreset(0, "Mandelbrot Set", "Core", 5, 0, intArrayOf(5, 3, 4, 4, 4, 5)),
        LuminousFractalPreset(1, "Burning Ship", "Core", 0, 0, intArrayOf(5, 3, 4, 4, 4, 5)),
        LuminousFractalPreset(2, "Tricorn (Mandelbar)", "Core", 1, 0, intArrayOf(5, 3, 4, 4, 4, 5)),
        LuminousFractalPreset(3, "Julia Set", "Julia", 6, 0, intArrayOf(4, 5, 4, 4, 5, 5)),
        LuminousFractalPreset(4, "Phoenix Julia A", "Julia", 3, 0, intArrayOf(4, 5, 4, 4, 5, 5)),
        LuminousFractalPreset(5, "Phoenix Julia B", "Julia", 3, 1, intArrayOf(4, 5, 4, 4, 5, 5)),
        LuminousFractalPreset(6, "Burning Ship Julia A", "Julia", 0, 1, intArrayOf(4, 5, 4, 4, 5, 5)),
        LuminousFractalPreset(7, "Burning Ship Julia B", "Julia", 0, 2, intArrayOf(4, 5, 4, 4, 5, 5)),
        LuminousFractalPreset(8, "Burning Ship Julia C", "Julia", 0, 3, intArrayOf(4, 5, 4, 4, 5, 5)),
        LuminousFractalPreset(9, "Dendrite Julia", "Julia", 6, 1, intArrayOf(4, 5, 4, 4, 5, 5)),
        LuminousFractalPreset(10, "San Marco Dragon Julia", "Julia", 6, 2, intArrayOf(4, 5, 4, 4, 5, 5)),
        LuminousFractalPreset(11, "Tricorn Julia", "Julia", 1, 1, intArrayOf(4, 5, 4, 4, 5, 5)),
        LuminousFractalPreset(12, "Celtic Julia", "Julia", 11, 1, intArrayOf(4, 5, 4, 4, 5, 5)),
        LuminousFractalPreset(13, "Buffalo Julia", "Julia", 12, 1, intArrayOf(4, 5, 4, 4, 5, 5)),
        LuminousFractalPreset(14, "Perpendicular Julia", "Julia", 20, 0, intArrayOf(4, 5, 4, 4, 5, 5)),
        LuminousFractalPreset(15, "Cubic Julia", "Julia", 2, 1, intArrayOf(4, 5, 4, 4, 5, 5)),
        LuminousFractalPreset(16, "Quartic Julia A", "Julia", 7, 1, intArrayOf(4, 5, 4, 4, 5, 5)),
        LuminousFractalPreset(17, "Quartic Julia B", "Julia", 7, 2, intArrayOf(4, 5, 4, 4, 5, 5)),
        LuminousFractalPreset(18, "Quartic Julia C", "Julia", 7, 3, intArrayOf(4, 5, 4, 4, 5, 5)),
        LuminousFractalPreset(19, "Douady Rabbit Julia", "Julia", 16, 0, intArrayOf(4, 5, 4, 4, 5, 5)),
        LuminousFractalPreset(20, "Glynn Julia A", "Julia", 21, 0, intArrayOf(4, 5, 4, 4, 5, 5)),
        LuminousFractalPreset(21, "Glynn Julia B", "Julia", 21, 1, intArrayOf(4, 5, 4, 4, 5, 5)),
        LuminousFractalPreset(22, "Sine Julia A", "Julia", 10, 1, intArrayOf(4, 5, 4, 4, 5, 5)),
        LuminousFractalPreset(23, "Sine Julia B", "Julia", 10, 2, intArrayOf(4, 5, 4, 4, 5, 5)),
        LuminousFractalPreset(24, "Mandelbar Julia", "Julia", 1, 2, intArrayOf(4, 5, 4, 4, 5, 5)),
        LuminousFractalPreset(25, "Rational Julia Lace", "Julia", 22, 0, intArrayOf(4, 5, 4, 4, 5, 5)),
        LuminousFractalPreset(26, "Nova Julia Bloom", "Julia", 15, 1, intArrayOf(4, 5, 4, 4, 5, 5)),
        LuminousFractalPreset(27, "Zubieta Julia A", "Julia", 6, 3, intArrayOf(4, 5, 4, 4, 5, 5)),
        LuminousFractalPreset(28, "Zubieta Julia B", "Julia", 6, 4, intArrayOf(4, 5, 4, 4, 5, 5)),
        LuminousFractalPreset(29, "Cubic Multibrot", "Power", 2, 0, intArrayOf(5, 3, 5, 4, 5, 5)),
        LuminousFractalPreset(30, "Quartic Multibrot", "Power", 7, 0, intArrayOf(5, 3, 5, 4, 5, 5)),
        LuminousFractalPreset(31, "Quintic Multibrot", "Power", 8, 0, intArrayOf(5, 3, 5, 4, 5, 5)),
        LuminousFractalPreset(32, "Octic Multibrot", "Power", 9, 0, intArrayOf(5, 3, 5, 4, 5, 5)),
        LuminousFractalPreset(33, "Celtic Mandelbrot", "Folded", 11, 0, intArrayOf(4, 5, 4, 5, 5, 5)),
        LuminousFractalPreset(34, "Buffalo", "Folded", 12, 0, intArrayOf(4, 5, 4, 5, 5, 5)),
        LuminousFractalPreset(35, "Cubic Celtic", "Folded", 23, 0, intArrayOf(4, 5, 4, 5, 5, 5)),
        LuminousFractalPreset(36, "Cubic Buffalo", "Folded", 24, 0, intArrayOf(4, 5, 4, 5, 5, 5)),
        LuminousFractalPreset(37, "Celtic Heart", "Folded", 23, 1, intArrayOf(4, 5, 4, 5, 5, 5)),
        LuminousFractalPreset(38, "Cubic Burning Ship", "Folded", 25, 0, intArrayOf(4, 5, 4, 5, 5, 5)),
        LuminousFractalPreset(39, "Quartic Burning Ship", "Folded", 26, 0, intArrayOf(4, 5, 4, 5, 5, 5)),
        LuminousFractalPreset(40, "Perpendicular Mandelbrot", "Perpendicular", 20, 0, intArrayOf(5, 3, 4, 3, 5, 4)),
        LuminousFractalPreset(41, "Perpendicular Buffalo", "Perpendicular", 20, 1, intArrayOf(5, 3, 4, 3, 5, 4)),
        LuminousFractalPreset(42, "Perpendicular Burning Ship", "Perpendicular", 20, 2, intArrayOf(5, 3, 4, 3, 5, 4)),
        LuminousFractalPreset(43, "Lambda Mandelbrot", "Dynamic", 27, 0, intArrayOf(4, 4, 5, 3, 5, 5)),
        LuminousFractalPreset(44, "Spider", "Dynamic", 28, 0, intArrayOf(4, 4, 5, 3, 5, 5)),
        LuminousFractalPreset(45, "Sine Mandelbrot", "Transcendental", 10, 0, intArrayOf(3, 5, 4, 4, 5, 5)),
        LuminousFractalPreset(46, "Cosine Mandelbrot", "Transcendental", 17, 0, intArrayOf(3, 5, 4, 4, 5, 5)),
        LuminousFractalPreset(47, "Exponential Mandelbrot", "Transcendental", 18, 0, intArrayOf(3, 5, 4, 4, 5, 5)),
        LuminousFractalPreset(48, "Mandelbox 2D", "Box Fold", 29, 0, intArrayOf(4, 3, 5, 4, 5, 5)),
        LuminousFractalPreset(49, "Cubic Mandelbar", "Mandelbar", 30, 0, intArrayOf(5, 3, 4, 4, 5, 5)),
        LuminousFractalPreset(50, "Magnet Type I", "Rational", 13, 0, intArrayOf(3, 5, 4, 5, 5, 5)),
        LuminousFractalPreset(51, "Magnet Type II", "Rational", 31, 0, intArrayOf(3, 5, 4, 5, 5, 5)),
        LuminousFractalPreset(52, "Feather", "Rational", 32, 0, intArrayOf(3, 5, 4, 5, 5, 5)),
        LuminousFractalPreset(53, "Rational Mandelbrot Lace", "Rational", 22, 1, intArrayOf(3, 5, 4, 5, 5, 5)),
        LuminousFractalPreset(54, "Newton Cubic", "Basins", 4, 0, intArrayOf(3, 4, 5, 5, 4, 5)),
        LuminousFractalPreset(55, "Nova", "Basins", 15, 0, intArrayOf(3, 4, 5, 5, 4, 5)),
        LuminousFractalPreset(56, "Newton Quartic", "Basins", 14, 0, intArrayOf(3, 4, 5, 5, 4, 5)),
        LuminousFractalPreset(57, "Relaxed Newton Spiral", "Basins", 33, 0, intArrayOf(3, 4, 5, 5, 4, 5)),
        LuminousFractalPreset(58, "Relaxed Newton Storm", "Basins", 33, 1, intArrayOf(3, 4, 5, 5, 4, 5)),
        LuminousFractalPreset(59, "Halley Cubic", "Basins", 34, 0, intArrayOf(3, 4, 5, 5, 4, 5)),
        LuminousFractalPreset(60, "Newton Quintic", "Basins", 35, 0, intArrayOf(3, 4, 5, 5, 4, 5)),
        LuminousFractalPreset(61, "Orbit Trap Mandelbrot", "Orbit Trap", 5, 1, intArrayOf(5, 5, 5, 5, 5, 5)),
        LuminousFractalPreset(62, "Orbit Trap Flower", "Orbit Trap", 36, 0, intArrayOf(5, 5, 5, 5, 5, 5)),
        LuminousFractalPreset(63, "Orbit Trap Lotus", "Orbit Trap", 36, 1, intArrayOf(5, 5, 5, 5, 5, 5)),
        LuminousFractalPreset(64, "Orbit Trap Rose Julia", "Orbit Trap", 36, 2, intArrayOf(5, 5, 5, 5, 5, 5)),
        LuminousFractalPreset(65, "Orbit Trap Star", "Orbit Trap", 36, 3, intArrayOf(5, 5, 5, 5, 5, 5)),
        LuminousFractalPreset(66, "Orbit Trap Web", "Orbit Trap", 36, 4, intArrayOf(5, 5, 5, 5, 5, 5))
    )
    const val COUNT = 67
    fun byId(id: Int): LuminousFractalPreset = all[id.coerceIn(0, COUNT - 1)]
    /** Weighted random permutation without replacement: every one of the 67 presets
     * appears exactly once per cycle, while the selected color mood biases the order.
     */
    fun weightedOrder(mood: Int, seed: Int): IntArray {
        val selectedMood = mood.coerceIn(0, 5)
        val random = kotlin.random.Random(seed)
        return all.sortedBy { preset ->
            val u = (1.0 - random.nextDouble()).coerceAtLeast(1.0e-9)
            -kotlin.math.ln(u) / preset.moodWeights[selectedMood].coerceAtLeast(1)
        }.map { it.id }.toIntArray()
    }

    fun weightedIds(mood: Int, random01: Float): Int {
        val m = mood.coerceIn(0, 5)
        val total = all.sumOf { it.moodWeights[m] }
        var ticket = (random01.coerceIn(0f, 0.999999f) * total).toInt()
        for (preset in all) { ticket -= preset.moodWeights[m]; if (ticket < 0) return preset.id }
        return all.last().id
    }
}
