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
import com.arthenica.ffmpegkit.LogCallback
import com.arthenica.ffmpegkit.ReturnCode
import com.arthenica.ffmpegkit.StatisticsCallback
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
import logcat.LogPriority
import okhttp3.Headers
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.core.common.util.system.logcat
import tachiyomi.i18n.aniyomi.AYMR
import uy.kohesive.injekt.injectLazy
import java.io.File
import java.io.IOException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.roundToInt

/**
 * Exports the video that is currently playing with its subtitles burned in.
 *
 * When the real-time translation is enabled, every line of the subtitle track is translated first,
 * wrapped at two readable lines and burned **in the language you watch**, using the same subtitle
 * style you configured in the app (font, size, colors, border, position). The result is an MP4
 * written to the phone's Downloads folder through [MediaStore], so no storage permission is needed
 * on Android 10+ (the only versions this feature is offered on).
 *
 * Burning subtitles requires re-encoding the video; [ffmpeg][FFmpegKit] does the whole job while a
 * progress notification is shown.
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

    /** One subtitle line with its timing, already stripped of any markup. */
    data class Cue(val startMs: Long, val endMs: Long, val text: String)

    /** @return the [Uri] of the MP4 saved in Downloads. */
    suspend fun export(): Uri {
        if (video.videoUrl.startsWith("magnet") || video.videoUrl.endsWith(".torrent")) {
            throw UnsupportedVideoException()
        }

        val trackIndex = trackProvider() ?: throw NoSubtitleTrackException()
        val subtitleFile = resolveSubtitleFile(trackIndex)
        val cues = parseCues(subtitleFile.readText())
        if (cues.isEmpty()) throw IOException("No subtitle text found in the track")

        val texts = translateCues(cues)
        val assFile = buildStyledAss(cues, texts)
        val outputFile = File(context.cacheDir, EXPORT_FILE_NAME)

        try {
            burn(assFile, outputFile)
            return saveToDownloads(outputFile)
        } finally {
            subtitleFile.delete()
            assFile.delete()
            outputFile.delete()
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

    /** `HH:MM:SS,mmm`, `HH:MM:SS.mmm` (WebVTT) and `H:MM:SS.cc` (ASS), all without a sign. */
    private fun parseTimestamp(timestamp: String?): Long? {
        if (timestamp == null) return null
        val match = timestampRegex.find(timestamp) ?: return null
        val hours = match.groupValues[1].toLongOrNull() ?: return null
        val minutes = match.groupValues[2].toLongOrNull() ?: return null
        val seconds = match.groupValues[3].toLongOrNull() ?: return null
        val fraction = match.groupValues[4]
        val millis = when (fraction.length) {
            0 -> 0L
            else -> (fraction + "00").substring(0, 3).toLongOrNull() ?: return null
        }
        return ((hours * 60 + minutes) * 60 + seconds) * 1000 + millis
    }

    private fun cleanCueText(text: String): String {
        return text
            .replace(overrideTagRegex, "")
            .replace(htmlTagRegex, "")
            .replace(assHardSpaceRegex, " ")
            .replace(assNewLineRegex, "\n")
            .lines()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .joinToString("\n")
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
    private fun buildStyledAss(cues: List<Cue>, texts: List<String>): File {
        val fontName = preferences.subtitleFont().get()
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

    private suspend fun burn(subtitleFile: File, outputFile: File) {
        val filter = "subtitles=filename=${subtitleFile.absolutePath}:fontsdir=$SYSTEM_FONTS_DIR"
        runFfmpeg(
            videoInputArguments() + listOf(
                "-vf", filter,
                "-c:v", "libx264",
                "-crf", "23",
                "-preset", "veryfast",
                "-c:a", "aac",
                "-b:a", "192k",
                "-movflags", "+faststart",
                "-y", outputFile.absolutePath,
            ),
        ) { percent -> notifyEncoding(percent) }

        if (!outputFile.exists() || outputFile.length() == 0L) {
            throw IOException("Video export failed")
        }
    }

    /** Input arguments for ffmpeg: the video URL with the headers of the source, or a SAF path. */
    private fun videoInputArguments(): List<String> {
        val url = video.videoUrl
        return when {
            url.startsWith("content://") -> listOf(
                "-i",
                FFmpegKitConfig.getSafParameter(context, url.toUri(), "rw") ?: url,
            )

            url.startsWith("http") -> {
                val headers = video.headers
                val headerArgs = if (headers != null && headers.size > 0) {
                    listOf("-headers", headers.joinToString("") { "${it.first}: ${it.second}\r\n" })
                } else {
                    emptyList()
                }
                headerArgs + listOf("-i", url)
            }

            else -> listOf("-i", url)
        }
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

    private fun saveToDownloads(source: File): Uri {
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, "$outputName.mp4")
            put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4")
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

    class NoSubtitleTrackException : IOException("No subtitle track selected")
    class ImageSubtitleException : IOException("Image subtitles can't be burned in")
    class UnsupportedVideoException : IOException("This video can't be exported")

    companion object {
        // Same reference height the player uses for its subtitle options
        private const val PLAY_RES_Y = 720
        private const val SUBTITLE_BOTTOM_MARGIN = 22
        private const val SYSTEM_FONTS_DIR = "/system/fonts"
        private const val TRANSLATION_NOTIFICATION_STEP = 5

        private const val EXPORT_FILE_NAME = "aniyomi_export.mp4"
        private const val SUBTITLE_FILE_NAME = "aniyomi_export_subtitle.srt"
        private const val ASS_FILE_NAME = "aniyomi_export_styled.ass"

        private val timestampRegex = Regex("(\\d+):(\\d{2}):(\\d{2})[.,]?(\\d{0,3})")
        private val overrideTagRegex = Regex("\\{[^}]*\\}")
        private val htmlTagRegex = Regex("<[^>]*>")
        private val assHardSpaceRegex = Regex("\\\\h")
        private val assNewLineRegex = Regex("\\\\[nN]")

        private const val STYLE_FORMAT_LINE =
            "Format: Name, Fontname, Fontsize, PrimaryColour, SecondaryColour, OutlineColour, " +
                "BackColour, Bold, Italic, Underline, StrikeOut, ScaleX, ScaleY, Spacing, Angle, " +
                "BorderStyle, Outline, Shadow, Alignment, MarginL, MarginR, MarginV, Encoding"
        private const val EVENT_FORMAT_LINE =
            "Format: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text"
    }
}
