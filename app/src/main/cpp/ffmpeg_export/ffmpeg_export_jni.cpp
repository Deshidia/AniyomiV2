// JNI entry point of libffmpeg_export.so: a self-contained copy of ffmpeg (libass, x264, freetype,
// harfbuzz, fribidi, dav1d and mbedtls linked statically into this library) that the app uses only
// to export a video with its subtitles burned into the picture. It is kept apart from the ffmpeg
// the player and the downloader share (libavcodec.so and friends): every symbol is hidden except
// the JNI ones, so the two copies can never see each other.
//
// Built by scripts/build_ffmpeg_export.sh. The result is committed as
// app/src/main/jniLibs/arm64-v8a/libffmpeg_export.so, so the NDK is not needed to build the app.

#include <jni.h>

#include <pthread.h>
#include <setjmp.h>
#include <signal.h>
#include <stdarg.h>
#include <stdlib.h>
#include <string.h>

#include "libavutil/log.h"

// fftools/ffmpeg.c, linked in from the ffmpeg build
extern "C" int main(int argc, char **argv);

static JavaVM *vm;
static pthread_mutex_t lock = PTHREAD_MUTEX_INITIALIZER;
static jobject listener;      // global reference, guarded by lock
static jmethodID on_log;      // guarded by lock
static jmp_buf return_to_caller;

// fftools ends its fatal errors with exit(); inside an app that would kill the process, so the
// linker is told to route every exit() here (--wrap=exit) and the call unwinds to nativeRun instead.
extern "C" void __wrap_exit(int status) {
    longjmp(return_to_caller, status != 0 ? status : 1);
}

// ffmpeg reports its progress ("frame= ... time=00:00:05.12 ...") through av_log: forward each
// line to the app. May be called from any thread.
static void log_callback(void *ptr, int level, const char *fmt, va_list args) {
    if (level > av_log_get_level()) return;

    char line[1024];
    if (av_log_format_line2(ptr, level, fmt, args, line, sizeof(line), NULL) <= 0) return;
    line[strcspn(line, "\n")] = '\0';

    JNIEnv *env = NULL;
    bool attached = false;
    if (vm->GetEnv((void **)&env, JNI_VERSION_1_6) != JNI_OK) {
        if (vm->AttachCurrentThread(&env, NULL) != JNI_OK) return;
        attached = true;
    }

    pthread_mutex_lock(&lock);
    jobject target = listener;
    jmethodID method = on_log;
    pthread_mutex_unlock(&lock);

    if (target && method) {
        jstring text = env->NewStringUTF(line);
        if (text) {
            env->CallVoidMethod(target, method, text);
            env->DeleteLocalRef(text);
        }
        // A problem on the Java side must not take the encoder down
        if (env->ExceptionCheck()) env->ExceptionClear();
    }

    if (attached) vm->DetachCurrentThread();
}

extern "C" JNIEXPORT jint JNI_OnLoad(JavaVM *ptr, void *reserved) {
    vm = ptr;
    // A stop request arriving while ffmpeg isn't running (it installs its own handler for the
    // signal when it starts) must not kill the app: outside of a run the signal is ignored
    signal(SIGINT, SIG_IGN);
    return JNI_VERSION_1_6;
}

// Runs ffmpeg's main() with the given arguments (argv[0] included, like a command line) until it
// finishes. Returns ffmpeg's exit code (255 when it was interrupted with nativeCancel).
extern "C" JNIEXPORT jint JNICALL
Java_eu_kanade_tachiyomi_ui_player_utils_FfmpegExport_nativeRun(
    JNIEnv *env, jobject self, jobjectArray arguments, jobject logs) {
    int argc = (int)env->GetArrayLength(arguments);
    char **argv = (char **)calloc((size_t)argc + 1, sizeof(char *));
    if (!argv) return -1;
    for (int i = 0; i < argc; i++) {
        jstring item = (jstring)env->GetObjectArrayElement(arguments, i);
        const char *utf = env->GetStringUTFChars(item, NULL);
        argv[i] = utf ? strdup(utf) : NULL;
        env->ReleaseStringUTFChars(item, utf);
        env->DeleteLocalRef(item);
    }

    pthread_mutex_lock(&lock);
    if (listener) env->DeleteGlobalRef(listener);
    listener = env->NewGlobalRef(logs);
    jclass type = env->GetObjectClass(logs);
    on_log = env->GetMethodID(type, "onLog", "(Ljava/lang/String;)V");
    env->DeleteLocalRef(type);
    pthread_mutex_unlock(&lock);

    // Everything ffmpeg prints goes to the app instead of stderr
    av_log_set_callback(log_callback);

    int result;
    if (setjmp(return_to_caller) == 0) {
        result = main(argc, argv);
    } else {
        result = 1;   // exit() was intercepted above; the real code is lost by longjmp, errors are 1
    }

    pthread_mutex_lock(&lock);
    if (listener) {
        env->DeleteGlobalRef(listener);
        listener = NULL;
    }
    pthread_mutex_unlock(&lock);

    for (int i = 0; i < argc; i++) free(argv[i]);
    free(argv);
    return result;
}

// Stops a running export the way Ctrl+C does: ffmpeg notices the signal, writes what it has and
// exits. Signals are process-wide, but only ffmpeg handles SIGINT.
extern "C" JNIEXPORT void JNICALL
Java_eu_kanade_tachiyomi_ui_player_utils_FfmpegExport_nativeCancel(JNIEnv *env, jobject self) {
    raise(SIGINT);
}
