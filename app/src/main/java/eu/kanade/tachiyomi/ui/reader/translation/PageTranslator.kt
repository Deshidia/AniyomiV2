package eu.kanade.tachiyomi.ui.reader.translation

import android.app.Application
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import android.util.LruCache
import eu.kanade.tachiyomi.ui.reader.model.InsertPage
import eu.kanade.tachiyomi.ui.reader.model.ReaderPage
import eu.kanade.tachiyomi.ui.reader.translation.MangaTranslationPreferences.TranslationFont
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import logcat.LogPriority
import okio.Buffer
import tachiyomi.core.common.util.system.ImageUtil
import tachiyomi.core.common.util.system.logcat
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.InputStream

/** State of the translation of one page. */
data class PageTranslationState(
    val running: Boolean = false,
    /** 0 = reading (Lens), 1 = translating, 2 = rendering. */
    val stage: Int = 0,
    val bitmap: Bitmap? = null,
    /** Content bounds of [bitmap] ([x1, y1, x2, y2]); the page margins are plain background. */
    val contentBounds: IntArray? = null,
    val error: String? = null,
    val empty: Boolean = false,
) {
    val done: Boolean get() = bitmap != null
}

/**
 * Orchestrates the translation of manga pages while reading: it keeps a queue (2 pages at a
 * time, the closest to the visible page first), the per-page state and the resulting bitmaps.
 *
 * This is the app port of the pipeline of the Koharu Web browser extension:
 *   1. Reading: Google Lens (the page is uploaded to Google).
 *   2. Translation: Google Translate, DeepL or an LLM.
 *   3. Erase + render: exact color fill for flat bubbles, diffusion fill elsewhere, and the
 *      translated text drawn into each bubble.
 */
class PageTranslator(
    val preferences: MangaTranslationPreferences = Injekt.get(),
) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default + CoroutineName("PageTranslator"))

    private val mutableState = MutableStateFlow<Map<Long, PageTranslationState>>(emptyMap())

    /** Per page (id from [pageId]) translation state. */
    val state: StateFlow<Map<Long, PageTranslationState>> = mutableState.asStateFlow()

    private val mutableShowOriginal = MutableStateFlow(false)

    /** When true the reader shows the untouched pages even if translations exist. */
    val showOriginal: StateFlow<Boolean> = mutableShowOriginal.asStateFlow()

    private val jobs = HashMap<Long, Job>()
    private val queueLock = Any()
    private val semaphore = Semaphore(CONCURRENT_PAGES)

    /** Translated bitmaps; status survives in [state] but old bitmaps are dropped to save memory. */
    private val bitmapCache = object : LruCache<Long, Bitmap>(BITMAP_CACHE_SIZE) {}

    /** Last source/translated pairs per chapter, used as context by the translators. */
    private val history = LinkedHashMap<Long, MutableList<Pair<String, String>>>()

    /** The four styles of one font family; null styles fall back to [FontFamily.regular]. */
    private class FontFamily(
        val regular: Typeface,
        val bold: Typeface?,
        val italic: Typeface?,
        val boldItalic: Typeface?,
    )

    private val fontFamilies = HashMap<TranslationFont, FontFamily>()

    private fun fontFamily(font: TranslationFont): FontFamily = synchronized(fontFamilies) {
        fontFamilies.getOrPut(font) { loadFontFamily(font) }
    }

    private fun loadFontFamily(font: TranslationFont): FontFamily = when (font) {
        TranslationFont.BALSAMIQ -> fromAssets(
            "fonts/BalsamiqSans-Regular.ttf",
            "fonts/BalsamiqSans-Bold.ttf",
            "fonts/BalsamiqSans-Italic.ttf",
            "fonts/BalsamiqSans-BoldItalic.ttf",
        )
        TranslationFont.COMIC_NEUE -> fromAssets(
            "fonts/ComicNeue-Regular.ttf",
            "fonts/ComicNeue-Bold.ttf",
            "fonts/ComicNeue-Italic.ttf",
            "fonts/ComicNeue-BoldItalic.ttf",
        )
        TranslationFont.SYSTEM -> FontFamily(
            regular = Typeface.create("sans-serif", Typeface.NORMAL),
            bold = Typeface.create("sans-serif", Typeface.BOLD),
            italic = Typeface.create("sans-serif", Typeface.ITALIC),
            boldItalic = Typeface.create("sans-serif", Typeface.BOLD_ITALIC),
        )
    }

    private fun fromAssets(regular: String, bold: String, italic: String, boldItalic: String): FontFamily {
        fun load(path: String): Typeface? = try {
            Typeface.createFromAsset(Injekt.get<Application>().assets, path)
        } catch (e: Exception) {
            logcat(LogPriority.WARN) { "Font not available: $path" }
            null
        }
        val regularTf = load(regular)
            ?: Typeface.create(Typeface.SANS_SERIF, Typeface.NORMAL)
        return FontFamily(
            regular = regularTf,
            bold = load(bold),
            italic = load(italic),
            boldItalic = load(boldItalic),
        )
    }

    /** Typeface of one group of the selected family, with the weight/slant of the original. */
    private fun typefaceFor(font: TranslationFont, bold: Boolean, italic: Boolean): Typeface {
        val family = fontFamily(font)
        return when {
            bold && italic -> family.boldItalic ?: family.bold ?: family.italic ?: family.regular
            bold -> family.bold ?: family.regular
            italic -> family.italic ?: family.regular
            else -> family.regular
        }
    }

    /**
     * Called when a page becomes the visible one: translates it and the next pages of the same
     * chapter so they are ready when the user gets to them.
     */
    fun onPageSelected(page: ReaderPage) {
        if (!preferences.enabled().get()) return
        val pages = page.chapter.pages ?: return
        val index = page.index
        // Drop the states of previous chapters: they are unreachable here and would only
        // accumulate the translated bitmaps in memory while reading.
        val chapterPrefix = pageId(page) / 100_000L
        mutableState.update { map ->
            if (map.isEmpty()) map else map.filterKeys { it / 100_000L == chapterPrefix }
        }
        for (offset in 0 until AHEAD_PAGES) {
            val candidate = pages.getOrNull(index + offset) ?: break
            enqueue(candidate)
        }
    }

    /** Enqueues one page for translation (no-op if it is already queued, done or unusable). */
    fun enqueue(page: ReaderPage) {
        if (page is InsertPage) return
        val id = pageId(page)
        if (id < 0) return
        synchronized(queueLock) {
            if (jobs.containsKey(id)) return
            val current = mutableState.value[id]
            if (current?.running == true || current?.done == true) return
            if (current?.empty == true) return
            jobs[id] = scope.launch {
                semaphore.withPermit {
                    translatePage(page, id)
                }
            }
        }
    }

    fun toggleEnabled(): Boolean {
        val newValue = !preferences.enabled().get()
        preferences.enabled().set(newValue)
        if (newValue) {
            mutableShowOriginal.value = false
        }
        return newValue
    }

    fun toggleShowOriginal(): Boolean {
        mutableShowOriginal.value = !mutableShowOriginal.value
        return mutableShowOriginal.value
    }

    /** Drops every job and result (chapter closed or feature turned off). */
    fun clear() {
        synchronized(queueLock) {
            jobs.values.forEach { it.cancel() }
            jobs.clear()
        }
        mutableState.value = emptyMap()
        bitmapCache.evictAll()
    }

    /** Cancels the internal scope; called when the reader is destroyed. */
    fun dispose() {
        clear()
        scope.cancel()
    }

    private suspend fun translatePage(page: ReaderPage, id: Long) {
        setState(id) { PageTranslationState(running = true, stage = STAGE_READING) }
        try {
            val bitmap = decodePage(page)
                ?: run {
                    setState(id) { PageTranslationState(empty = true) }
                    return
                }
            val source = preferences.sourceLanguage().get()
            val config = TranslatorConfig.from(preferences)

            val pixelsArray = IntArray(bitmap.width * bitmap.height)
            bitmap.getPixels(pixelsArray, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
            val pixels = Pixels(pixelsArray, bitmap.width, bitmap.height)

            // 1. Reading with Google Lens.
            val lines = LensOcr.recognize(bitmap, source.code)
            if (lines.isEmpty()) {
                setState(id) { PageTranslationState(empty = true) }
                return
            }
            val groups = PageGroups.buildGroups(
                lines = lines,
                width = bitmap.width,
                height = bitmap.height,
                rtl = source.isRtl,
                img = pixels,
                bubblesOnly = preferences.bubblesOnly().get(),
            )
            if (groups.isEmpty()) {
                setState(id) { PageTranslationState(empty = true) }
                return
            }

            // 2. Translation.
            setState(id) { PageTranslationState(running = true, stage = STAGE_TRANSLATING) }
            val chapterId = page.chapter.chapter.id ?: 0L
            val chapterHistory = synchronized(history) { history[chapterId].orEmpty().toList() }
            val translator = PageTextTranslator(
                config = config,
                history = chapterHistory,
                visualContext = if (config.llmSendImage) PageTextTranslator.buildThumbnail(bitmap) else null,
            )
            val translations = translator.translate(groups.map { it.text })
            synchronized(history) {
                history.getOrPut(chapterId) { mutableListOf() }
                    .addAll(groups.mapIndexed { i, group -> group.text to translations[i] })
                while ((history[chapterId]?.size ?: 0) > 40) history[chapterId]?.removeAt(0)
                while (history.size > 4) history.remove(history.keys.first())
            }

            // 3. Erase the original text and draw the translation.
            setState(id) { PageTranslationState(running = true, stage = STAGE_RENDERING) }
            // Measure the original lettering (weight, slant, size) while the ink is still there.
            val styles = OriginalStyleDetector.detect(pixels, groups)
            PageErase.erase(pixels, groups)
            bitmap.setPixels(pixelsArray, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
            renderTexts(bitmap, groups, translations, styles)
            val contentBounds = detectContentBounds(bitmap)

            bitmapCache.put(id, bitmap)
            setState(id) { PageTranslationState(bitmap = bitmap, contentBounds = contentBounds) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            logcat(LogPriority.WARN, e) { "Page translation failed" }
            setState(id) { PageTranslationState(error = e.message ?: e.javaClass.simpleName) }
        } finally {
            synchronized(queueLock) { jobs.remove(id) }
        }
    }

    private fun setState(id: Long, transform: (PageTranslationState) -> PageTranslationState) {
        mutableState.update { map ->
            val current = map[id] ?: PageTranslationState()
            map + (id to transform(current))
        }
    }

    /**
     * Decodes the page image with a bounded size (the OCR and the erase work fine below the
     * original resolution) or null when the page is animated or cannot be decoded.
     */
    private fun decodePage(page: ReaderPage): Bitmap? {
        val streamFn = page.stream ?: return null
        val bytes = streamFn().use(InputStream::readBytes)
        if (ImageUtil.isAnimatedAndSupported(Buffer().apply { write(bytes) })) return null
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (bounds.outWidth / sample > MAX_DECODE_WIDTH || bounds.outHeight / sample > MAX_DECODE_HEIGHT) {
            sample = sample shl 1
        }
        val options = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options) ?: return null
        return bitmap.copy(Bitmap.Config.ARGB_8888, true).also { if (it !== bitmap) bitmap.recycle() }
    }

    /**
     * Draws every translated text into its bubble matching the style of the original lettering
     * (weight, slant and size), with balanced line breaking, color adapted to the background and
     * a thin outline of the text color.
     */
    private fun renderTexts(
        bitmap: Bitmap,
        groups: List<TextGroup>,
        translations: List<String>,
        styles: List<OriginalStyle>,
    ) {
        val canvas = Canvas(bitmap)
        val width = bitmap.width
        val height = bitmap.height

        val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textAlign = Paint.Align.CENTER
        }
        val strokePaint = Paint(fillPaint).apply {
            style = Paint.Style.STROKE
            strokeJoin = Paint.Join.ROUND
        }

        data class Item(val group: TextGroup, val box: Box, val text: String, val style: OriginalStyle)

        val items = groups.mapIndexedNotNull { i, group ->
            val text = translations.getOrNull(i)?.trim().takeUnless { it.isNullOrEmpty() }
                ?: return@mapIndexedNotNull null
            Item(group, group.bubble ?: group.render, text, styles.getOrNull(i) ?: OriginalStyle.DEFAULT)
        }
        if (items.isEmpty()) return

        // Loose text boxes that overlap (adjacent vertical columns) share the space.
        val separated = TextLayouter.separate(
            rects = items.map { it.group.bubble ?: it.group.render },
            flex = items.map { it.group.bubble == null },
        )
        val placed = items.mapIndexed { i, item ->
            if (item.group.bubble == null) Item(item.group, separated[i], item.text, item.style) else item
        }

        // One typeface per group, matching the original weight and slant.
        val font = preferences.font().get()
        val typefaces = placed.map { typefaceFor(font, it.style.bold, it.style.italic) }
        val measure: (Typeface) -> (Int, String) -> Float = { tf ->
            { px, text ->
                fillPaint.typeface = tf
                fillPaint.textSize = px.toFloat()
                fillPaint.measureText(text)
            }
        }
        // Size of the original lettering; the translation is never much bigger than it.
        val styleCap = placed.map { item ->
            if (item.style.linePx > 0) (item.style.linePx * 1.1f).toInt().coerceAtLeast(10) else 0
        }

        val rects = placed.map { it.box }
        var layouts = placed.mapIndexed { i, item ->
            TextLayouter.layout(
                text = item.text,
                bubble = item.group.bubble,
                box = item.box,
                profile = item.group.profile,
                center = item.group.center,
                measure = measure(typefaces[i]),
                bounds = intArrayOf(width, height),
                obstacles = rects.filter { it !== item.box },
                maxPx = styleCap[i],
            )
        }
        if (layouts.size >= 3) {
            // Typographic coherence with the median font size of the page.
            val median = layouts.map { it.px }.sorted()[layouts.size / 2]
            layouts = layouts.mapIndexed { i, layout ->
                var cap = maxOf(14, (median * (if (placed[i].group.bubble != null) 1.4f else 1.15f)).toInt())
                if (styleCap[i] > 0) cap = minOf(cap, styleCap[i])
                if (layout.px > cap) {
                    TextLayouter.layout(
                        text = placed[i].text,
                        bubble = placed[i].group.bubble,
                        box = placed[i].box,
                        profile = placed[i].group.profile,
                        center = placed[i].group.center,
                        measure = measure(typefaces[i]),
                        bounds = intArrayOf(width, height),
                        obstacles = rects.filter { it !== placed[i].box },
                        maxPx = cap,
                    )
                } else {
                    layout
                }
            }
        }

        placed.forEachIndexed { index, item ->
            val layout = layouts[index]
            val dark = meanLuma(bitmap, item.group.render) < 110
            val fillColor = if (dark) WHITE else DARK_INK
            val typeface = typefaces[index]
            strokePaint.textSize = layout.px.toFloat()
            fillPaint.textSize = layout.px.toFloat()
            fillPaint.color = fillColor
            // The outline uses the text color: clean lettering without halos.
            strokePaint.color = fillColor
            strokePaint.strokeWidth = maxOf(1.5f, layout.px / 8f)
            fillPaint.typeface = typeface
            strokePaint.typeface = typeface
            // Synthetic weight/slant when the family file is missing.
            fillPaint.isFakeBoldText = item.style.bold && typeface.style and Typeface.BOLD == 0
            strokePaint.isFakeBoldText = fillPaint.isFakeBoldText
            val skew = if (item.style.italic && typeface.style and Typeface.ITALIC == 0) -0.25f else 0f
            fillPaint.textSkewX = skew
            strokePaint.textSkewX = skew
            val fontMetrics = fillPaint.fontMetrics
            val baselineOffset = (fontMetrics.descent + fontMetrics.ascent) / 2f
            val lineCount = layout.lines.size
            layout.lines.forEachIndexed { i, line ->
                val y = layout.cy - ((lineCount - 1) * layout.lh) / 2f + i * layout.lh
                val half = fillPaint.measureText(line) / 2f
                val x = if (half * 2 + 4 >= width) {
                    width / 2f
                } else {
                    (layout.cx).coerceIn(half + 2, width - half - 2)
                }
                val baseline = y - baselineOffset
                canvas.drawText(line, x, baseline, strokePaint)
                canvas.drawText(line, x, baseline, fillPaint)
            }
            fillPaint.textSkewX = 0f
            strokePaint.textSkewX = 0f
        }
    }

    /**
     * Content bounds of the rendered bitmap ([x1, y1, x2, y2], right/bottom exclusive): the
     * region that is not plain background. Used by the reader overlay to align the translated
     * bitmap with the border-cropped image the reader displays. Mirrors the native decoder's
     * white border detection (thresholds 0.2 / 0.975, filled ratio 1%).
     */
    private fun detectContentBounds(bitmap: Bitmap): IntArray? {
        val w = bitmap.width
        val h = bitmap.height
        if (w < 8 || h < 8) return null
        val pixels = IntArray(w * h)
        bitmap.getPixels(pixels, 0, w, 0, 0, w, h)

        val luma = ByteArray(w * h)
        for (i in pixels.indices) {
            val p = pixels[i]
            val r = (p shr 16) and 0xFF
            val g = (p shr 8) and 0xFF
            val b = p and 0xFF
            luma[i] = ((r * 3 + g * 6 + b) / 10).toByte()
        }

        // Background polarity: the page margin is usually white, but black pages exist.
        val margin = (minOf(w, h) * 0.04f).toInt().coerceAtLeast(1)
        var white = 0
        var black = 0
        var scanned = 0
        fun lumaAt(x: Int, y: Int): Int = luma[y * w + x].toInt() and 0xFF
        for (y in 0 until h step 4) {
            for (x in 0 until margin) {
                val l = lumaAt(x, y)
                if (l > 248) white++ else if (l < 51) black++
                scanned++
                val l2 = lumaAt(w - 1 - x, y)
                if (l2 > 248) white++ else if (l2 < 51) black++
                scanned++
            }
        }
        val darkPage = black > white && black > scanned / 2
        fun isBackground(l: Int): Boolean = if (darkPage) l < 51 else l > 248

        fun rowHasContent(y: Int): Boolean {
            var ink = 0
            val limit = w / 200 + 1
            var x = 0
            while (x < w) {
                if (!isBackground(lumaAt(x, y))) {
                    ink++
                    if (ink > limit) return true
                }
                x += 2
            }
            return false
        }
        fun columnHasContent(x: Int): Boolean {
            var ink = 0
            val limit = h / 200 + 1
            var y = 0
            while (y < h) {
                if (!isBackground(lumaAt(x, y))) {
                    ink++
                    if (ink > limit) return true
                }
                y += 2
            }
            return false
        }

        var top = 0
        while (top < h && !rowHasContent(top)) top++
        var bottom = h
        while (bottom > top + 1 && !rowHasContent(bottom - 1)) bottom--
        var left = 0
        while (left < w && !columnHasContent(left)) left++
        var right = w
        while (right > left + 1 && !columnHasContent(right - 1)) right--

        // A full or almost full frame means there is nothing to crop.
        if (top == 0 && bottom == h && left == 0 && right == w) return null
        if ((right - left) * 100 < w || (bottom - top) * 100 < h) return null
        return intArrayOf(left, top, right, bottom)
    }

    private fun meanLuma(bitmap: Bitmap, box: Box): Float {
        val x = (box[0]).coerceIn(0, bitmap.width - 1)
        val y = (box[1]).coerceIn(0, bitmap.height - 1)
        val w = minOf(bitmap.width - x, (box[2] - box[0]).coerceAtLeast(1))
        val h = minOf(bitmap.height - y, (box[3] - box[1]).coerceAtLeast(1))
        val pixels = IntArray(w * h)
        bitmap.getPixels(pixels, 0, w, x, y, w, h)
        var sum = 0.0
        var n = 0
        for (i in pixels.indices step 4) {
            val p = pixels[i]
            sum += 0.299 * ((p shr 16) and 0xFF) + 0.587 * ((p shr 8) and 0xFF) + 0.114 * (p and 0xFF)
            n++
        }
        return if (n == 0) 255f else (sum / n).toFloat()
    }

    companion object {

        /** Stable key of a page across the state map, the cache and the queue. */
        fun pageId(page: ReaderPage): Long {
            val chapter = runCatching { page.chapter }.getOrNull() ?: return -1L
            val chapterId = chapter.chapter.id ?: return -1L
            return chapterId * 100_000L + page.index
        }

        private const val CONCURRENT_PAGES = 2
        private const val AHEAD_PAGES = 3
        private const val BITMAP_CACHE_SIZE = 6
        private const val MAX_DECODE_WIDTH = 1500
        private const val MAX_DECODE_HEIGHT = 8000

        const val STAGE_READING = 0
        const val STAGE_TRANSLATING = 1
        const val STAGE_RENDERING = 2

        private const val WHITE = 0xFFFFFFFF.toInt()
        private const val DARK_INK = 0xFF111111.toInt()
    }
}
