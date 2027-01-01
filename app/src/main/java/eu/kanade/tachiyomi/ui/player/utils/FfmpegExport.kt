package eu.kanade.tachiyomi.ui.player.utils

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume

/**
 * The ffmpeg used only to export a video with its subtitles burned into the picture.
 *
 * It is `libffmpeg_export.so`: a copy of ffmpeg with libass (the subtitle renderer of the player),
 * x264 and freetype linked statically, built by `scripts/build_ffmpeg_export.sh` and kept apart
 * from the ffmpeg-kit the player and the downloader share. Those two must never be mixed: the
 * player links against ffmpeg-kit's `libav*.so` and only works with that exact build, which has
 * neither libass nor x264. This copy only exists for arm64 phones.
 */
object FfmpegExport {

    fun interface Listener {
        /** One line of ffmpeg's output ("frame= ... time=00:00:05.12 ..." and so on). Any thread. */
        fun onLog(line: String)
    }

    /** True when the library could be loaded: only on arm64 phones. */
    val isAvailable: Boolean by lazy {
        runCatching { System.loadLibrary("ffmpeg_export") }.isSuccess
    }

    /** ffmpeg keeps global state, so only one export can run at a time. */
    private val running = AtomicBoolean(false)

    /**
     * Runs ffmpeg with [arguments] (the options only, without the program name) until it finishes.
     *
     * @return ffmpeg's exit code: 0 when it worked.
     * Cancelling the coroutine stops ffmpeg the way Ctrl+C does and returns when it has exited.
     */
    suspend fun run(arguments: List<String>, onLog: (String) -> Unit): Int = withContext(Dispatchers.IO) {
        check(running.compareAndSet(false, true)) { "Another export is already running" }
        try {
            suspendCancellableCoroutine { continuation ->
                val listener = Listener { line ->
                    if (continuation.isActive) onLog(line)
                }
                continuation.invokeOnCancellation { nativeCancel() }
                val code = nativeRun(arguments.toTypedArray(), listener)
                if (continuation.isActive) continuation.resume(code)
            }
        } finally {
            running.set(false)
        }
    }

    private external fun nativeRun(arguments: Array<String>, listener: Listener): Int

    private external fun nativeCancel()
}
