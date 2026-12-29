package eu.kanade.tachiyomi.ui.reader.translation

import android.graphics.Bitmap
import eu.kanade.tachiyomi.network.NetworkHelper
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import uy.kohesive.injekt.injectLazy
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.random.Random

/** One OCR text line with its box in full page pixel coordinates. */
data class LensLine(
    val text: String,
    val x1: Float,
    val y1: Float,
    val x2: Float,
    val y2: Float,
    /** Paragraph id; only lines with the exact same id may be merged into one block. */
    val paragraphId: Long,
)

class LensException(
    message: String,
    /** Google blocked the connection (429/403): do not insist, it only extends the block. */
    val blocked: Boolean = false,
) : Exception(message)

/**
 * Reads manga pages with Google Lens using the same unofficial protocol as the Koharu Web
 * extension / chrome-lens-ocr (Manatan): the page is uploaded to Lens, which returns text lines
 * with their position. No local OCR model is needed, but every translated page is sent to Google.
 */
object LensOcr {

    private val network: NetworkHelper by injectLazy()

    private const val LENS_URL = "https://lensfrontend-pa.googleapis.com/v1/crupload"

    // Public key Chrome ships with for Lens (the same one Manatan uses).
    private const val LENS_API_KEY = "AIzaSyDr2UxVnv_U85AbhhY8XSHSIavUW0DC-sY"

    private const val LENS_USER_AGENT =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"

    private const val LENS_MAX_SIDE = 1500
    private const val LENS_CHUNK_H = 3000
    private const val LENS_MIN_INTERVAL_MS = 400L
    private const val LENS_COOLDOWN_MS = 300_000L
    private const val LENS_RETRIES = 3
    private const val LENS_RETRY_BASE_MS = 1000L

    // Language hint as Manatan sends it for Japanese.
    private fun hintFor(lang: String) = if (lang == "ja") "jp" else lang

    private val gate = Mutex()
    private var lastRequestAt = 0L
    private var blockedUntil = 0L

    /**
     * Text of the whole page -> list of [LensLine] in page pixels. The page is split into strips
     * of at most [LENS_CHUNK_H] px so Lens receives strips of similar height (webtoon support).
     */
    suspend fun recognize(page: Bitmap, sourceLang: String): List<LensLine> {
        val hint = hintFor(sourceLang)
        val out = mutableListOf<LensLine>()
        val width = page.width
        val height = page.height
        lensChunks(height).forEachIndexed { chunkIndex, (y0, y1) ->
            var chunk = Bitmap.createBitmap(page, 0, y0, width, y1 - y0)
            val scale = min(1f, LENS_MAX_SIDE.toFloat() / max(chunk.width, chunk.height))
            if (scale < 1f) {
                val scaled = Bitmap.createScaledBitmap(
                    chunk,
                    max(1, (chunk.width * scale).toInt()),
                    max(1, (chunk.height * scale).toInt()),
                    true,
                )
                if (scaled != chunk) chunk.recycle()
                chunk = scaled
            }
            val png = encodeJpeg(chunk)
            val chunkWidth = chunk.width
            val chunkHeight = chunk.height
            chunk.recycle()
            val body = lensRequest(png, chunkWidth, chunkHeight, hint, Random.nextLong())
            val response = lensCall(body)
            val lines = try {
                lensParse(response)
            } catch (e: Exception) {
                throw LensException("Invalid Google Lens response (${e.message})")
            }
            for (line in lines) {
                val (x1, y1b, x2, y2b) = lensLineBox(
                    cx = line.cx,
                    cy = line.cy,
                    w = line.w,
                    h = line.h,
                    rot = line.rot,
                    chunkWidth = width,
                    chunkHeight = y1 - y0,
                    y0 = y0,
                )
                out.add(
                    LensLine(
                        text = line.text,
                        x1 = x1,
                        y1 = y1b,
                        x2 = x2,
                        y2 = y2b,
                        paragraphId = chunkIndex * 1_000_000L + line.paragraph,
                    ),
                )
            }
        }
        return out
    }

    /** Strips of at most [LENS_CHUNK_H] px of similar height (no tiny strips at the end). */
    private fun lensChunks(height: Int): List<Pair<Int, Int>> {
        val step = ceil(height / max(1, ceil(height.toDouble() / LENS_CHUNK_H).toInt()).toDouble()).toInt()
        return (0 until height step step).map { y -> y to min(height, y + step) }
    }

    private fun encodeJpeg(bitmap: Bitmap): ByteArray {
        val out = ByteArrayOutputStream()
        bitmap.compress(Bitmap.CompressFormat.JPEG, 90, out)
        return out.toByteArray()
    }

    // ------------------------------------------------------------------ protobuf (hand written)

    private fun varint(n: Long): ByteArray {
        val out = ByteArrayOutputStream()
        var v = n
        while (true) {
            val b = (v and 0x7F).toInt()
            v = v ushr 7
            if (v != 0L) {
                out.write(b or 0x80)
            } else {
                out.write(b)
                return out.toByteArray()
            }
        }
    }

    private fun pbVarint(field: Int, n: Long): ByteArray = varint(field.toLong() shl 3) + varint(n)

    private fun pbBytes(field: Int, data: ByteArray): ByteArray =
        varint(field.toLong() shl 3 or 2L) + varint(data.size.toLong()) + data

    private fun pbString(field: Int, text: String): ByteArray = pbBytes(field, text.toByteArray(Charsets.UTF_8))

    /** Request body for Lens: the image plus the "client" context (web, Chromium, language). */
    private fun lensRequest(image: ByteArray, width: Int, height: Int, lang: String, requestId: Long): ByteArray {
        val locale = pbString(1, lang) + pbString(2, "US") + pbString(3, "America/New_York")
        val client = pbVarint(1, 3) + pbVarint(2, 4) + pbBytes(4, locale)
        val ident = pbVarint(1, requestId) + pbVarint(2, 1) + pbVarint(3, 1)
        val context = pbBytes(3, ident) + pbBytes(4, client)
        val imageMsg = pbBytes(1, pbBytes(1, image)) + pbBytes(3, pbVarint(1, width.toLong()) + pbVarint(2, height.toLong()))
        return pbBytes(1, pbBytes(1, context) + pbBytes(3, imageMsg))
    }

    private fun readVarint(buf: ByteArray, i: Int): Pair<Long, Int> {
        var n = 0L
        var shift = 0
        var idx = i
        while (true) {
            if (idx >= buf.size || shift > 63) throw IllegalArgumentException("truncated message")
            val b = buf[idx].toInt() and 0xFF
            idx++
            n = n or ((b and 0x7F).toLong() shl shift)
            if (b and 0x80 == 0) return n to idx
            shift += 7
        }
    }

    /** Protobuf message -> {field number: [values]} (varints as Long, everything else as ByteArray). */
    private fun parseMessage(buf: ByteArray): Map<Int, List<Any>> {
        val out = mutableMapOf<Int, MutableList<Any>>()
        var i = 0
        while (i < buf.size) {
            val (key, ni) = readVarint(buf, i)
            i = ni
            val num = (key ushr 3).toInt()
            val wire = (key and 7L).toInt()
            val value: Any = when (wire) {
                0 -> {
                    val (v, ni2) = readVarint(buf, i)
                    i = ni2
                    v
                }
                2 -> {
                    val (len, ni2) = readVarint(buf, i)
                    i = ni2
                    val end = i + len.toInt()
                    if (end > buf.size) throw IllegalArgumentException("truncated message")
                    val bytes = buf.copyOfRange(i, end)
                    i = end
                    bytes
                }
                1 -> {
                    val bytes = buf.copyOfRange(i, i + 8)
                    i += 8
                    bytes
                }
                5 -> {
                    val bytes = buf.copyOfRange(i, i + 4)
                    i += 4
                    bytes
                }
                else -> throw IllegalArgumentException("unsupported wire type $wire")
            }
            out.getOrPut(num) { mutableListOf() }.add(value)
        }
        return out
    }

    private fun first(d: Map<Int, List<Any>>, k: Int): Any? = d[k]?.firstOrNull()

    private fun fixed32(d: Map<Int, List<Any>>, k: Int): Float? {
        val bytes = first(d, k) as? ByteArray ?: return null
        return ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).float
    }

    private data class RawLensLine(
        val text: String,
        val cx: Float,
        val cy: Float,
        val w: Float,
        val h: Float,
        val rot: Float,
        val paragraph: Long,
    )

    /**
     * Lens response -> list of lines with normalized (0..1) geometry relative to the sent image.
     * A line is the text of its words joined with their separators.
     */
    private fun lensParse(body: ByteArray): List<RawLensLine> {
        val objs = first(parseMessage(body), 2) as? ByteArray ?: return emptyList()
        val text = first(parseMessage(objs), 3) as? ByteArray ?: return emptyList()
        val layout = first(parseMessage(text), 1) as? ByteArray ?: return emptyList()
        val lines = mutableListOf<RawLensLine>()
        val paragraphs = parseMessage(layout)[1] ?: emptyList()
        paragraphs.forEachIndexed { pi, rawPara ->
            val para = parseMessage(rawPara as ByteArray)
            val rawLines = para[2] ?: emptyList()
            for (rawLine in rawLines) {
                val line = parseMessage(rawLine as ByteArray)
                val words = (line[1] ?: emptyList()).map { parseMessage(it as ByteArray) }
                val txt = words.joinToString("") { w ->
                    val t = first(w, 2) as? ByteArray
                    val sep = first(w, 3) as? ByteArray
                    (t?.toString(Charsets.UTF_8) ?: "") + (sep?.toString(Charsets.UTF_8) ?: "")
                }.trim()
                if (txt.isEmpty()) continue
                val geom = first(line, 2) as? ByteArray ?: continue
                val box = first(parseMessage(geom), 1) as? ByteArray ?: continue
                val f = parseMessage(box)
                lines.add(
                    RawLensLine(
                        text = txt,
                        cx = fixed32(f, 1) ?: 0f,
                        cy = fixed32(f, 2) ?: 0f,
                        w = fixed32(f, 3) ?: 0f,
                        h = fixed32(f, 4) ?: 0f,
                        rot = fixed32(f, 5) ?: 0f,
                        paragraph = pi.toLong(),
                    ),
                )
            }
        }
        return lines
    }

    /** Lens line (normalized, maybe rotated) -> box (x1, y1, x2, y2) in page pixels. */
    private fun lensLineBox(cx: Float, cy: Float, w: Float, h: Float, rot: Float, chunkWidth: Int, chunkHeight: Int, y0: Int): FloatArray {
        val cxp = cx * chunkWidth
        val cyp = cy * chunkHeight + y0
        val wp = w * chunkWidth
        val hp = h * chunkHeight
        val c = cos(rot)
        val s = sin(rot)
        val corners = listOf(-wp / 2 to -hp / 2, wp / 2 to -hp / 2, wp / 2 to hp / 2, -wp / 2 to hp / 2)
        val xs = corners.map { (lx, ly) -> lx * c - ly * s + cxp }
        val ys = corners.map { (lx, ly) -> lx * s + ly * c + cyp }
        return floatArrayOf(xs.min(), ys.min(), xs.max(), ys.max())
    }

    // ------------------------------------------------------------------ network

    private suspend fun lensCall(payload: ByteArray): ByteArray {
        var lastError: LensException = LensException("Google Lens did not respond")
        for (attempt in 1..LENS_RETRIES) {
            gate.withLock {
                val now = System.currentTimeMillis()
                if (now < blockedUntil) {
                    val minutes = ceil((blockedUntil - now) / 60000.0).toInt()
                    throw LensException(
                        "Google Lens temporarily limited your connection after too many requests. " +
                            "Wait about $minutes min and try again.",
                        blocked = true,
                    )
                }
                val wait = LENS_MIN_INTERVAL_MS - (now - lastRequestAt)
                if (wait > 0) delay(wait)
                lastRequestAt = System.currentTimeMillis()
            }
            try {
                return postToLens(payload)
            } catch (e: LensException) {
                // Do not insist on blocks (it extends them) nor on rejections (they are permanent).
                if (e.blocked || e.message?.startsWith("Google Lens rejected") == true) throw e
                lastError = e
            }
            if (attempt >= LENS_RETRIES) throw lastError
            delay(LENS_RETRY_BASE_MS * (1 shl attempt))
        }
        throw lastError
    }

    private fun postToLens(payload: ByteArray): ByteArray {
        val request = Request.Builder()
            .url(LENS_URL)
            .header("Content-Type", "application/x-protobuf")
            .header("User-Agent", LENS_USER_AGENT)
            .header("X-Goog-Api-Key", LENS_API_KEY)
            .post(payload.toRequestBody("application/x-protobuf".toMediaType()))
            .build()
        try {
            network.client.newCall(request).execute().use { response ->
                val code = response.code
                if (code == 429 || code == 403) {
                    blockedUntil = System.currentTimeMillis() + LENS_COOLDOWN_MS
                    throw LensException(
                        "Google Lens limited your connection (HTTP $code). Wait a few minutes and try again.",
                        blocked = true,
                    )
                }
                if (code in 400..499) {
                    throw LensException("Google Lens rejected the image (HTTP $code).")
                }
                if (code >= 500) {
                    throw LensException("Google Lens is not available (HTTP $code).")
                }
                return response.body.bytes()
            }
        } catch (e: LensException) {
            throw e
        } catch (e: Exception) {
            throw LensException("Could not connect to Google Lens (no internet?)")
        }
    }
}
