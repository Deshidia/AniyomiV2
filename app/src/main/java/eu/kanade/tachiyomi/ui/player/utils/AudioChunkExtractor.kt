package eu.kanade.tachiyomi.ui.player.utils

import android.content.Context
import android.net.Uri
import com.arthenica.ffmpegkit.FFmpegKit
import com.arthenica.ffmpegkit.FFmpegKitConfig
import com.arthenica.ffmpegkit.Level
import com.arthenica.ffmpegkit.LogCallback
import com.arthenica.ffmpegkit.StatisticsCallback
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import logcat.LogPriority
import tachiyomi.core.common.util.system.logcat
import java.io.File
import kotlin.coroutines.resume

/**
 * Where the audio of the current video can be read from by ffmpeg.
 *
 * @property input http(s) URL, absolute path, or null when [contentUri] is used
 * @property contentUri `content://` document (ffmpeg can only read it through a SAF parameter)
 * @property headers HTTP headers the server expects (only used for http(s) inputs)
 * @property inputArgs extra ffmpeg input options provided by the source (only used for http(s) inputs)
 * @property streamMap ffmpeg `-map` expression of the audio stream to read, like `0:a:0` or `0:2`
 */
data class AudioSource(
    val input: String?,
    val contentUri: Uri?,
    val headers: List<Pair<String, String>>,
    val inputArgs: List<Pair<String, String>>,
    val streamMap: String,
)

sealed interface AudioChunkResult {
    /** The WAV was written and contains audio. */
    data object Ready : AudioChunkResult

    /** ffmpeg worked but there is (almost) no audio at that position, e.g. after the end of the video. */
    data object Empty : AudioChunkResult

    /** ffmpeg failed. [noAudioStream] is true when the problem is that the selected stream doesn't exist. */
    data class Failed(val message: String, val noAudioStream: Boolean) : AudioChunkResult
}

/**
 * Cuts a few seconds of audio out of the video and converts them to 16 kHz mono 16-bit WAV, which is
 * what speech models want (Gemini downsamples everything to that anyway, so nothing is lost and requests
 * stay small). Uses ffmpeg-kit, which the downloader already ships, so it works with HLS, MKV, MP4, local
 * files and every other input ffmpeg understands.
 */
class AudioChunkExtractor(private val context: Context) {

    suspend fun extract(
        source: AudioSource,
        startSeconds: Int,
        durationSeconds: Int,
        output: File,
    ): AudioChunkResult {
        output.parentFile?.mkdirs()
        output.delete()

        val input = source.contentUri
            ?.let { FFmpegKitConfig.getSafParameter(context, it, "r") }
            ?: source.input
            ?: return AudioChunkResult.Failed("No audio input", noAudioStream = false)
        val isHttp = input.startsWith("http://") || input.startsWith("https://")

        val args = buildList {
            add("-y")
            add("-hide_banner")
            add("-loglevel")
            add("warning")
            if (isHttp) {
                if (source.headers.isNotEmpty()) {
                    add("-headers")
                    add(source.headers.joinToString("") { (key, value) -> "$key: $value\r\n" })
                }
                source.inputArgs.forEach { (key, value) ->
                    add("-$key")
                    add(value)
                }
            }
            // Input options: seek to the slice and read only as much as needed
            add("-ss")
            add(startSeconds.toString())
            add("-t")
            add(durationSeconds.toString())
            add("-i")
            add(input)
            add("-map")
            add(source.streamMap)
            add("-vn")
            add("-sn")
            add("-dn")
            add("-ac")
            add("1")
            add("-ar")
            add("16000")
            add("-c:a")
            add("pcm_s16le")
            add("-f")
            add("wav")
            add(output.absolutePath)
        }.toTypedArray()

        val outcome = withTimeoutOrNull(EXTRACTION_TIMEOUT_MS) { run(args) }
            ?: return AudioChunkResult.Failed("Timed out reading the audio", noAudioStream = false)

        if (!outcome.success) {
            output.delete()
            val message = outcome.lastLine.ifBlank { "ffmpeg failed" }
            val noStream = message.contains("matches no streams", ignoreCase = true) ||
                message.contains("does not contain any stream", ignoreCase = true)
            return AudioChunkResult.Failed(message, noAudioStream = noStream)
        }

        return if (output.exists() && output.length() >= MIN_WAV_BYTES) {
            AudioChunkResult.Ready
        } else {
            output.delete()
            AudioChunkResult.Empty
        }
    }

    private class Outcome(val success: Boolean, val lastLine: String)

    private suspend fun run(args: Array<String>): Outcome = suspendCancellableCoroutine { continuation ->
        val session = FFmpegKit.executeWithArgumentsAsync(
            args,
            { finished ->
                val lastLine = finished.output
                    ?.lines()
                    ?.lastOrNull { it.isNotBlank() }
                    .orEmpty()
                if (continuation.isActive) {
                    continuation.resume(Outcome(finished.returnCode.isValueSuccess, lastLine))
                }
            },
            LogCallback { log ->
                if (log.level <= Level.AV_LOG_WARNING) {
                    log.message?.let { logcat(LogPriority.DEBUG) { "ffmpeg: ${it.trim()}" } }
                }
            },
            StatisticsCallback { },
        )
        continuation.invokeOnCancellation { session.cancel() }
    }

    companion object {
        // 0.5 s of 16 kHz mono 16-bit audio
        private const val MIN_WAV_BYTES = 16_000L

        private const val EXTRACTION_TIMEOUT_MS = 2 * 60 * 1000L
    }
}
