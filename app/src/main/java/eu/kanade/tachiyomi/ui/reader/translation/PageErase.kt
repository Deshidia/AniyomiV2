package eu.kanade.tachiyomi.ui.reader.translation

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Removal of the original text from the page: the exact color fill for flat backgrounds (speech
 * bubbles) and a simple diffusion fill with a soft edge where there is drawing or screentone.
 * Pure-Kotlin port of the erase stage of the Koharu Web server, with the LaMa model replaced by
 * the diffusion fill (the extension itself skips LaMa for flat bubbles, which is most of them).
 */
object PageErase {

    private fun isGrayPage(img: Pixels): Boolean {
        var sumRG = 0.0
        var sumGB = 0.0
        var n = 0
        var y = 0
        while (y < img.height) {
            var x = 0
            while (x < img.width) {
                val p = img[x, y]
                val r = (p shr 16) and 0xFF
                val g = (p shr 8) and 0xFF
                val b = p and 0xFF
                sumRG += abs(r - g)
                sumGB += abs(g - b)
                n++
                x += 8
            }
            y += 8
        }
        if (n == 0) return true
        return (sumRG + sumGB) / n < 2.0
    }

    /** 8-connectivity labeling of the true pixels. Labels start at 1; 0 means background. */
    private fun connectedComponents8(mask: BooleanArray, w: Int, h: Int): IntArray {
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
                for (dy in -1..1) {
                    val ny = y + dy
                    if (ny < 0 || ny >= h) continue
                    for (dx in -1..1) {
                        if (dx == 0 && dy == 0) continue
                        val nx = x + dx
                        if (nx < 0 || nx >= w) continue
                        val q = ny * w + nx
                        if (mask[q] && labels[q] == 0) {
                            labels[q] = label
                            stack[sp++] = q
                        }
                    }
                }
            }
        }
        return labels
    }

    private fun median(values: List<Int>): Int {
        if (values.isEmpty()) return 0
        val sorted = values.sorted()
        val mid = sorted.size / 2
        return if (sorted.size % 2 == 1) sorted[mid] else (sorted[mid - 1] + sorted[mid]) / 2
    }

    // Reuse the O(n) boolean helpers from the grouping stage.
    private fun dilate(mask: BooleanArray, w: Int, h: Int, rx: Int, ry: Int): BooleanArray =
        PageGroups.dilateInternal(mask, w, h, rx, ry)

    /**
     * Grows the mask (the text line boxes). On flat backgrounds it also adds the ink strokes that
     * touch the mask but fell outside of it (dots, thin strokes, anti-aliased edges), which would
     * otherwise leave "ghosts". Ink is only searched inside [allowed] (the text boxes) so the
     * bubble outline is never touched. On complex backgrounds the mask is only dilated.
     */
    private fun growMask(
        region: Pixels,
        mask: BooleanArray,
        w: Int,
        h: Int,
        r: Int,
        allowed: BooleanArray,
    ): BooleanArray {
        val near = dilate(mask, w, h, r, r)
        val ring = dilate(mask, w, h, 3 * r, 3 * r)
        for (i in mask.indices) if (near[i]) ring[i] = false
        val out = mask.copyOf()
        var ringCount = 0
        for (v in ring) if (v) ringCount++
        if (ringCount >= 30) {
            val gray = IntArray(w * h) { i ->
                val p = region.data[i]
                (299 * ((p shr 16) and 0xFF) + 587 * ((p shr 8) and 0xFF) + 114 * (p and 0xFF)) / 1000
            }
            val ringGray = mutableListOf<Int>()
            for (i in ring.indices) if (ring[i]) ringGray.add(gray[i])
            val bg = median(ringGray)
            var flat = 0
            for (g in ringGray) if (abs(g - bg) < 20) flat++
            if (flat / ringGray.size.toFloat() >= 0.85f) {
                val ink = BooleanArray(w * h)
                for (i in ink.indices) ink[i] = abs(gray[i] - bg) > 40 && allowed[i]
                val labels = connectedComponents8(ink, w, h)
                val hit = HashSet<Int>()
                for (i in near.indices) {
                    if (near[i] && ink[i] && labels[i] > 0) hit.add(labels[i])
                }
                if (hit.isNotEmpty()) {
                    for (i in out.indices) {
                        if (!out[i] && labels[i] in hit) out[i] = true
                    }
                }
            }
        }
        return dilate(out, w, h, r, r)
    }

    /** Fill color when the surroundings of the mask are flat (white bubble, narration box). */
    private fun flatColor(region: Pixels, mask: BooleanArray, w: Int, h: Int, r: Int): IntArray? {
        val ring = dilate(mask, w, h, r, r)
        for (i in mask.indices) if (mask[i]) ring[i] = false
        var ringCount = 0
        for (v in ring) if (v) ringCount++
        if (ringCount < 30) return null
        val pixels = IntArray(ringCount)
        var idx = 0
        for (i in ring.indices) if (ring[i]) pixels[idx++] = region.data[i]
        val medR = median(pixels.map { (it shr 16) and 0xFF })
        val medG = median(pixels.map { (it shr 8) and 0xFF })
        val medB = median(pixels.map { it and 0xFF })
        var flat = 0
        for (p in pixels) {
            val dr = abs(((p shr 16) and 0xFF) - medR)
            val dg = abs(((p shr 8) and 0xFF) - medG)
            val db = abs((p and 0xFF) - medB)
            if (max(dr, max(dg, db)) < 10) flat++
        }
        return if (flat / pixels.size.toFloat() >= 0.97f) intArrayOf(medR, medG, medB) else null
    }

    /**
     * Diffusion fill: unknown (masked) pixels repeatedly take the average of their known
     * neighbors, growing from the border of the hole inwards. Then the filled area is smoothed.
     * It does not reconstruct drawing like LaMa, but it leaves no readable text and looks clean
     * in screentones.
     */
    private fun diffusionFill(region: Pixels, mask: BooleanArray, w: Int, h: Int): IntArray {
        val result = region.data.copyOf()
        val known = BooleanArray(w * h)
        for (i in known.indices) known[i] = !mask[i]
        var remaining = 0
        for (v in mask) if (v) remaining++

        val queue = IntArray(w * h)
        while (remaining > 0) {
            var q = 0
            for (y in 0 until h) {
                val row = y * w
                for (x in 0 until w) {
                    val p = row + x
                    if (known[p]) continue
                    var sumR = 0L
                    var sumG = 0L
                    var sumB = 0L
                    var count = 0
                    if (x > 0 && known[p - 1]) { val c = result[p - 1]; sumR += (c shr 16) and 0xFF; sumG += (c shr 8) and 0xFF; sumB += c and 0xFF; count++ }
                    if (x < w - 1 && known[p + 1]) { val c = result[p + 1]; sumR += (c shr 16) and 0xFF; sumG += (c shr 8) and 0xFF; sumB += c and 0xFF; count++ }
                    if (y > 0 && known[p - w]) { val c = result[p - w]; sumR += (c shr 16) and 0xFF; sumG += (c shr 8) and 0xFF; sumB += c and 0xFF; count++ }
                    if (y < h - 1 && known[p + w]) { val c = result[p + w]; sumR += (c shr 16) and 0xFF; sumG += (c shr 8) and 0xFF; sumB += c and 0xFF; count++ }
                    if (count > 0) {
                        queue[q++] = p
                        // Store the averaged color directly; known[] is updated after the pass.
                        result[p] = (0xFF shl 24) or
                            ((sumR / count).toInt() shl 16) or
                            ((sumG / count).toInt() shl 8) or
                            ((sumB / count).toInt())
                    }
                }
            }
            if (q == 0) {
                // Mask touches the whole window: fill with the average of the corners.
                for (i in known.indices) {
                    if (!known[i]) result[i] = result[0]
                }
                break
            }
            for (k in 0 until q) known[queue[k]] = true
            remaining -= q
        }

        // Smooth the filled area a little so the onion layers are not visible.
        val smoothR = IntArray(w * h)
        val smoothG = IntArray(w * h)
        val smoothB = IntArray(w * h)
        val prefixR = IntArray(w + 1)
        val prefixG = IntArray(w + 1)
        val prefixB = IntArray(w + 1)
        for (pass in 0 until 2) {
            for (y in 0 until h) {
                val row = y * w
                prefixR[0] = 0; prefixG[0] = 0; prefixB[0] = 0
                for (x in 0 until w) {
                    val c = result[row + x]
                    prefixR[x + 1] = prefixR[x] + ((c shr 16) and 0xFF)
                    prefixG[x + 1] = prefixG[x] + ((c shr 8) and 0xFF)
                    prefixB[x + 1] = prefixB[x] + (c and 0xFF)
                }
                for (x in 0 until w) {
                    if (!mask[row + x]) continue
                    val a = max(0, x - 2)
                    val b = min(w, x + 3)
                    val n = b - a
                    smoothR[row + x] = (prefixR[b] - prefixR[a]) / n
                    smoothG[row + x] = (prefixG[b] - prefixG[a]) / n
                    smoothB[row + x] = (prefixB[b] - prefixB[a]) / n
                }
            }
            for (i in mask.indices) {
                if (mask[i]) {
                    result[i] = (0xFF shl 24) or (smoothR[i] shl 16) or (smoothG[i] shl 8) or smoothB[i]
                }
            }
        }
        return result
    }

    private fun desaturate(pixels: IntArray) {
        for (i in pixels.indices) {
            val p = pixels[i]
            val r = (p shr 16) and 0xFF
            val g = (p shr 8) and 0xFF
            val b = p and 0xFF
            val gray = (r + g + b) / 3
            pixels[i] = (p and 0xFF000000.toInt()) or (gray shl 16) or (gray shl 8) or gray
        }
    }

    /** Box blur of the mask (approximation of the Gaussian blend of the original), as alpha. */
    private fun maskBlur(mask: BooleanArray, w: Int, h: Int, radius: Int): FloatArray {
        val tmp = FloatArray(mask.size)
        val prefix = IntArray(w + 1)
        for (y in 0 until h) {
            val row = y * w
            prefix[0] = 0
            for (x in 0 until w) prefix[x + 1] = prefix[x] + if (mask[row + x]) 1 else 0
            for (x in 0 until w) {
                val a = max(0, x - radius)
                val b = min(w, x + radius + 1)
                tmp[row + x] = (prefix[b] - prefix[a]) / (b - a).toFloat()
            }
        }
        val out = FloatArray(mask.size)
        val colPrefix = FloatArray(h + 1)
        for (x in 0 until w) {
            colPrefix[0] = 0f
            for (y in 0 until h) colPrefix[y + 1] = colPrefix[y] + tmp[y * w + x]
            for (y in 0 until h) {
                val a = max(0, y - radius)
                val b = min(h, y + radius + 1)
                out[y * w + x] = (colPrefix[b] - colPrefix[a]) / (b - a).toFloat()
            }
        }
        return out
    }

    /**
     * Removes the text of every group in place: [img] is modified and can be drawn into a Bitmap
     * right after. The blend with a soft edge keeps the patch from being noticeable.
     */
    fun erase(img: Pixels, groups: List<TextGroup>) {
        val w = img.width
        val h = img.height
        val r = max(2, (min(max(w, h).toFloat(), 1.5f * w) * 0.003f).roundToInt())
        val grayPage = isGrayPage(img)

        for (group in groups) {
            val gx1 = group.texts.minOf { it[0] }
            val gy1 = group.texts.minOf { it[1] }
            val gx2 = group.texts.maxOf { it[2] }
            val gy2 = group.texts.maxOf { it[3] }
            val pad = max(32, (0.5f * max(gx2 - gx1, gy2 - gy1)).toInt())
            val cx1 = max(0, gx1 - pad)
            val cy1 = max(0, gy1 - pad)
            val cx2 = min(w, gx2 + pad)
            val cy2 = min(h, gy2 + pad)
            val ww = cx2 - cx1
            val wh = cy2 - cy1
            if (ww <= 0 || wh <= 0) continue

            val base = BooleanArray(ww * wh)
            val allowed = BooleanArray(ww * wh)
            for (t in group.texts) {
                val x1 = max(0, t[0] - cx1)
                val y1 = max(0, t[1] - cy1)
                val x2 = min(ww, t[2] - cx1)
                val y2 = min(wh, t[3] - cy1)
                for (y in y1 until y2) {
                    val row = y * ww
                    for (x in x1 until x2) {
                        base[row + x] = true
                        allowed[row + x] = true
                    }
                }
            }

            val regionPixels = IntArray(ww * wh)
            for (y in 0 until wh) {
                for (x in 0 until ww) {
                    regionPixels[y * ww + x] = img[cx1 + x, cy1 + y]
                }
            }
            val region = Pixels(regionPixels, ww, wh)

            val mask = growMask(region, base, ww, wh, r, allowed)
            var any = false
            for (v in mask) if (v) { any = true; break }
            if (!any) continue

            val flat = flatColor(region, mask, ww, wh, r)
            val result: IntArray = if (flat != null) {
                val color = (0xFF shl 24) or (flat[0] shl 16) or (flat[1] shl 8) or flat[2]
                IntArray(ww * wh) { color }
            } else {
                val filled = diffusionFill(region, mask, ww, wh)
                if (grayPage) desaturate(filled)
                filled
            }

            // Blend with a soft edge so the patch is not noticeable.
            val alpha = maskBlur(mask, ww, wh, max(1, (r * 0.6f).roundToInt()))
            for (i in regionPixels.indices) {
                val a = max(alpha[i], if (mask[i]) 1f else 0f)
                if (a <= 0f) continue
                val src = regionPixels[i]
                val dst = result[i]
                if (a >= 1f) {
                    regionPixels[i] = dst
                } else {
                    val nr = ((1 - a) * ((src shr 16) and 0xFF) + a * ((dst shr 16) and 0xFF)).roundToInt()
                    val ng = ((1 - a) * ((src shr 8) and 0xFF) + a * ((dst shr 8) and 0xFF)).roundToInt()
                    val nb = ((1 - a) * (src and 0xFF) + a * (dst and 0xFF)).roundToInt()
                    regionPixels[i] = (0xFF shl 24) or (nr shl 16) or (ng shl 8) or nb
                }
            }

            // Write the window back to the page.
            for (y in 0 until wh) {
                for (x in 0 until ww) {
                    img.data[(cy1 + y) * w + (cx1 + x)] = regionPixels[y * ww + x]
                }
            }
        }
    }
}
