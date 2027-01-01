package eu.kanade.tachiyomi.ui.player.utils

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import androidx.core.net.toUri
import com.arthenica.ffmpegkit.FFmpegKit
import com.arthenica.ffmpegkit.FFmpegKitConfig
import com.arthenica.ffmpegkit.FFmpegSession
import com.arthenica.ffmpegkit.FFprobeKit
import com.arthenica.ffmpegkit.LogCallback
import com.arthenica.ffmpegkit.ReturnCode
import com.arthenica.ffmpegkit.StatisticsCallback
import com.yubyf.truetypeparser.TTFFile
import kotlinx.coroutines.Dispatchers
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.data.notification.Notifications
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.network.NetworkHelper
import eu.kanade.tachiyomi.network.awaitSuccess
import eu.kanade.tachiyomi.ui.player.controls.components.panels.SubtitlesBorderStyle
import eu.kanade.tachiyomi.ui.player.settings.SubtitleJustification
import eu.kanade.tachiyomi.ui.player.settings.SubtitlePreferences
import eu.kanade.tachiyomi.util.system.cancelNotification
import eu.kanade.tachiyomi.util.system.notify
import `is`.xyz.mpv.MPVLib
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import logcat.LogPriority
import okhttp3.Headers
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.storage.service.StorageManager
import tachiyomi.i18n.aniyomi.AYMR
import uy.kohesive.injekt.injectLazy
import java.io.File
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Exports the video that is currently playing together with its subtitles.
 *
 * When the real-time translation is enabled, every line of the subtitle track is translated first,
 * wrapped at two readable lines and saved **in the language you watch**, using the same subtitle
 * style you configured in the app (font, size, colors, border, position). The result is written to
 * the phone's Downloads folder through [MediaStore], so no storage permission is needed on
 * Android 10+ (the only versions this feature is offered on).
 *
 * The subtitles are burned into the picture by libass, the same engine the player uses, from an ASS
 * file with the style of the app (see [buildStyledAss]); the result is encoded with x264. Both live
 * in [FfmpegExport], an ffmpeg of its own for this feature, because the ffmpeg the player and the
 * downloader share has neither. The export walks down this ladder until something works:
 *
 * 1. **Burned in**: the styled subtitles become part of the picture (MP4, H.264). Only on arm64
 *    phones, where that ffmpeg exists.
 * 2. **MP4 with a selectable track**: the video and every audio track are copied as they are and the
 *    subtitles travel inside the file as a `mov_text` track. An `.srt` file is saved next to the
 *    video as well, so every player shows them. If the audio codec can't live inside MP4, only the
 *    audio is re-encoded (to AAC).
 * 3. **MKV**: whatever codecs the source has, copied, with the styled subtitles as a track. Plays
 *    in VLC, mpv, MX Player and the app itself.
 */
class SubtitleVideoExporter(
    private val context: Context,
    private val video: Video,
    private val trackProvider: () -> Int?,
    private val outputName: String,
    private val durationMillis: Long,
    private val preferences: SubtitlePreferences,
    private val translator: SubtitleTranslator,
) {

    private val network: NetworkHelper by injectLazy()
    private val storageManager: StorageManager by injectLazy()

    /** One subtitle line with its timing, already stripped of any markup. */
    data class Cue(val startMs: Long, val endMs: Long, val text: String)

    /** How the subtitles ended up inside the exported file. */
    enum class SaveMode { BURNED_IN, SELECTABLE_TRACK, MKV_TRACK }

    /** Result of [export]: the Uri of the file in Downloads and how the subtitles were saved. */
    data class ExportResult(
        val uri: Uri?,
        val mode: SaveMode,
        /** Uri of the `.srt` saved next to the video, when it applies. */
        val srtUri: Uri? = null,
    )

    /**
     * All the inputs of the ffmpeg command: the video, every separate audio track of the source
     * (some servers send video and audio in different streams; mpv plays both, and without them the
     * exported file would be silent) and the subtitle file.
     */
    private data class Inputs(
        /** Complete `-headers … -i url` arguments, one block per input, in order. */
        val inputArgs: List<String>,
        /** Separate audio inputs, between the video (input 0) and the subtitles (last input). */
        val separateAudioInputs: Int,
    ) {
        /** Index of the subtitle input. */
        val subtitleInput: Int get() = separateAudioInputs + 1

        /** The video plus every audio stream available (no subtitles: burning draws them itself). */
        val audioMaps: List<String>
            get() = buildList {
                add("-map")
                add("0:v:0")
                if (separateAudioInputs == 0) {
                    add("-map")
                    add("0:a?") // the audio lives inside the video input, if it is there
                } else {
                    for (i in 1..separateAudioInputs) {
                        add("-map")
                        add("$i:a?")
                    }
                }
            }

        /** The video, every audio stream available, and the subtitles as a stream. */
        val maps: List<String>
            get() = audioMaps + listOf("-map", "$subtitleInput:s")
    }

    /**
     * @return the [ExportResult] pointing at the file saved in Downloads.
     *
     * Every step verifies the output with ffprobe (video, audio and subtitle streams really present)
     * before calling it a success, so a broken export is reported instead of saved.
     */
    suspend fun export(): ExportResult {
        if (video.videoUrl.startsWith("magnet") || video.videoUrl.endsWith(".torrent")) {
            throw UnsupportedVideoException()
        }

        val trackIndex = trackProvider() ?: throw NoSubtitleTrackException()
        val subtitleFile = resolveSubtitleFile(trackIndex)
        val cues = withContext(Dispatchers.IO) { parseCues(subtitleFile.readText()) }
        if (cues.isEmpty()) throw IOException("No subtitle text found in the track")

        val texts = translateCues(cues)
        val font = prepareSubtitleFont()
        val assFile = withContext(Dispatchers.IO) { buildStyledAss(cues, texts, font.family) }
        val srtFile = withContext(Dispatchers.IO) { buildSrtFile(cues, texts) }
        val mp4File = File(context.cacheDir, EXPORT_FILE_NAME)
        val mkvFile = File(context.cacheDir, EXPORT_MKV_FILE_NAME)

        try {
            // 1. Burned into the picture by libass, encoded with x264. The audio is copied as it
            //    is; when its codec can't live inside MP4 the same encode is tried again with the
            //    audio converted to AAC.
            if (FfmpegExport.isAvailable) {
                for (reencodeAudio in listOf(false, true)) {
                    try {
                        burn(assFile, font.directory, mp4File, reencodeAudio)
                        verifyStreams(mp4File, requireSubtitleTrack = false)
                        return ExportResult(
                            saveToDownloads(mp4File, "$outputName.mp4", "video/mp4"),
                            SaveMode.BURNED_IN,
                        )
                    } catch (e: IOException) {
                        logcat(LogPriority.WARN, e) {
                            "Could not burn the subtitles into the video (audio re-encoded: $reencodeAudio)"
                        }
                        mp4File.delete()
                    }
                }
                logcat(LogPriority.WARN) { "Burning the subtitles failed; saving them as a track instead" }
            }

            // 2. MP4 with everything copied and the subtitles as a selectable mov_text track
            val inputs = buildInputs(srtFile)
            try {
                muxSubtitles(inputs, mp4File, trackIndex, reencodeAudio = false)
                verifyStreams(mp4File, requireSubtitleTrack = true)
                val uri = saveToDownloads(mp4File, "$outputName.mp4", "video/mp4")
                return ExportResult(uri, SaveMode.SELECTABLE_TRACK, saveSubtitleSidecar(srtFile))
            } catch (e: IOException) {
                logcat(LogPriority.WARN, e) { "MP4 copy export failed; trying with the audio re-encoded" }
                mp4File.delete()
            }

            // 2b. Same MP4, but the audio is re-encoded (codecs that can't live inside MP4)
            try {
                muxSubtitles(inputs, mp4File, trackIndex, reencodeAudio = true)
                verifyStreams(mp4File, requireSubtitleTrack = true)
                val uri = saveToDownloads(mp4File, "$outputName.mp4", "video/mp4")
                return ExportResult(uri, SaveMode.SELECTABLE_TRACK, saveSubtitleSidecar(srtFile))
            } catch (e: IOException) {
                logcat(LogPriority.WARN, e) { "MP4 export failed; falling back to MKV" }
                mp4File.delete()
            }

            // 3. MKV takes any codec the source may have, with the styled subtitles as a track
            muxToMkv(assFile, srtFile, mkvFile, trackIndex)
            verifyStreams(mkvFile, requireSubtitleTrack = true)
            return ExportResult(
                saveToDownloads(mkvFile, "$outputName.mkv", "video/x-matroska"),
                SaveMode.MKV_TRACK,
            )
        } finally {
            subtitleFile.delete()
            assFile.delete()
            srtFile.delete()
            font.directory?.deleteRecursively()
            mp4File.delete()
            mkvFile.delete()
            context.cancelNotification(Notifications.ID_VIDEO_EXPORT)
        }
    }

    /**
     * Makes the selected subtitle available as a local file: external tracks are copied/downloaded,
     * embedded ones are extracted with ffmpeg (the `subtitles` filter can't open the stream with the
     * headers of the source, so it needs a file on disk).
     */
    private suspend fun resolveSubtitleFile(trackIndex: Int): File {
        val cacheFile = File(context.cacheDir, SUBTITLE_FILE_NAME)
        val external = MPVLib.getPropertyString("track-list/$trackIndex/external-filename")

        if (external != null) {
            when {
                external.startsWith("content://") -> {
                    context.contentResolver.openInputStream(external.toUri())?.use { input ->
                        cacheFile.outputStream().use { input.copyTo(it) }
                    } ?: throw IOException("Can't open $external")
                }

                external.startsWith("http") -> {
                    val request = GET(external, video.headers ?: Headers.Builder().build())
                    network.client.newCall(request).awaitSuccess().use { response ->
                        response.body.byteStream().use { input ->
                            cacheFile.outputStream().use { input.copyTo(it) }
                        }
                    }
                }

                else -> File(external).copyTo(cacheFile, overwrite = true)
            }
            return cacheFile
        }

        val ffIndex = MPVLib.getPropertyInt("track-list/$trackIndex/ff-index")
            ?: throw NoSubtitleTrackException()
        if (MPVLib.getPropertyBoolean("track-list/$trackIndex/image") == true) {
            throw ImageSubtitleException()
        }

        runFfmpeg(
            videoInputArguments() + listOf(
                "-map", "0:$ffIndex",
                "-an", "-vn",
                "-c:s", "srt",
                "-y", cacheFile.absolutePath,
            ),
        )
        if (!cacheFile.exists() || cacheFile.length() == 0L) {
            throw IOException("Subtitle extraction failed")
        }
        return cacheFile
    }

    // ===== Input building =====

    /** Input arguments for one url: the headers the server wants, the source's stream options, the url. */
    private fun inputArgsFor(url: String, headers: Headers?, streamArgs: List<Pair<String, String>>?): List<String> {
        return when {
            url.startsWith("content://") -> listOf(
                "-i",
                FFmpegKitConfig.getSafParameter(context, url.toUri(), "rw") ?: url,
            )

            url.startsWith("http") -> {
                val headerArgs = if (headers != null && headers.size > 0) {
                    listOf("-headers", headers.joinToString("") { "${it.first}: ${it.second}\r\n" })
                } else {
                    emptyList()
                }
                val streamArgList = streamArgs.orEmpty().flatMap { (key, value) -> listOf("-$key", value) }
                headerArgs + streamArgList + listOf("-i", url)
            }

            else -> listOf("-i", url)
        }
    }

    /** Input arguments of the video alone, used by [resolveSubtitleFile]. */
    private fun videoInputArguments(): List<String> =
        inputArgsFor(video.videoUrl, video.headers, video.ffmpegStreamArgs)

    /**
     * Everything ffmpeg-kit has to read: the video, each separate audio track of the source (same ones
     * the player listens to, headers included) and the subtitle file.
     */
    private fun buildInputs(subtitleFile: File): Inputs {
        val audioInputs = video.audioTracks
            .filter { it.url.isNotBlank() }
            .map { inputArgsFor(it.url, video.headers, null) }
        return Inputs(
            inputArgs = inputArgsFor(video.videoUrl, video.headers, video.ffmpegStreamArgs) +
                audioInputs.flatten() +
                listOf("-i", subtitleFile.absolutePath),
            separateAudioInputs = audioInputs.size,
        )
    }

    /** Options of the source for the output side (like the downloader does), e.g. HLS variants. */
    private fun outputVideoArgs(): List<String> =
        video.ffmpegVideoArgs.flatMap { (key, value) -> listOf("-$key", value) }

    // ===== Subtitle parsing (SRT, WebVTT and ASS) =====

    private fun parseCues(content: String): List<Cue> {
        val normalized = content.replace("\r\n", "\n").replace("\r", "\n")
        return when {
            normalized.contains("[Script Info]") || normalized.contains("Dialogue:") -> parseAss(normalized)
            else -> parseSrt(normalized)
        }
    }

    private fun parseSrt(content: String): List<Cue> {
        val cues = mutableListOf<Cue>()
        val blocks = content.split("\n\n")
        for (block in blocks) {
            val lines = block.lines().filter { it.isNotBlank() }
            val timeLineIndex = lines.indexOfFirst { it.contains("-->") }
            if (timeLineIndex == -1) continue

            val times = lines[timeLineIndex].split("-->")
            val start = parseTimestamp(times.firstOrNull()?.trim())
            val end = parseTimestamp(times.getOrNull(1)?.trim())
            val text = lines.drop(timeLineIndex + 1)
                .joinToString("\n")
                .let(::cleanCueText)
            if (start == null || end == null || text.isEmpty()) continue
            cues.add(Cue(start, end, text))
        }
        return cues
    }

    private fun parseAss(content: String): List<Cue> {
        val cues = mutableListOf<Cue>()
        var textFieldIndex = 9
        var startFieldIndex = 1
        var endFieldIndex = 2
        var inEvents = false

        for (rawLine in content.lines()) {
            val line = rawLine.trim()
            when {
                line.equals("[Events]", ignoreCase = true) -> inEvents = true
                line.startsWith("[") && !line.equals("[Events]", ignoreCase = true) -> inEvents = false
                !inEvents -> Unit

                line.startsWith("Format:", ignoreCase = true) -> {
                    val fields = line.substringAfter(':').split(',').map { it.trim().lowercase() }
                    fields.indexOf("start").takeIf { it >= 0 }?.let { startFieldIndex = it }
                    fields.indexOf("end").takeIf { it >= 0 }?.let { endFieldIndex = it }
                    fields.indexOf("text").takeIf { it >= 0 }?.let { textFieldIndex = it }
                }

                line.startsWith("Dialogue:", ignoreCase = true) -> {
                    val body = line.substringAfter(':')
                    val parts = body.split(',', limit = maxOf(textFieldIndex, startFieldIndex, endFieldIndex) + 1)
                    if (parts.size <= maxOf(textFieldIndex, startFieldIndex, endFieldIndex)) continue
                    val start = parseTimestamp(parts.getOrNull(startFieldIndex)?.trim())
                    val end = parseTimestamp(parts.getOrNull(endFieldIndex)?.trim())
                    val text = cleanCueText(parts.getOrNull(textFieldIndex) ?: continue)
                    if (start == null || end == null || text.isEmpty()) continue
                    cues.add(Cue(start, end, text))
                }
            }
        }
        return cues
    }

    /**
     * `HH:MM:SS,mmm`, `HH:MM:SS.mmm` (WebVTT) and `H:MM:SS.cc` (ASS), all without a sign.
     * Written by hand, no pattern matching engine: Android's engine rejects patterns that
     * desktop Java accepts, and one bad pattern in this file would crash the whole class.
     * The behaviour is a faithful port of the old pattern that lived here, quirks included:
     * it tried every start position (leftmost match wins) and accepted fraction digits even
     * with no '.' or ',' in front of them.
     */
    private fun parseTimestamp(timestamp: String?): Long? {
        if (timestamp == null) return null
        val s = timestamp
        val n = s.length
        var p = 0
        while (p < n) {
            if (s[p] !in '0'..'9') {
                p++
                continue
            }
            parseTimestampAt(s, p)?.let { return it }
            p++
        }
        return null
    }

    /** One attempt, anchored at [start] (a digit): `hours:2-digit minutes:2-digit seconds` + fraction. */
    private fun parseTimestampAt(s: String, start: Int): Long? {
        val n = s.length
        var i = start
        while (i < n && s[i] in '0'..'9') i++
        val hours = s.substring(start, i).toLongOrNull() ?: return null
        if (i >= n || s[i] != ':') return null
        i++
        if (i + 2 > n || !isDigitAt(s, i) || !isDigitAt(s, i + 1)) return null
        val minutes = s.substring(i, i + 2).toLongOrNull() ?: return null
        i += 2
        if (i >= n || s[i] != ':') return null
        i++
        if (i + 2 > n || !isDigitAt(s, i) || !isDigitAt(s, i + 1)) return null
        val seconds = s.substring(i, i + 2).toLongOrNull() ?: return null
        i += 2
        // optional '.' or ',' separator, then 0-3 fraction digits — the digits were
        // accepted even when the separator was missing, and that is kept here
        var millis = 0L
        if (i < n && (s[i] == '.' || s[i] == ',')) i++
        val fractionStart = i
        while (i < n && i - fractionStart < 3 && s[i] in '0'..'9') i++
        val fraction = s.substring(fractionStart, i)
        if (fraction.isNotEmpty()) {
            millis = (fraction + "00").substring(0, 3).toLongOrNull() ?: return null
        }
        return ((hours * 60 + minutes) * 60 + seconds) * 1000 + millis
    }

    private fun isDigitAt(s: String, index: Int): Boolean = s[index] in '0'..'9'

    /**
     * Removes every `{...}` (ASS override tags) and `<...>` (HTML tags) span, then turns
     * `\h` into a space and `\n` / `\N` into a real line break. All written by hand, for
     * the same reason as [parseTimestamp]. Only closed spans are removed, and the
     * escapes are applied after the tags, exactly like the three chained passes did.
     */
    private fun cleanCueText(text: String): String {
        return replaceAssEscapes(removeDelimitedSpans(removeDelimitedSpans(text, '{', '}'), '<', '>'))
            .lines()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .joinToString("\n")
    }

    /** Removes every `open ... close` span (inclusive). An unclosed `open` is kept as-is. */
    private fun removeDelimitedSpans(text: String, open: Char, close: Char): String {
        if (text.indexOf(open) < 0) return text
        val sb = StringBuilder(text.length)
        var i = 0
        val n = text.length
        while (i < n) {
            val c = text[i]
            if (c == open) {
                val end = text.indexOf(close, i + 1)
                if (end > i) {
                    i = end + 1
                    continue
                }
            }
            sb.append(c)
            i++
        }
        return sb.toString()
    }

    /** `\h` becomes a space; `\n` and `\N` become a line break; every other backslash stays. */
    private fun replaceAssEscapes(text: String): String {
        if (text.indexOf('\\') < 0) return text
        val sb = StringBuilder(text.length)
        var i = 0
        val n = text.length
        while (i < n) {
            val c = text[i]
            if (c == '\\' && i + 1 < n) {
                val next = text[i + 1]
                if (next == 'h') {
                    sb.append(' ')
                    i += 2
                    continue
                }
                if (next == 'n' || next == 'N') {
                    sb.append('\n')
                    i += 2
                    continue
                }
            }
            sb.append(c)
            i++
        }
        return sb.toString()
    }

    // ===== Translation =====

    /**
     * Translates every cue to the language configured in the app; a line that fails to translate
     * keeps the original text. Translated lines are split in two so they read like real subtitles.
     */
    private suspend fun translateCues(cues: List<Cue>): List<String> {
        if (!preferences.translateSubtitles().get()) {
            return cues.map { it.text }
        }

        val language = preferences.translationLanguage().get()
        val texts = cues.map { it.text }.toMutableList()
        for ((index, cue) in cues.withIndex()) {
            if (cue.text.isBlank()) continue
            val translated = translator.translate(cue.text, language)
            texts[index] = SubtitleTranslator.wrapForSubtitle(translated ?: cue.text)
            notifyTranslating(index + 1, cues.size)
        }
        return texts
    }

    // ===== Styled ASS generation =====

    /**
     * Builds an ASS file with the translations and the subtitle style the user configured in the
     * app (font, size, colors, border, justification and position), so the exported video looks
     * like what the player shows.
     */
    private fun buildStyledAss(cues: List<Cue>, texts: List<String>, fontName: String): File {
        val fontSize = (preferences.subtitleFontSize().get() * preferences.subtitleFontScale().get()).roundToInt()
        val bold = if (preferences.boldSubtitles().get()) -1 else 0
        val italic = if (preferences.italicSubtitles().get()) -1 else 0

        val textArgb = preferences.textColorSubtitles().get()
        val borderArgb = preferences.borderColorSubtitles().get()
        val backArgb = preferences.backgroundColorSubtitles().get()
        val hasBackground = (backArgb ushr 24) != 0

        val borderStyle = when (preferences.borderStyleSubtitles().get()) {
            SubtitlesBorderStyle.BackgroundBox, SubtitlesBorderStyle.OpaqueBox -> 3
            else -> 3.takeIf { hasBackground } ?: 1
        }
        // In BorderStyle 3 the box is drawn with the outline colour (libass/VSFilter behaviour)
        val outlineColour = if (borderStyle == 3) {
            if (hasBackground) backArgb else borderArgb
        } else {
            borderArgb
        }
        val backColour = if (borderStyle == 3) borderArgb else backArgb

        val alignment = when (preferences.subtitleJustification().get()) {
            SubtitleJustification.Left -> 1
            SubtitleJustification.Right -> 3
            else -> 2
        }
        val marginV = (
            (100 - preferences.subtitlePos().get()).coerceIn(0, 100) / 100f * PLAY_RES_Y +
                SUBTITLE_BOTTOM_MARGIN
            ).roundToInt().coerceIn(SUBTITLE_BOTTOM_MARGIN, PLAY_RES_Y - 80)

        val delayMs = preferences.subtitlesDelay().get().toLong()

        val builder = StringBuilder()
        builder.append("[Script Info]\n")
        builder.append("ScriptType: v4.00+\n")
        builder.append("PlayResX: 1280\n")
        builder.append("PlayResY: $PLAY_RES_Y\n")
        builder.append("WrapStyle: 0\n")
        builder.append("ScaledBorderAndShadow: yes\n\n")
        builder.append("[V4+ Styles]\n")
        builder.append(STYLE_FORMAT_LINE).append('\n')
        builder.append(
            "Style: Default,$fontName,$fontSize," +
                "${assColour(textArgb)},&H00FFFFFF," +
                "${assColour(outlineColour)},${assColour(backColour)}," +
                "$bold,$italic,0,0,100,100,0,0," +
                "$borderStyle,${preferences.subtitleBorderSize().get()},${preferences.shadowOffsetSubtitles().get()}," +
                "$alignment,24,24,$marginV,1\n\n",
        )
        builder.append("[Events]\n")
        builder.append(EVENT_FORMAT_LINE).append('\n')

        for ((index, cue) in cues.withIndex()) {
            val text = texts.getOrNull(index).orEmpty()
            if (text.isBlank()) continue
            val start = (cue.startMs + delayMs).coerceAtLeast(0)
            val end = ((cue.endMs + delayMs).coerceAtLeast(0)).coerceAtLeast(start)
            builder.append("Dialogue: 0,")
            builder.append(assTime(start)).append(',').append(assTime(end))
            builder.append(",Default,,0,0,0,,")
            builder.append(text.replace("\n", "\\N"))
            builder.append('\n')
        }

        val file = File(context.cacheDir, ASS_FILE_NAME)
        file.writeText(builder.toString())
        return file
    }

    /** Android ARGB to the `&HAABBGGRR` colours used by ASS (alpha 0 = opaque). */
    private fun assColour(argb: Int): String {
        val alpha = 255 - (argb ushr 24)
        val blue = (argb ushr 16) and 0xFF
        val green = (argb ushr 8) and 0xFF
        val red = argb and 0xFF
        return "&H${alpha.toString(16).padStart(2, '0').uppercase()}" +
            blue.toString(16).padStart(2, '0').uppercase() +
            green.toString(16).padStart(2, '0').uppercase() +
            red.toString(16).padStart(2, '0').uppercase()
    }

    private fun assTime(millis: Long): String {
        val totalCentis = millis / 10
        val centis = totalCentis % 100
        val totalSeconds = totalCentis / 100
        return "%d:%02d:%02d.%02d".format(
            totalSeconds / 3600,
            (totalSeconds / 60) % 60,
            totalSeconds % 60,
            centis,
        )
    }

    // ===== Encoding =====

    // ===== Burning the subtitles into the picture =====

    /** The font the exported subtitles are drawn with, and where ffmpeg finds its files. */
    private class SubtitleFont(
        /** Family name as written inside the font files (what the ASS style refers to). */
        val family: String,
        /** Directory with the font files for libass, or null to let it look for fonts on its own. */
        val directory: File?,
    )

    /**
     * Picks the font the player uses for the subtitles and makes it available to libass.
     *
     * libass finds fonts by the family name written inside the files, and on Android there is no
     * font configuration for it to search in, so the files it needs are put in a directory of their
     * own (`fontsdir`): the font the user imported into the app, or the system font of the family
     * they chose (the default "Sans Serif" is Roboto on most phones).
     */
    private suspend fun prepareSubtitleFont(): SubtitleFont = withContext(Dispatchers.IO) {
        val wanted = preferences.subtitleFont().get()
        val directory = File(context.cacheDir, FONTS_DIR_NAME)
        directory.deleteRecursively()
        directory.mkdirs()

        fun familyOf(input: InputStream): String? = runCatching {
            TTFFile.open(input).families.values.firstOrNull()
        }.getOrNull()

        val imported = storageManager.getFontsDirectory()
            ?.listFiles()
            ?.firstOrNull { file ->
                val name = file.name?.lowercase() ?: return@firstOrNull false
                (name.endsWith(".ttf") || name.endsWith(".otf")) &&
                    file.openInputStream().use { familyOf(it) }?.equals(wanted, true) == true
            }
        if (imported != null) {
            imported.openInputStream().use { input ->
                File(directory, imported.name ?: "subtitle.ttf").outputStream().use { input.copyTo(it) }
            }
            return@withContext SubtitleFont(wanted, directory)
        }

        val system = File(SYSTEM_FONTS_DIR).listFiles().orEmpty()
            .filter { it.extension.equals("ttf", true) || it.extension.equals("otf", true) }
        val families = system.associateWith { file -> file.inputStream().use { familyOf(it) } }
        val family = listOf(wanted, "Roboto", "Noto Sans").firstOrNull { candidate ->
            families.values.any { it?.equals(candidate, true) == true }
        }
        if (family == null) {
            directory.deleteRecursively()
            return@withContext SubtitleFont(wanted, null)
        }

        // Every face of the family (regular, bold, italic...), so libass doesn't have to fake them
        families.forEach { (file, fileFamily) ->
            if (fileFamily.equals(family, ignoreCase = true)) {
                file.copyTo(File(directory, file.name), overwrite = true)
            }
        }
        SubtitleFont(family, directory)
    }

    /**
     * Burns the styled subtitles into the picture with libass and encodes the result as H.264,
     * with the ffmpeg of [FfmpegExport].
     *
     * The video is encoded again (the picture changes, so it can't be copied) at a quality that
     * keeps it visually close to the source; the audio is copied as it is or converted to AAC.
     */
    private suspend fun burn(
        assFile: File,
        fontsDirectory: File?,
        outputFile: File,
        reencodeAudio: Boolean,
    ) {
        // Descriptors of the sources opened on behalf of ffmpeg: they must outlive the run
        val opened = ArrayList<Closeable>()
        try {
            val sources = withContext(Dispatchers.IO) {
                // Sources that don't start at 0 (some MKV files start minutes in) are moved to 0 as
                // a whole, so the copied audio keeps matching the picture, which starts at 0
                val startOffset = probeStartTimeSeconds()?.takeIf { abs(it) >= 1.0 }?.let { listOf("-itsoffset", (-it).toString()) }.orEmpty()
                val videoArgs = startOffset + exportInputFor(video.videoUrl, video.ffmpegStreamArgs, opened)
                val audioInputs = video.audioTracks
                    .filter { it.url.isNotBlank() }
                    .map { exportInputFor(it.url, null, opened) }
                listOf(videoArgs) + audioInputs
            }

            val audioMaps = if (sources.size == 1) {
                listOf("-map", "0:a?") // the audio lives inside the video input, if it is there
            } else {
                (1 until sources.size).flatMap { listOf("-map", "$it:a?") }
            }
            val filter = buildString {
                // Timestamps start at 0, like the ones in the subtitle file
                append("setpts=PTS-STARTPTS,subtitles=filename='").append(assFile.absolutePath).append('\'')
                if (fontsDirectory != null) {
                    append(":fontsdir='").append(fontsDirectory.absolutePath).append('\'')
                }
                // x264 in the MP4 takes 8-bit YUV: 10-bit sources are converted on the way out
                append(",format=yuv420p")
            }
            val audioArgs = if (reencodeAudio) {
                // Starting at 0 like the picture, so both stay in sync
                listOf("-af", "asetpts=PTS-STARTPTS", "-c:a", "aac", "-b:a", "192k")
            } else {
                listOf("-c:a", "copy")
            }

            val code = FfmpegExport.run(
                listOf("-nostdin", "-hide_banner", "-y") + sources.flatten() + listOf("-map", "0:v:0") +
                    audioMaps + listOf("-vf", filter, "-c:v", "libx264", "-preset", "veryfast", "-crf", "20") +
                    audioArgs + listOf("-movflags", "+faststart") + outputVideoArgs() +
                    listOf(outputFile.absolutePath),
            ) { line -> onExportLog(line) }

            if (code != 0 || !outputFile.exists() || outputFile.length() == 0L) {
                throw IOException("ffmpeg exited with code $code")
            }
        } finally {
            opened.forEach { runCatching { it.close() } }
        }
    }

    /**
     * Input arguments of [FfmpegExport] for one url. Like [inputArgsFor], but `content://` sources
     * can't be handed over the ffmpeg-kit way (its `saf:` protocol): the file is opened here and
     * ffmpeg reads it through its descriptor.
     */
    private fun exportInputFor(
        url: String,
        streamArgs: List<Pair<String, String>>?,
        opened: MutableList<Closeable>,
    ): List<String> {
        if (!url.startsWith("content://")) return inputArgsFor(url, video.headers, streamArgs)

        val descriptor = context.contentResolver.openFileDescriptor(url.toUri(), "r")
            ?: throw IOException("Can't open $url")
        opened += descriptor
        return listOf("-i", "/proc/self/fd/${descriptor.fd}")
    }

    /** Where the video's timestamps start, in seconds (null when ffprobe can't tell). */
    private suspend fun probeStartTimeSeconds(): Double? = withContext(Dispatchers.IO) {
        val session = FFprobeKit.executeWithArguments(
            (listOf("-v", "error", "-show_entries", "format=start_time", "-of", "csv=p=0") +
                videoInputArguments()).toTypedArray(),
        )
        if (!ReturnCode.isSuccess(session.returnCode)) return@withContext null
        session.output.trim().toDoubleOrNull()
    }

    /** Follows ffmpeg's progress reports and shows them in the notification. */
    private fun onExportLog(line: String) {
        logcat(LogPriority.DEBUG) { line }
        val at = line.indexOf("time=")
        if (at < 0 || durationMillis <= 0) return
        val millis = parseExportTime(line.substring(at + 5).trim())
        if (millis > 0) notifyEncoding((millis * 100 / durationMillis).toInt().coerceIn(0, 100))
    }

    /** `HH:MM:SS.cc` (the `time=` field of ffmpeg's progress lines) to milliseconds. */
    private fun parseExportTime(text: String): Long {
        val parts = text.takeWhile { !it.isWhitespace() }.split(':')
        if (parts.size != 3) return 0
        val hours = parts[0].toLongOrNull() ?: return 0
        val minutes = parts[1].toLongOrNull() ?: return 0
        val seconds = parts[2].toDoubleOrNull() ?: return 0
        return ((hours * 60 + minutes) * 60 * 1000 + seconds * 1000).toLong()
    }

    /**
     * MP4 with the subtitles as a selectable `mov_text` track. The video and the audio are copied as
     * they are, which makes the export much faster than re-encoding; when [reencodeAudio] is set,
     * only the audio is converted to AAC (for codecs that can't be copied into MP4).
     */
    private suspend fun muxSubtitles(
        inputs: Inputs,
        outputFile: File,
        trackIndex: Int,
        reencodeAudio: Boolean,
    ) {
        val audioArgs = if (reencodeAudio) {
            listOf("-c:a", "aac", "-b:a", "192k")
        } else {
            listOf("-c:a", "copy")
        }
        val titleArgs = video.audioTracks
            .filter { it.url.isNotBlank() }
            .mapIndexed { index, track -> listOf("-metadata:s:a:$index", "title=${track.lang}") }
            .flatten()

        runFfmpeg(
            inputs.inputArgs + inputs.maps + listOf(
                "-c:v", "copy",
            ) + audioArgs + listOf(
                "-c:s", "mov_text",
                "-metadata:s:s:0", "language=${subtitleLanguage(trackIndex)}",
                "-disposition:s:0", "default",
                "-movflags", "+faststart",
            ) + titleArgs + outputVideoArgs() + listOf(
                "-y", outputFile.absolutePath,
            ),
        ) { percent -> notifyEncoding(percent) }

        if (!outputFile.exists() || outputFile.length() == 0L) {
            throw IOException("Video export failed")
        }
    }

    /**
     * Last resort: Matroska takes any codec the source may have. The subtitle track goes in as the
     * styled ASS (VLC, mpv and MX Player draw it with the style of the app); if the muxer rejects
     * it, as plain SRT.
     */
    private suspend fun muxToMkv(assFile: File, srtFile: File, outputFile: File, trackIndex: Int) {
        val language = subtitleLanguage(trackIndex)
        val containerArgs = listOf(
            "-c:v", "copy",
            "-c:a", "copy",
            "-c:s", "copy",
            "-metadata:s:s:0", "language=$language",
            "-disposition:s:0", "default",
            "-f", "matroska",
            "-y", outputFile.absolutePath,
        )

        try {
            val inputs = buildInputs(assFile)
            runFfmpeg(inputs.inputArgs + inputs.maps + containerArgs + outputVideoArgs()) { percent ->
                notifyEncoding(percent)
            }
        } catch (e: IOException) {
            logcat(LogPriority.WARN, e) { "ASS track rejected by Matroska; using plain SRT" }
            outputFile.delete()
            val inputs = buildInputs(srtFile)
            runFfmpeg(inputs.inputArgs + inputs.maps + containerArgs + outputVideoArgs()) { percent ->
                notifyEncoding(percent)
            }
        }

        if (!outputFile.exists() || outputFile.length() == 0L) {
            throw IOException("Video export failed")
        }
    }

    /** Throws when the file doesn't really have the streams it should have. */
    private fun verifyStreams(file: File, requireSubtitleTrack: Boolean) {
        val types = streamTypes(file)
        logcat(LogPriority.INFO) { "Video export: ${file.name} streams: $types" }
        if (!types.contains("video")) throw NoVideoTrackException()
        if (!types.contains("audio")) throw NoAudioTrackException()
        if (requireSubtitleTrack && !types.contains("subtitle")) throw IOException("No subtitle track in the export")
    }

    /** Codec type of every stream of a file, via the ffprobe the app already ships. */
    private fun streamTypes(file: File): List<String> {
        val session = FFprobeKit.execute(
            "-v error -show_entries stream=codec_type -of csv=p=0 \"${file.absolutePath}\"",
        )
        if (!ReturnCode.isSuccess(session.returnCode)) return emptyList()
        return session.output
            .lines()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
    }

    /** Plain SRT with the (translated) lines, the format every `mov_text` encoder is happy with. */
    private fun buildSrtFile(cues: List<Cue>, texts: List<String>): File {
        val delayMs = preferences.subtitlesDelay().get().toLong()
        val builder = StringBuilder()
        var index = 0
        for ((position, cue) in cues.withIndex()) {
            val text = texts.getOrNull(position).orEmpty()
            if (text.isBlank()) continue
            val start = (cue.startMs + delayMs).coerceAtLeast(0)
            val end = ((cue.endMs + delayMs).coerceAtLeast(0)).coerceAtLeast(start)
            index++
            builder.append(index).append('\n')
            builder.append(srtTime(start)).append(" --> ").append(srtTime(end)).append('\n')
            builder.append(text).append("\n\n")
        }

        val file = File(context.cacheDir, SRT_FILE_NAME)
        file.writeText(builder.toString())
        return file
    }

    /** Language tag written into the exported subtitle track. */
    private fun subtitleLanguage(trackIndex: Int): String {
        val trackLanguage = MPVLib.getPropertyString("track-list/$trackIndex/lang")
            ?.trim()
            ?.takeIf { it.isNotBlank() }
        return if (preferences.translateSubtitles().get()) {
            preferences.translationLanguage().get().ifBlank { trackLanguage ?: "und" }
        } else {
            trackLanguage ?: "und"
        }
    }

    /** `HH:MM:SS,mmm`, the SRT timestamp format. */
    private fun srtTime(millis: Long): String {
        val total = millis / 1000
        return "%02d:%02d:%02d,%03d".format(
            total / 3600,
            (total / 60) % 60,
            total % 60,
            millis % 1000,
        )
    }

    private suspend fun runFfmpeg(
        arguments: List<String>,
        onProgress: ((Int) -> Unit)? = null,
    ): FFmpegSession {
        val logCallback = LogCallback { log ->
            log.message?.let { logcat(LogPriority.DEBUG) { it } }
        }
        val statisticsCallback = StatisticsCallback { statistics ->
            if (durationMillis > 0 && statistics.time > 0) {
                onProgress?.invoke((statistics.time * 100 / durationMillis).toInt().coerceIn(0, 100))
            }
        }

        return suspendCancellableCoroutine { continuation ->
            val session = FFmpegKit.executeWithArgumentsAsync(
                arguments.toTypedArray(),
                { session ->
                    if (ReturnCode.isSuccess(session.returnCode)) {
                        continuation.resume(session)
                    } else {
                        continuation.resumeWithException(
                            IOException(session.output ?: "ffmpeg finished with an error"),
                        )
                    }
                },
                logCallback,
                statisticsCallback,
            )
            continuation.invokeOnCancellation { session.cancel() }
        }
    }

    // ===== Progress notifications =====

    private fun notifyTranslating(done: Int, total: Int) {
        // Throttle: the notification doesn't need to follow every single line
        if (done != total && done % TRANSLATION_NOTIFICATION_STEP != 0) return
        context.notify(Notifications.ID_VIDEO_EXPORT, Notifications.CHANNEL_VIDEO_EXPORT) {
            setContentTitle(
                context.stringResource(AYMR.strings.video_export_translating, done, total),
            )
            setProgress(total, done, false)
            setSmallIcon(eu.kanade.tachiyomi.R.drawable.ic_ani)
            setOngoing(true)
            setOnlyAlertOnce(true)
        }
    }

    private fun notifyEncoding(percent: Int) {
        context.notify(Notifications.ID_VIDEO_EXPORT, Notifications.CHANNEL_VIDEO_EXPORT) {
            setContentTitle(context.stringResource(AYMR.strings.video_export_encoding))
            setProgress(100, percent, percent <= 0)
            setSmallIcon(eu.kanade.tachiyomi.R.drawable.ic_ani)
            setOngoing(true)
            setOnlyAlertOnce(true)
        }
    }

    // ===== Downloads =====

    private fun saveToDownloads(source: File, displayName: String, mime: String): Uri {
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, displayName)
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }

        val uri = resolver.insert(
            MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),
            values,
        ) ?: throw IOException("Can't create the download entry")

        try {
            resolver.openOutputStream(uri)?.use { output ->
                source.inputStream().use { input -> input.copyTo(output) }
            } ?: throw IOException("Can't open the download entry")

            values.clear()
            values.put(MediaStore.MediaColumns.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
        } catch (e: Exception) {
            resolver.delete(uri, null, null)
            throw e
        }

        return uri
    }

    /** Saves the `.srt` next to the video, so players that ignore embedded tracks show them too. */
    private fun saveSubtitleSidecar(srtFile: File): Uri? {
        return try {
            saveToDownloads(srtFile, "$outputName.srt", "application/x-subrip")
        } catch (e: Exception) {
            logcat(LogPriority.WARN, e) { "Could not save the .srt next to the video" }
            null
        }
    }

    class NoSubtitleTrackException : IOException("No subtitle track selected")
    class ImageSubtitleException : IOException("Image subtitles can't be burned in")
    class UnsupportedVideoException : IOException("This video can't be exported")
    class NoAudioTrackException : IOException("The export has no audio track")
    class NoVideoTrackException : IOException("The export has no video track")

    companion object {
        // Same reference height the player uses for its subtitle options
        private const val PLAY_RES_Y = 720
        private const val SUBTITLE_BOTTOM_MARGIN = 22
        private const val SYSTEM_FONTS_DIR = "/system/fonts"

        /** Where the font files of an export are copied for libass (deleted when it is over). */
        private const val FONTS_DIR_NAME = "export_fonts"
        private const val TRANSLATION_NOTIFICATION_STEP = 5

        private const val EXPORT_FILE_NAME = "aniyomi_export.mp4"
        private const val EXPORT_MKV_FILE_NAME = "aniyomi_export.mkv"
        private const val SUBTITLE_FILE_NAME = "aniyomi_export_subtitle.srt"
        private const val ASS_FILE_NAME = "aniyomi_export_styled.ass"
        private const val SRT_FILE_NAME = "aniyomi_export_subtitle_track.srt"

        private const val STYLE_FORMAT_LINE =
            "Format: Name, Fontname, Fontsize, PrimaryColour, SecondaryColour, OutlineColour, " +
                "BackColour, Bold, Italic, Underline, StrikeOut, ScaleX, ScaleY, Spacing, Angle, " +
                "BorderStyle, Outline, Shadow, Alignment, MarginL, MarginR, MarginV, Encoding"
        private const val EVENT_FORMAT_LINE =
            "Format: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text"
    }
}
