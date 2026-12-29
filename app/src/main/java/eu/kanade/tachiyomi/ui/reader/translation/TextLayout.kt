package eu.kanade.tachiyomi.ui.reader.translation

import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/** Result of laying out one translated text inside its bubble/box. */
class TextLayout(
    val px: Int,
    val lines: List<String>,
    val lh: Float,
    val cx: Float,
    val cy: Float,
)

/**
 * Text layout inside a bubble: finds the largest font size that fits and, with that size, the
 * most balanced line breaking (the narrowest wrap width that keeps the same number of lines).
 * Each line must fit the real width of the bubble at its height, centered on the centroid.
 * Faithful Kotlin port of `koharuLayout` from the Koharu Web extension (`shared.js`).
 */
object TextLayouter {

    private const val LH = 1.12f

    private val CJK = Regex("[\\u3040-\\u30ff\\u3400-\\u9fff\\uac00-\\ud7af]")

    /**
     * @param text translated text to place
     * @param bubble bubble box (or null for loose text)
     * @param box box of the region (bubble bbox or loose text box, possibly widened)
     * @param profile bubble rows (y, left x, right x) or null
     * @param center centroid of the bubble or null
     * @param measure width in pixels of [text] at font size px
     * @param bounds [width, height] of the page image
     * @param obstacles boxes of the other regions of the page
     * @param maxPx hard cap of the font size
     */
    fun layout(
        text: String,
        bubble: Box?,
        box: Box,
        profile: List<Triple<Int, Int, Int>>?,
        center: FloatArray?,
        measure: (Int, String) -> Float,
        bounds: IntArray?,
        obstacles: List<Box>,
        maxPx: Int,
    ): TextLayout {
        val cjk = CJK.containsMatchIn(text)
        var x1 = box[0].toFloat()
        var y1 = box[1].toFloat()
        var x2 = box[2].toFloat()
        var y2 = box[3].toFloat()
        if (bubble == null) {
            // Loose text (e.g. a vertical column): widen towards an approximate square, without
            // leaving the image or invading neighboring regions that overlap vertically.
            val w = x2 - x1
            val h = y2 - y1
            val total = max(w, min(max(h * 0.9f, w * 1.6f), w * 5f)) - w
            var lo = bounds?.let { 0f } ?: Float.NEGATIVE_INFINITY
            var hi = bounds?.get(0)?.toFloat() ?: Float.POSITIVE_INFINITY
            for (o in obstacles) {
                if (o[1] >= y2 || o[3] <= y1) continue
                val ox1 = o[0].toFloat()
                val oy1 = o[1].toFloat()
                val ox2 = o[2].toFloat()
                val oy2 = o[3].toFloat()
                if (ox1 <= x1 && ox2 >= x2) {
                    lo = max(lo, x1 - 2f)
                    hi = min(hi, x2 + 2f)
                } else if (ox2 <= x1 || (ox1 + ox2) / 2f < (x1 + x2) / 2f) {
                    lo = max(lo, ox2)
                } else {
                    hi = min(hi, ox1)
                }
            }
            val roomL = max(0f, x1 - (lo + 2f))
            val roomR = max(0f, hi - 2f - x2)
            var gl = min(total / 2f, roomL)
            val gr = min(total - gl, roomR)
            gl = min(total - gr, roomL)
            x1 -= gl
            x2 += gr
        }
        val cx = center?.get(0) ?: (x1 + x2) / 2f
        val cy = center?.get(1) ?: (y1 + y2) / 2f

        val avail: (Float, Float) -> Float = avail@{ ya, yb ->
            if (ya < y1 - 1f || yb > y2 + 1f) return@avail 0f
            if (bubble == null) return@avail x2 - x1 - 12f
            if (profile == null) {
                // Bubble without mask: approximate with an ellipse.
                val dy = max(abs(ya - cy), abs(yb - cy))
                return@avail (x2 - x1) * sqrt(max(0f, 1f - (dy / ((y2 - y1) / 2f)).pow2())) * 0.9f
            }
            var left = Float.NEGATIVE_INFINITY
            var right = Float.POSITIVE_INFINITY
            var any = false
            for ((y, xl, xr) in profile) {
                if (y >= ya && y <= yb) {
                    left = max(left, xl.toFloat())
                    right = min(right, xr.toFloat())
                    any = true
                }
            }
            if (!any) {
                val mid = (ya + yb) / 2f
                val nearest = profile.minByOrNull { abs(it.first - mid) }
                if (nearest != null) {
                    left = nearest.second.toFloat()
                    right = nearest.third.toFloat()
                }
            }
            max(0f, 2f * min(cx - left, right - cx) * 0.9f)
        }

        fun fits(px: Int, lines: List<String>): Boolean {
            val lh = px * LH
            val top = cy - lines.size * lh / 2f
            for ((i, line) in lines.withIndex()) {
                if (measure(px, line) > avail(top + i * lh, top + (i + 1) * lh)) return false
            }
            return true
        }

        val maxW = x2 - x1

        fun wrap(tokens: List<String>, sep: String, px: Int, ww: Float): List<String> {
            val lines = mutableListOf<String>()
            var cur = ""
            for (t in tokens) {
                val next = if (cur.isEmpty()) t else cur + sep + t
                if (cur.isEmpty() || measure(px, next) <= ww) {
                    cur = next
                } else {
                    lines.add(cur)
                    cur = t
                }
            }
            lines.add(cur)
            return lines
        }

        fun solve(tokens: List<String>, sep: String): TextLayout? {
            val maxPxLocal = min(if (maxPx > 0) maxPx else 72, floor((y2 - y1) / LH).toInt())
            var px = maxPxLocal
            while (px >= 9) {
                var best: List<String>? = null
                var ww = maxW
                while (ww >= px * 2f) {
                    val lines = wrap(tokens, sep, px, ww)
                    if (lines.size * px * LH > y2 - y1) break
                    val ok = fits(px, lines)
                    val currentBest = best
                    if (currentBest != null) {
                        if (lines.size != currentBest.size || !ok) break
                        best = lines
                    } else if (ok) {
                        best = lines
                    }
                    ww *= 0.96f
                }
                val result = best
                if (result != null) return TextLayout(px, result, px * LH, cx, cy)
                px--
            }
            return null
        }

        val words = if (cjk) text.map { it.toString() } else text.split(Regex("\\s+"))
        return solve(words, if (cjk) "" else " ")
            ?: solve(text.map { it.toString() }, "")
            // No room anywhere: minimum size and box width; the text grows vertically instead of
            // overflowing sideways and invading the neighbors.
            ?: TextLayout(
                px = 9,
                lines = wrap(text.map { it.toString() }, "", 9, max(12f, maxW - (if (bubble != null) 0f else 12f))),
                lh = 9 * LH,
                cx = cx,
                cy = cy,
            )
    }

    private fun Float.pow2(): Float = this * this

    /**
     * Spreads overlapping boxes (e.g. two adjacent loose vertical text columns).
     * [flex] marks the boxes that may shrink (loose text; bubbles never do). Port of
     * `koharuSeparate` from the extension.
     */
    fun separate(rects: List<Box>, flex: List<Boolean>): List<Box> {
        val r = rects.map { it.copyOf() }
        for (i in r.indices) {
            for (j in i + 1 until r.size) {
                val a = r[i]
                val b = r[j]
                val ix = min(a[2], b[2]) - max(a[0], b[0])
                val iy = min(a[3], b[3]) - max(a[1], b[1])
                if (ix <= 0 || iy <= 0 || (!flex[i] && !flex[j])) continue
                val k = if (ix < iy) 0 else 1
                val aFirst = (a[k] + a[k + 2]) / 2f <= (b[k] + b[k + 2]) / 2f
                val p = if (aFirst) a else b
                val q = if (aFirst) b else a
                val fp = if (aFirst) flex[i] else flex[j]
                val fq = if (aFirst) flex[j] else flex[i]
                val mid = if (fp && fq) (p[k + 2] + q[k]) / 2f else if (fp) q[k].toFloat() else p[k + 2].toFloat()
                if ((if (fp) mid else p[k + 2].toFloat()) - p[k] < 8f || q[k + 2] - (if (fq) mid else q[k].toFloat()) < 8f) continue
                if (fp) p[k + 2] = mid.toInt()
                if (fq) q[k] = mid.toInt()
            }
        }
        return r
    }
}
