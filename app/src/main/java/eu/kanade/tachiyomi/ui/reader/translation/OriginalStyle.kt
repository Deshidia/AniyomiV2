package eu.kanade.tachiyomi.ui.reader.translation

/**
 * Lettering style of the original text of one group, measured on the page image before it is
 * erased: weight (bold), slant (italic) and the glyph size. The translated text is drawn with
 * the closest matching style.
 */
class OriginalStyle(
    val bold: Boolean,
    val italic: Boolean,
    /** Median glyph size of the original lines, in page pixels (0 when unknown). */
    val linePx: Int,
) {
    companion object {
        val DEFAULT = OriginalStyle(bold = false, italic = false, linePx = 0)
    }
}

/** Measures the original lettering style from the ink pixels of every text group. */
object OriginalStyleDetector {

    /** Luminance distance from the background that counts as ink. */
    private const val INK_CONTRAST = 70

    /** Median stroke width above this fraction of the glyph size is considered bold. */
    private const val BOLD_STROKE_RATIO = 0.125f

    /** Shear above this that makes the stems upright means the lettering is italic. */
    private const val ITALIC_SLOPE = 0.15f

    private const val MIN_RUNS_FOR_BOLD = 24
    private const val MIN_INK_FOR_ITALIC = 200
    private const val MAX_SAMPLE_POINTS = 480_000

    fun detect(img: Pixels, groups: List<TextGroup>): List<OriginalStyle> =
        groups.map { detectOne(img, it) }

    private fun detectOne(img: Pixels, group: TextGroup): OriginalStyle {
        val boxes = group.texts
        if (boxes.isEmpty()) return OriginalStyle.DEFAULT

        val heights = boxes.map { it[3] - it[1] }.sorted()
        val widths = boxes.map { it[2] - it[0] }.sorted()
        val medH = heights[heights.size / 2]
        val medW = widths[widths.size / 2]
        if (medH < 6 || medW < 4) return OriginalStyle.DEFAULT

        // Vertical columns (Japanese): the glyph size is the column width, not the height.
        val vertical = medH > medW * 1.3f
        val glyphPx = (if (vertical) medW else medH).coerceAtLeast(4)

        var x1 = Int.MAX_VALUE
        var y1 = Int.MAX_VALUE
        var x2 = Int.MIN_VALUE
        var y2 = Int.MIN_VALUE
        for (b in boxes) {
            if (b[0] < x1) x1 = b[0]
            if (b[1] < y1) y1 = b[1]
            if (b[2] > x2) x2 = b[2]
            if (b[3] > y2) y2 = b[3]
        }
        x1 = x1.coerceIn(0, img.width - 1)
        x2 = x2.coerceIn(0, img.width - 1)
        y1 = y1.coerceIn(0, img.height - 1)
        y2 = y2.coerceIn(0, img.height - 1)
        val regionW = x2 - x1 + 1
        val regionH = y2 - y1 + 1
        if (regionW < 4 || regionH < 4) return OriginalStyle.DEFAULT

        // Adaptive sampling step to stay inside the CPU budget.
        var step = 1
        while ((regionW / step) * (regionH / step) > MAX_SAMPLE_POINTS) step *= 2
        val gw = regionW / step
        val gh = regionH / step

        val luma = ByteArray(gw * gh)
        for (gy in 0 until gh) {
            val row = (y1 + gy * step) * img.width
            val base = gy * gw
            for (gx in 0 until gw) {
                val p = img.data[row + x1 + gx * step]
                val r = (p shr 16) and 0xFF
                val g = (p shr 8) and 0xFF
                val b = p and 0xFF
                luma[base + gx] = ((r * 3 + g * 6 + b) / 10).toByte()
            }
        }

        // Background = most common luminance (text pixels are always a minority).
        val histogram = IntArray(256)
        for (v in luma) histogram[v.toInt() and 0xFF]++
        var bg = 255
        var bestCount = -1
        for (i in 0..255) {
            if (histogram[i] > bestCount) {
                bestCount = histogram[i]
                bg = i
            }
        }

        // Ink can be darker (dark text) or lighter (white text on a dark bubble) than the bg.
        val darkCut = (bg - INK_CONTRAST).coerceIn(0, 255)
        val lightCut = (bg + INK_CONTRAST).coerceIn(0, 255)
        var darkCount = 0
        for (i in 0..darkCut) darkCount += histogram[i]
        var lightCount = 0
        for (i in lightCut..255) lightCount += histogram[i]
        val darkText = darkCount >= lightCount
        val inkCount = if (darkText) darkCount else lightCount
        val total = gw * gh
        // Less than ~2% of ink: too little to measure anything.
        if (inkCount * 50 < total) return OriginalStyle(bold = false, italic = false, linePx = glyphPx)

        fun isInk(l: Int): Boolean = if (darkText) l <= darkCut else l >= lightCut

        // Horizontal ink runs per row estimate the stroke width.
        val runs = ArrayList<Int>(512)
        val inkX = ArrayList<Int>(1024)
        val inkY = ArrayList<Int>(1024)
        for (gy in 0 until gh) {
            val base = gy * gw
            var run = 0
            for (gx in 0 until gw) {
                if (isInk(luma[base + gx].toInt() and 0xFF)) {
                    run++
                    inkX.add(gx)
                    inkY.add(gy)
                } else if (run > 0) {
                    runs.add(run)
                    run = 0
                }
            }
            if (run > 0) runs.add(run)
        }

        var bold = false
        if (runs.size >= MIN_RUNS_FOR_BOLD) {
            runs.sort()
            val medianRun = runs[runs.size / 2].toFloat() * step
            bold = medianRun / glyphPx > BOLD_STROKE_RATIO
        }

        // Slant: shear the ink back to upright for every candidate slant; the real slant is the
        // one that aligns the vertical stems, which concentrates the column ink profile. Unlike
        // row centroids, this ignores how tall and short letters are distributed along the line.
        var italic = false
        if (!vertical && inkX.size >= MIN_INK_FOR_ITALIC) {
            val profile = DoubleArray(gw + 32)
            var bestK = 0f
            var bestScore = -1.0
            var k = -0.45f
            while (k <= 0.451f) {
                java.util.Arrays.fill(profile, 0.0)
                val half = gh / 2f
                for (i in inkX.indices) {
                    val x = (inkX[i] + k * (inkY[i] - half)).toInt()
                    if (x in profile.indices) profile[x]++
                }
                var sum = 0.0
                var squared = 0.0
                for (v in profile) {
                    sum += v
                    squared += v * v
                }
                val score = if (sum > 0.0) squared / sum else 0.0
                if (score > bestScore) {
                    bestScore = score
                    bestK = k
                }
                k += 0.05f
            }
            // A right leaning (italic) lettering puts the top of the glyphs to the right, so it
            // needs a positive shear to become upright.
            italic = bestK >= ITALIC_SLOPE
        }

        return OriginalStyle(bold = bold, italic = italic, linePx = glyphPx)
    }
}
