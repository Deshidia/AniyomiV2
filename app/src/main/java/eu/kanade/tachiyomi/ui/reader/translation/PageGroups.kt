package eu.kanade.tachiyomi.ui.reader.translation

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Grouping of the OCR lines into speech bubbles and text blocks, in reading order.
 *
 * Pure-Kotlin port of the grouping logic of the Koharu Web server (`koharu_server.py`): the
 * bubble is deduced from the image itself (the flat region closed by the outline that surrounds
 * the text), so no text detector model is needed.
 */

/** [x1, y1, x2, y2] integer box, exclusive right/bottom like the original Python code. */
typealias Box = IntArray

fun box(x1: Int, y1: Int, x2: Int, y2: Int): Box = intArrayOf(x1, y1, x2, y2)

/** Bitmap-like view over an ARGB pixel array. */
class Pixels(val data: IntArray, val width: Int, val height: Int) {
    operator fun get(x: Int, y: Int): Int = data[y * width + x]
}

/** A boolean mask packed with the offset of its bounding window. */
class PackedMask(val x0: Int, val y0: Int, val width: Int, val height: Int, val data: BooleanArray) {
    operator fun get(x: Int, y: Int): Boolean =
        x >= x0 && y >= y0 && x < x0 + width && y < y0 + height && data[(y - y0) * width + (x - x0)]
}

/** A group of OCR lines: one speech bubble or one loose text block, in reading order. */
class TextGroup(
    val lines: MutableList<Pair<String, Box>>,
    val texts: MutableList<Box>,
    var bubble: Box? = null,
    var packedBubble: PackedMask? = null,
) {
    var text: String = ""
    var bubbleInner: Box? = null
    var profile: List<Triple<Int, Int, Int>>? = null
    var center: FloatArray? = null
    lateinit var render: Box
    var isBubble: Boolean = false
}

object PageGroups {

    private val CJK = Regex("[\\u3000-\\u303F\\u3040-\\u30FF\\u3400-\\u4DBF\\u4E00-\\u9FFF\\uFF00-\\uFFEF]")

    private fun clipBox(b: Box, w: Int, h: Int, pad: Int = 0): Box =
        box(
            max(0, floor(b[0] - pad.toDouble()).toInt()),
            max(0, floor(b[1] - pad.toDouble()).toInt()),
            min(w, ceil(b[2] + pad.toDouble()).toInt()),
            min(h, ceil(b[3] + pad.toDouble()).toInt()),
        )

    private fun thickness(b: Box): Int = min(b[2] - b[0], b[3] - b[1])

    private fun boxGap(a: Box, b: Box): Float =
        hypot(
            (max(a[0], b[0]) - min(a[2], b[2])).coerceAtLeast(0).toFloat(),
            (max(a[1], b[1]) - min(a[3], b[3])).coerceAtLeast(0).toFloat(),
        )

    private fun textUnion(texts: List<Box>): Box = box(
        texts.minOf { it[0] },
        texts.minOf { it[1] },
        texts.maxOf { it[2] },
        texts.maxOf { it[3] },
    )

    /** Approximate reading order: horizontal strips, then by reading direction inside each strip. */
    private fun readingKey(box: Box, refH: Float, rtl: Boolean): Pair<Int, Double> {
        val cx = (box[0] + box[2]) / 2.0
        val cy = (box[1] + box[3]) / 2.0
        return (cy / (refH * 0.06)).roundToInt() to (if (rtl) -cx else cx)
    }

    // ------------------------------------------------------------------ boolean mask helpers

    /** Rectangle dilation via prefix sums: O(n), independent of the kernel size. */
    private fun dilate(mask: BooleanArray, w: Int, h: Int, rx: Int, ry: Int): BooleanArray {
        if (rx <= 0 && ry <= 0) return mask.copyOf()
        val tmp = BooleanArray(mask.size)
        val prefix = IntArray(w + 1)
        for (y in 0 until h) {
            val row = y * w
            prefix[0] = 0
            for (x in 0 until w) prefix[x + 1] = prefix[x] + if (mask[row + x]) 1 else 0
            for (x in 0 until w) {
                val a = max(0, x - rx)
                val b = min(w, x + rx + 1)
                tmp[row + x] = prefix[b] - prefix[a] > 0
            }
        }
        val out = BooleanArray(mask.size)
        val colPrefix = IntArray(h + 1)
        for (x in 0 until w) {
            colPrefix[0] = 0
            for (y in 0 until h) colPrefix[y + 1] = colPrefix[y] + if (tmp[y * w + x]) 1 else 0
            for (y in 0 until h) {
                val a = max(0, y - ry)
                val b = min(h, y + ry + 1)
                out[y * w + x] = colPrefix[b] - colPrefix[a] > 0
            }
        }
        return out
    }

    /** Rectangle erosion with a sliding window minimum: O(n). */
    private fun erode(mask: BooleanArray, w: Int, h: Int, rx: Int, ry: Int): BooleanArray {
        val tmp = BooleanArray(mask.size)
        val prefix = IntArray(w + 1)
        for (y in 0 until h) {
            val row = y * w
            prefix[0] = 0
            for (x in 0 until w) prefix[x + 1] = prefix[x] + if (mask[row + x]) 1 else 0
            for (x in 0 until w) {
                val a = max(0, x - rx)
                val b = min(w, x + rx + 1)
                tmp[row + x] = prefix[b] - prefix[a] == b - a
            }
        }
        val out = BooleanArray(mask.size)
        val colPrefix = IntArray(h + 1)
        for (x in 0 until w) {
            colPrefix[0] = 0
            for (y in 0 until h) colPrefix[y + 1] = colPrefix[y] + if (tmp[y * w + x]) 1 else 0
            for (y in 0 until h) {
                val a = max(0, y - ry)
                val b = min(h, y + ry + 1)
                out[y * w + x] = colPrefix[b] - colPrefix[a] == b - a
            }
        }
        return out
    }

    /** Morphological open with a box kernel (used to cut leaks through thin outline gaps). */
    private fun openMask(mask: BooleanArray, w: Int, h: Int, radius: Int): BooleanArray {
        if (radius <= 0) return mask.copyOf()
        val eroded = erode(mask, w, h, radius, radius)
        return dilate(eroded, w, h, radius, radius)
    }

    /** Shared with the erase stage. */
    internal fun dilateInternal(mask: BooleanArray, w: Int, h: Int, rx: Int, ry: Int): BooleanArray =
        dilate(mask, w, h, rx, ry)

    // ------------------------------------------------------------------ connected components

    /** 4-connectivity labeling of the true pixels. Labels start at 1; 0 means background. */
    private fun connectedComponents(mask: BooleanArray, w: Int, h: Int): IntArray {
        val labels = IntArray(mask.size)
        val stack = IntArray(mask.size)
        var label = 0
        for (start in mask.indices) {
            if (!mask[start] || labels[start] != 0) continue
            label++
            var sp = 0
            stack[sp++] = start
            labels[start] = label
            while (sp > 0) {
                val p = stack[--sp]
                val x = p % w
                val y = p / w
                if (x > 0 && mask[p - 1] && labels[p - 1] == 0) { labels[p - 1] = label; stack[sp++] = p - 1 }
                if (x < w - 1 && mask[p + 1] && labels[p + 1] == 0) { labels[p + 1] = label; stack[sp++] = p + 1 }
                if (y > 0 && mask[p - w] && labels[p - w] == 0) { labels[p - w] = label; stack[sp++] = p - w }
                if (y < h - 1 && mask[p + w] && labels[p + w] == 0) { labels[p + w] = label; stack[sp++] = p + w }
            }
        }
        return labels
    }

    // ------------------------------------------------------------------ bubble interior

    private class Interior(val bbox: Box, val packed: PackedMask, val size: Int)

    /**
     * Interior of the bubble deduced from the image itself: the flat region, closed by the
     * outline, that surrounds the text. Returns null when the text is not inside a bubble.
     */
    private fun findInterior(img: Pixels, group: TextGroup, r: Int): Interior? {
        val w = img.width
        val h = img.height
        val union = textUnion(group.texts)
        val pad = min(400, (max(union[2] - union[0], union[3] - union[1]) * 1.2 + 30).toInt())
        val wx1 = max(0, union[0] - pad)
        val wy1 = max(0, union[1] - pad)
        val wx2 = min(w, union[2] + pad)
        val wy2 = min(h, union[3] + pad)
        val ww = wx2 - wx1
        val wh = wy2 - wy1
        if (ww <= 0 || wh <= 0) return null

        // Union of the text boxes, dilated so the flood fill starts on clean background.
        var m = BooleanArray(ww * wh)
        for (t in group.texts) {
            val x1 = max(0, t[0] - wx1)
            val y1 = max(0, t[1] - wy1)
            val x2 = min(ww, t[2] - wx1)
            val y2 = min(wh, t[3] - wy1)
            for (y in y1 until y2) {
                val row = y * ww
                for (x in x1 until x2) m[row + x] = true
            }
        }
        m = dilate(m, ww, wh, r, r)
        val ring = dilate(m, ww, wh, 3 * r, 3 * r)
        for (i in m.indices) if (m[i]) ring[i] = false

        var ringCount = 0
        for (v in ring) if (v) ringCount++
        if (ringCount < 30) return null

        // Background color = per-channel median of the ring; if the surroundings are not flat the
        // text sits on top of the drawing, not inside a bubble.
        val ringPixels = IntArray(ringCount)
        var idx = 0
        for (y in 0 until wh) {
            for (x in 0 until ww) {
                if (ring[y * ww + x]) ringPixels[idx++] = img[wx1 + x, wy1 + y]
            }
        }
        val bgR = median(ringPixels.map { (it shr 16) and 0xFF })
        val bgG = median(ringPixels.map { (it shr 8) and 0xFF })
        val bgB = median(ringPixels.map { it and 0xFF })
        var flatCount = 0
        for (p in ringPixels) {
            val dr = abs(((p shr 16) and 0xFF) - bgR)
            val dg = abs(((p shr 8) and 0xFF) - bgG)
            val db = abs((p and 0xFF) - bgB)
            if (max(dr, max(dg, db)) < 20) flatCount++
        }
        if (flatCount / ringCount.toFloat() < 0.5f) return null

        // Copy the window with the text erased, then flood fill from the text centroid.
        val win = IntArray(ww * wh)
        for (i in win.indices) {
            val x = i % ww
            val y = i / ww
            win[i] = img[wx1 + x, wy1 + y]
            if (m[i]) {
                win[i] = (0xFF shl 24) or (bgR shl 16) or (bgG shl 8) or bgB
            }
        }
        var centroidX = 0.0
        var centroidY = 0.0
        var count = 0
        for (i in m.indices) {
            if (m[i]) {
                centroidX += i % ww
                centroidY += i / ww
                count++
            }
        }
        centroidX /= count
        centroidY /= count
        var seedIdx = 0
        var bestDist = Double.MAX_VALUE
        for (i in m.indices) {
            if (!m[i]) continue
            val x = i % ww
            val y = i / ww
            val d = (x - centroidX) * (x - centroidX) + (y - centroidY) * (y - centroidY)
            if (d < bestDist) {
                bestDist = d
                seedIdx = i
            }
        }
        val seedPixel = win[seedIdx]
        val sr = (seedPixel shr 16) and 0xFF
        val sg = (seedPixel shr 8) and 0xFF
        val sb = seedPixel and 0xFF

        val fillRaw = BooleanArray(ww * wh)
        val stack = IntArray(ww * wh)
        var sp = 0
        stack[sp++] = seedIdx
        fillRaw[seedIdx] = true
        while (sp > 0) {
            val p = stack[--sp]
            val x = p % ww
            val y = p / ww
            if (x > 0 && !fillRaw[p - 1]) {
                val px = win[p - 1]
                if (abs(((px shr 16) and 0xFF) - sr) <= 14 && abs(((px shr 8) and 0xFF) - sg) <= 14 && abs((px and 0xFF) - sb) <= 14) {
                    fillRaw[p - 1] = true
                    stack[sp++] = p - 1
                }
            }
            if (x < ww - 1 && !fillRaw[p + 1]) {
                val px = win[p + 1]
                if (abs(((px shr 16) and 0xFF) - sr) <= 14 && abs(((px shr 8) and 0xFF) - sg) <= 14 && abs((px and 0xFF) - sb) <= 14) {
                    fillRaw[p + 1] = true
                    stack[sp++] = p + 1
                }
            }
            if (y > 0 && !fillRaw[p - ww]) {
                val px = win[p - ww]
                if (abs(((px shr 16) and 0xFF) - sr) <= 14 && abs(((px shr 8) and 0xFF) - sg) <= 14 && abs((px and 0xFF) - sb) <= 14) {
                    fillRaw[p - ww] = true
                    stack[sp++] = p - ww
                }
            }
            if (y < wh - 1 && !fillRaw[p + ww]) {
                val px = win[p + ww]
                if (abs(((px shr 16) and 0xFF) - sr) <= 14 && abs(((px shr 8) and 0xFF) - sg) <= 14 && abs((px and 0xFF) - sb) <= 14) {
                    fillRaw[p + ww] = true
                    stack[sp++] = p + ww
                }
            }
        }

        // Cut leaks through outline gaps and keep only the part that contains the seed.
        val kk = max(3, (0.04 * min(ww, wh)).toInt()) / 2
        val opened = openMask(fillRaw, ww, wh, kk)
        val labels = connectedComponents(opened, ww, wh)
        val seedLabel = labels[seedIdx]
        if (seedLabel == 0) return null
        var fillSize = 0
        for (i in opened.indices) {
            opened[i] = opened[i] && labels[i] == seedLabel
            if (opened[i]) fillSize++
        }

        // If the fill reaches the window borders that are also page borders it is open background.
        var touch = 0
        var perimeter = 0
        if (wy1 == 0) { for (x in 0 until ww) { perimeter++; if (opened[x]) touch++ } }
        if (wy2 == h) { for (x in 0 until ww) { perimeter++; if (opened[(wh - 1) * ww + x]) touch++ } }
        if (wx1 == 0) { for (y in 0 until wh) { perimeter++; if (opened[y * ww]) touch++ } }
        if (wx2 == w) { for (y in 0 until wh) { perimeter++; if (opened[y * ww + ww - 1]) touch++ } }
        if (perimeter > 0 && touch / perimeter.toFloat() > 0.03f) return null

        if (fillSize < 0.7 * (union[2] - union[0]) * (union[3] - union[1]) || fillSize > 0.6 * ww * wh) {
            return null
        }

        // The interior is everything the outline encloses: fill the holes left by the ink.
        val solid = BooleanArray(ww * wh)
        for (i in solid.indices) solid[i] = opened[i]
        val outside = BooleanArray(ww * wh)
        val bfs = IntArray(ww * wh)
        var bp = 0
        fun push(i: Int) {
            if (!outside[i] && !solid[i]) {
                outside[i] = true
                bfs[bp++] = i
            }
        }
        for (x in 0 until ww) { push(x); push((wh - 1) * ww + x) }
        for (y in 0 until wh) { push(y * ww); push(y * ww + ww - 1) }
        while (bp > 0) {
            val p = bfs[--bp]
            val x = p % ww
            val y = p / ww
            if (x > 0) push(p - 1)
            if (x < ww - 1) push(p + 1)
            if (y > 0) push(p - ww)
            if (y < wh - 1) push(p + ww)
        }
        for (i in solid.indices) if (!solid[i] && !outside[i]) solid[i] = true

        var minX = ww
        var minY = wh
        var maxX = -1
        var maxY = -1
        var solidSize = 0
        for (y in 0 until wh) {
            for (x in 0 until ww) {
                if (solid[y * ww + x]) {
                    solidSize++
                    if (x < minX) minX = x
                    if (x > maxX) maxX = x
                    if (y < minY) minY = y
                    if (y > maxY) maxY = y
                }
            }
        }
        if (maxX < 0) return null
        val bw = maxX - minX + 1
        val bh = maxY - minY + 1
        val packedData = BooleanArray(bw * bh)
        for (y in 0 until bh) {
            for (x in 0 until bw) packedData[y * bw + x] = solid[(y + minY) * ww + (x + minX)]
        }
        val bbox = box(wx1 + minX, wy1 + minY, wx1 + minX + bw, wy1 + minY + bh)
        return Interior(bbox, PackedMask(wx1 + minX, wy1 + minY, bw, bh, packedData), solidSize)
    }

    private fun median(values: List<Int>): Int {
        if (values.isEmpty()) return 0
        val sorted = values.sorted()
        val mid = sorted.size / 2
        return if (sorted.size % 2 == 1) sorted[mid] else (sorted[mid - 1] + sorted[mid]) / 2
    }

    /** Replaces the bubble shape with the one deduced from the image and merges same-bubble texts. */
    private fun refineWithInteriors(img: Pixels, groups: List<TextGroup>, r: Int): List<TextGroup> {
        val interiors = groups.map { findInterior(img, it, r) }
        val parent = IntArray(groups.size) { it }
        fun root(i: Int): Int {
            var k = i
            while (parent[k] != k) {
                parent[k] = parent[parent[k]]
                k = parent[k]
            }
            return k
        }
        for (i in interiors.indices) {
            val interior = interiors[i] ?: continue
            for (j in groups.indices) {
                if (j == i || root(i) == root(j)) continue
                val union = textUnion(groups[j].texts)
                val packed = interiors[i]!!.packed
                var inside = 0
                var total = 0
                for (y in union[1] until union[3]) {
                    for (x in union[0] until union[2]) {
                        total++
                        if (packed[x, y]) inside++
                    }
                }
                if (total > 0 && inside / total.toFloat() >= 0.5f) {
                    parent[root(j)] = root(i)
                }
            }
        }
        val merged = LinkedHashMap<Int, MutableList<Int>>()
        for (i in groups.indices) merged.getOrPut(root(i)) { mutableListOf() }.add(i)
        val out = mutableListOf<TextGroup>()
        for ((_, members) in merged) {
            val first = groups[members.first()]
            if (members.size == 1) {
                val best = interiors[members.first()]
                if (best != null) {
                    first.bubble = best.bbox
                    first.packedBubble = best.packed
                }
                out.add(first)
                continue
            }
            val mergedLines = mutableListOf<Pair<String, Box>>()
            val mergedTexts = mutableListOf<Box>()
            for (i in members) {
                mergedLines.addAll(groups[i].lines)
                mergedTexts.addAll(groups[i].texts)
            }
            val group = TextGroup(mergedLines, mergedTexts)
            val best = members.mapNotNull { interiors[it] }.maxByOrNull { it.size }
            if (best != null) {
                group.bubble = best.bbox
                group.packedBubble = best.packed
            }
            out.add(group)
        }
        return out
    }

    /** Profile of the bubble (y, left x, right x) in 24 rows plus its centroid. */
    private fun bubbleShape(packed: PackedMask?, inner: Box, n: Int = 24): Pair<List<Triple<Int, Int, Int>>?, FloatArray?> {
        if (packed == null) return null to null
        var sumX = 0.0
        var sumY = 0.0
        var count = 0
        for (y in packed.y0 until packed.y0 + packed.height) {
            for (x in packed.x0 until packed.x0 + packed.width) {
                if (packed[x, y]) {
                    sumX += x
                    sumY += y
                    count++
                }
            }
        }
        if (count == 0) return null to null
        val center = floatArrayOf((sumX / count).toFloat(), (sumY / count).toFloat())

        val startY = max(inner[1], packed.y0)
        val endY = min(inner[3], packed.y0 + packed.height) - 1
        if (endY <= startY) return null to center
        val profile = mutableListOf<Triple<Int, Int, Int>>()
        for (k in 0 until n) {
            val y = startY + ((endY - startY) * k) / (n - 1).coerceAtLeast(1)
            val maskY = y - packed.y0
            if (maskY < 0 || maskY >= packed.height) continue
            var first = -1
            var last = -1
            for (x in 0 until packed.width) {
                if (packed.data[maskY * packed.width + x]) {
                    if (first < 0) first = x
                    last = x
                }
            }
            if (first >= 0) profile.add(Triple(y, packed.x0 + first, packed.x0 + last))
        }
        return (profile.takeIf { it.size >= 3 }) to center
    }

    // ------------------------------------------------------------------ line joining

    /**
     * Joins the lines of a group in reading order. Vertical columns: right to left when [rtl];
     * horizontal lines: top to bottom, left to right. Lines are joined with a space except for
     * Japanese/Chinese, and words broken with a hyphen are recomposed.
     */
    fun joinOcrLines(lines: List<Pair<String, Box>>, rtl: Boolean): String {
        if (lines.isEmpty()) return ""
        val vertical = lines.count { (it.second[3] - it.second[1]) > 1.3 * (it.second[2] - it.second[0]) } * 2 > lines.size
        val ordered: List<Pair<String, Box>> = if (vertical) {
            lines.sortedWith(
                compareBy<Pair<String, Box>> { if (rtl) -(it.second[0] + it.second[2]) else it.second[0] + it.second[2] }
                    .thenBy { it.second[1] },
            )
        } else {
            val heights = lines.map { it.second[3] - it.second[1] }.sorted()
            val medianHeight = if (heights.isEmpty()) 0 else heights[heights.size / 2]
            val tolerance = 0.5f * medianHeight
            val rows = mutableListOf<MutableList<Pair<String, Box>>>()
            lines.sortedBy { (it.second[1] + it.second[3]) / 2f }.forEach { line ->
                val cy = (line.second[1] + line.second[3]) / 2f
                val lastRow = rows.lastOrNull()
                if (lastRow != null) {
                    val lastCy = (lastRow.first().second[1] + lastRow.first().second[3]) / 2f
                    if (abs(cy - lastCy) <= tolerance) {
                        lastRow.add(line)
                        return@forEach
                    }
                }
                rows.add(mutableListOf(line))
            }
            rows.flatMap { row -> row.sortedBy { it.second[0] } }
        }
        val out = StringBuilder()
        for ((text0, _) in ordered) {
            val t = text0.trim()
            if (t.isEmpty()) continue
            if (out.isEmpty()) {
                out.append(t)
            } else {
                val lastChar = out[out.length - 1]
                val firstChar = t[0]
                val isCjk = CJK.matches(lastChar.toString()) || CJK.matches(firstChar.toString())
                when {
                    isCjk -> out.append(t)
                    out.endsWith("-") && out.length > 1 && out[out.length - 2].isLetter() && firstChar.isLetter() -> {
                        // "STRAN-" + "GER" -> "STRANGER"
                        out.setLength(out.length - 1)
                        out.append(t)
                    }
                    else -> out.append(' ').append(t)
                }
            }
        }
        return out.toString()
    }

    // ------------------------------------------------------------------ main entry point

    /**
     * Lens lines -> groups (one bubble or one text block each) in reading order. Lines of the
     * same paragraph that are close together form a block; blocks sharing a bubble are merged.
     */
    fun buildGroups(
        lines: List<LensLine>,
        width: Int,
        height: Int,
        rtl: Boolean,
        img: Pixels?,
        bubblesOnly: Boolean,
    ): List<TextGroup> {
        data class Item(val text: String, val src: Box, val clipped: Box, val paragraphId: Long)

        val items = lines.mapNotNull { line ->
            val src = box(line.x1.toInt(), line.y1.toInt(), line.x2.toInt(), line.y2.toInt())
            val clipped = clipBox(src, width, height, 4)
            if (line.text.isBlank() || clipped[2] - clipped[0] < 2 || clipped[3] - clipped[1] < 2) {
                null
            } else {
                Item(line.text, src, clipped, line.paragraphId)
            }
        }
        val parent = IntArray(items.size) { it }
        fun root(i: Int): Int {
            var k = i
            while (parent[k] != k) {
                parent[k] = parent[parent[k]]
                k = parent[k]
            }
            return k
        }
        for (i in items.indices) {
            for (j in i + 1 until items.size) {
                val a = items[i]
                val b = items[j]
                if (a.paragraphId == b.paragraphId &&
                    boxGap(a.src, b.src) <= 1.5f * max(thickness(a.src), thickness(b.src))
                ) {
                    parent[root(j)] = root(i)
                }
            }
        }
        val blocks = LinkedHashMap<Int, MutableList<Item>>()
        for (i in items.indices) blocks.getOrPut(root(i)) { mutableListOf() }.add(items[i])
        val groups = blocks.values.map { block ->
            TextGroup(
                lines = block.map { it.text to it.src }.toMutableList(),
                texts = block.map { it.clipped }.toMutableList(),
            )
        }
        val refined = if (img != null && groups.isNotEmpty()) {
            val r = max(2, (min(max(width, height).toFloat(), 1.5f * width) * 0.003f).roundToInt())
            refineWithInteriors(img, groups, r)
        } else {
            groups
        }
        val out = mutableListOf<TextGroup>()
        for (group in refined) {
            group.text = joinOcrLines(group.lines, rtl)
            if (group.text.isBlank() || (bubblesOnly && group.bubble == null)) continue
            val union = textUnion(group.texts)
            var x1 = union[0]
            var y1 = union[1]
            var x2 = union[2]
            var y2 = union[3]
            val bubble = group.bubble
            if (bubble != null) {
                val dx = (bubble[2] - bubble[0]) * 0.12
                val dy = (bubble[3] - bubble[1]) * 0.12
                x1 = min(x1, (bubble[0] + dx).toInt())
                y1 = min(y1, (bubble[1] + dy).toInt())
                x2 = max(x2, (bubble[2] - dx).toInt())
                y2 = max(y2, (bubble[3] - dy).toInt())
                group.bubbleInner = clipBox(bubble, width, height)
                val shape = bubbleShape(group.packedBubble, group.bubbleInner!!)
                group.profile = shape.first
                group.center = shape.second
            }
            group.render = clipBox(box(x1, y1, x2, y2), width, height)
            group.isBubble = bubble != null
            out.add(group)
        }
        val refH = min(height.toFloat(), 1.5f * width)
        out.sortWith { a, b ->
            val ka = readingKey(a.render, refH, rtl)
            val kb = readingKey(b.render, refH, rtl)
            ka.first.compareTo(kb.first).takeIf { it != 0 } ?: ka.second.compareTo(kb.second)
        }
        return out
    }
}
