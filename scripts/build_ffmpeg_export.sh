#!/bin/bash
# Builds libffmpeg_export.so for arm64 Android: ffmpeg with libass, x264, freetype and mbedtls linked
# statically, plus the JNI wrapper of app/src/main/cpp/ffmpeg_export. The app uses it to export a
# video with its subtitles burned into the picture, apart from the ffmpeg the player shares.
#
# Needs: a Linux x86_64 host, the Android NDK r27+ (unpacked), make, pkg-config, pip (meson and ninja
# are installed into $WORK with it when missing) and the sources listed below (downloaded
# automatically unless already in $WORK/dl). Everything is built in $WORK.
#
# Usage: build_ffmpeg_export.sh [path-of-the-repo]      (variables: NDK, WORK, JOBS)
set -euo pipefail

REPO="${1:-$(cd "$(dirname "$0")/.." && pwd)}"
NDK="${NDK:-$HOME/android-env/ndk}"
WORK="${WORK:-$HOME/android-env/ffmpeg-export}"
JOBS="${JOBS:-$(nproc)}"
API=26
TRIPLE=aarch64-linux-android

TOOLCHAIN="$NDK/toolchains/llvm/prebuilt/linux-x86_64"
[ -x "$TOOLCHAIN/bin/${TRIPLE}${API}-clang" ] || { echo "NDK not found at $NDK"; exit 1; }
CC="$TOOLCHAIN/bin/${TRIPLE}${API}-clang"
CXX="$TOOLCHAIN/bin/${TRIPLE}${API}-clang++"
AR="$TOOLCHAIN/bin/llvm-ar"
RANLIB="$TOOLCHAIN/bin/llvm-ranlib"
NM="$TOOLCHAIN/bin/llvm-nm"
STRIP="$TOOLCHAIN/bin/llvm-strip"

# Versions (the tarballs may be dropped by hand in $WORK/dl under these names)
FFMPEG_VERSION=7.1.4      # same minor as the ffmpeg the player uses
X264_VERSION=stable       # git branch, mirrored on GitHub
LIBASS_VERSION=0.17.3
HARFBUZZ_VERSION=8.5.0   # text shaping, required by libass
FRIBIDI_VERSION=1.0.16   # right-to-left text, required by libass
FREETYPE_VERSION=2.13.3
DAV1D_VERSION=1.5.1      # AV1 decoder: ffmpeg has none of its own
LIBXML2_VERSION=2.12.5   # DASH manifests (ffmpeg's dash demuxer is built on it)
MBEDTLS_VERSION=3.6.3

SRC="$WORK/src"
OUT="$WORK/out"           # prefix where every dependency is installed
mkdir -p "$SRC" "$OUT" "$WORK/dl"

fetch() { # fetch <file> <url...>: first url that works
    local file="$1"; shift
    [ -s "$WORK/dl/$file" ] && return 0
    for url in "$@"; do
        echo "[dl] $url"
        if curl -fsSL -m 600 -o "$WORK/dl/$file" "$url" && tar -tf "$WORK/dl/$file" >/dev/null 2>&1; then
            return 0
        fi
        rm -f "$WORK/dl/$file"
    done
    echo "Could not download $file"; exit 1
}

fetch ffmpeg.tar.gz "https://github.com/FFmpeg/FFmpeg/archive/refs/tags/n${FFMPEG_VERSION}.tar.gz"
fetch x264.tar.gz "https://github.com/mirror/x264/archive/refs/heads/${X264_VERSION}.tar.gz"
fetch libass.tar.xz "https://github.com/libass/libass/releases/download/${LIBASS_VERSION}/libass-${LIBASS_VERSION}.tar.xz"
fetch harfbuzz.tar.xz "https://github.com/harfbuzz/harfbuzz/releases/download/${HARFBUZZ_VERSION}/harfbuzz-${HARFBUZZ_VERSION}.tar.xz"
fetch fribidi.tar.xz "https://github.com/fribidi/fribidi/releases/download/v${FRIBIDI_VERSION}/fribidi-${FRIBIDI_VERSION}.tar.xz"
fetch freetype.tar.xz \
    "https://download.savannah.gnu.org/releases/freetype/freetype-${FREETYPE_VERSION}.tar.xz" \
    "https://deb.debian.org/debian/pool/main/f/freetype/freetype_${FREETYPE_VERSION}+dfsg.orig.tar.xz"
fetch dav1d.tar.gz "https://github.com/videolan/dav1d/archive/refs/tags/${DAV1D_VERSION}.tar.gz"
fetch libxml2.tar.xz "https://download.gnome.org/sources/libxml2/${LIBXML2_VERSION%.*}/libxml2-${LIBXML2_VERSION}.tar.xz"
fetch mbedtls.tar.gz "https://github.com/Mbed-TLS/mbedtls/archive/refs/tags/v${MBEDTLS_VERSION}.tar.gz"

cd "$SRC"
[ -d ffmpeg ] || { mkdir -p ffmpeg && tar -xzf "$WORK/dl/ffmpeg.tar.gz" -C ffmpeg --strip-components=1; }
[ -d x264 ] || { mkdir -p x264 && tar -xzf "$WORK/dl/x264.tar.gz" -C x264 --strip-components=1; }
[ -d libass ] || { mkdir -p libass && tar -xJf "$WORK/dl/libass.tar.xz" -C libass --strip-components=1; }
[ -d freetype ] || { mkdir -p freetype && tar -xJf "$WORK/dl/freetype.tar.xz" -C freetype --strip-components=1; }
[ -d harfbuzz ] || { mkdir -p harfbuzz && tar -xJf "$WORK/dl/harfbuzz.tar.xz" -C harfbuzz --strip-components=1; }
[ -d fribidi ] || { mkdir -p fribidi && tar -xJf "$WORK/dl/fribidi.tar.xz" -C fribidi --strip-components=1; }
[ -d dav1d ] || { mkdir -p dav1d && tar -xzf "$WORK/dl/dav1d.tar.gz" -C dav1d --strip-components=1; }
[ -d libxml2 ] || { mkdir -p libxml2 && tar -xJf "$WORK/dl/libxml2.tar.xz" -C libxml2 --strip-components=1; }
[ -d mbedtls ] || { mkdir -p mbedtls && tar -xzf "$WORK/dl/mbedtls.tar.gz" -C mbedtls --strip-components=1; }

# Everything position independent (it all ends up in one shared library) and with hidden visibility
CFLAGS="-O2 -fPIC -fvisibility=hidden"
export CC CXX AR RANLIB NM STRIP CFLAGS
export PKG_CONFIG_LIBDIR="$OUT/lib/pkgconfig"   # only the libraries built here, never the host's
export PKG_CONFIG_PATH="$OUT/lib/pkgconfig"

# fribidi, harfbuzz and dav1d are built with meson; pip brings it (with ninja) when the host has none
if ! command -v meson >/dev/null || ! command -v ninja >/dev/null; then
    [ -x "$WORK/py/bin/meson" ] || pip install --quiet --target "$WORK/py" meson ninja
    export PATH="$WORK/py/bin:$PATH"
    export PYTHONPATH="$WORK/py${PYTHONPATH:+:$PYTHONPATH}"
fi
command -v meson >/dev/null && command -v ninja >/dev/null || { echo "meson/ninja not found"; exit 1; }

# How meson has to build for the phone
cat > "$WORK/cross.ini" <<EOF
[binaries]
c = '$CC'
cpp = '$CXX'
ar = '$AR'
nm = '$NM'
ranlib = '$RANLIB'
strip = '$STRIP'
pkg-config = 'pkg-config'

[built-in options]
c_args = ['-O2', '-fPIC', '-fvisibility=hidden']
cpp_args = ['-O2', '-fPIC', '-fvisibility=hidden']
c_link_args = ['-L$OUT/lib']
cpp_link_args = ['-L$OUT/lib']

[host_machine]
system = 'android'
cpu_family = 'aarch64'
cpu = 'aarch64'
endian = 'little'
EOF

meson_build() { # meson_build <log name> <source dir> [options...]
    local name="$1" dir="$2"; shift 2
    [ -f "$SRC/$dir/build/build.ninja" ] ||
        meson setup "$SRC/$dir/build" "$SRC/$dir" --prefix="$OUT" --cross-file "$WORK/cross.ini" \
            --buildtype=release --default-library=static --wrap-mode=nodownload "$@" >"$WORK/log.$name" 2>&1
    ninja -C "$SRC/$dir/build" >>"$WORK/log.$name" 2>&1 &&
        meson install -C "$SRC/$dir/build" >>"$WORK/log.$name" 2>&1
}

echo "[mbedtls] TLS for https sources"
[ -f "$OUT/lib/libmbedtls.a" ] || (
    cd mbedtls
    make -j"$JOBS" no_test >"$WORK/log.mbedtls" 2>&1
    make install DESTDIR="$OUT/stage" >>"$WORK/log.mbedtls" 2>&1
    mv "$OUT"/stage/* "$OUT"/ && rm -rf "$OUT/stage"
)

echo "[freetype] glyph rendering for libass"
[ -f "$OUT/lib/libfreetype.a" ] || (
    cd freetype
    ./configure --host="$TRIPLE" --prefix="$OUT" --disable-shared \
        --without-zlib --without-bzip2 --without-png --without-harfbuzz --without-brotli >"$WORK/log.freetype" 2>&1
    make -j"$JOBS" >>"$WORK/log.freetype" 2>&1 && make install >>"$WORK/log.freetype" 2>&1
)

echo "[fribidi] right-to-left text for libass"
[ -f "$OUT/lib/libfribidi.a" ] || meson_build fribidi fribidi -Dbin=false -Ddocs=false -Dtests=false

echo "[harfbuzz] text shaping for libass, with fribidi alone (no freetype, glib or icu)"
# (fribidi is found through pkg-config; everything else stays out: freetype, glib, icu...)
[ -f "$OUT/lib/libharfbuzz.a" ] || meson_build harfbuzz harfbuzz \
    -Dfreetype=disabled -Dglib=disabled -Dgobject=disabled -Dcairo=disabled -Dchafa=disabled \
    -Dicu=disabled -Ddocs=disabled -Dtests=disabled -Dutilities=disabled -Dintrospection=disabled

echo "[libass] the subtitle renderer (without fontconfig: the app hands over the font files itself)"
[ -f "$OUT/lib/libass.a" ] || (
    cd libass
    ./configure --host="$TRIPLE" --prefix="$OUT" --disable-shared \
        --disable-fontconfig --disable-require-system-font-provider >"$WORK/log.libass" 2>&1
    make -j"$JOBS" >>"$WORK/log.libass" 2>&1 && make install >>"$WORK/log.libass" 2>&1
)

echo "[libxml2] DASH manifests for ffmpeg"
[ -f "$OUT/lib/libxml2.a" ] || (
    cd libxml2
    ./configure --host="$TRIPLE" --prefix="$OUT" --disable-shared \
        --without-python --without-zlib --without-lzma --without-iconv --without-http >"$WORK/log.libxml2" 2>&1
    make -j"$JOBS" >>"$WORK/log.libxml2" 2>&1 && make install >>"$WORK/log.libxml2" 2>&1
)

echo "[dav1d] AV1 video decoder"
[ -f "$OUT/lib/libdav1d.a" ] || meson_build dav1d dav1d -Denable_tools=false -Denable_tests=false -Denable_examples=false

echo "[x264] the H.264 encoder"
[ -f "$OUT/lib/libx264.a" ] || (
    cd x264
    ./configure --host="$TRIPLE" --prefix="$OUT" --enable-static --enable-pic --disable-cli \
        --disable-opencl --disable-lavf >"$WORK/log.x264" 2>&1
    make -j"$JOBS" >>"$WORK/log.x264" 2>&1 && make install >>"$WORK/log.x264" 2>&1
)

echo "[ffmpeg] (only the containers, codecs and filters an export needs: the complete build is twice the size)"
[ -f "$SRC/ffmpeg/libavformat/libavformat.a" ] || (
    cd ffmpeg
    ./configure --target-os=android --arch=aarch64 --cpu=armv8-a --enable-cross-compile \
        --cc="$CC" --cxx="$CXX" --ar="$AR" --nm="$NM" --ranlib="$RANLIB" --strip="$STRIP" \
        --pkg-config=pkg-config \
        --extra-cflags="-I$OUT/include" --extra-ldflags="-L$OUT/lib" \
        --extra-libs="-lmbedtls -lmbedx509 -lmbedcrypto" \
        --enable-gpl --enable-version3 \
        --enable-libx264 --enable-libass --enable-libfreetype --enable-libdav1d --enable-libxml2 \
        --enable-mbedtls \
        --enable-pic --enable-static --disable-shared \
        --disable-everything \
        --enable-demuxer=mov,matroska,mpegts,hls,dash,avi,flv,ogg,wav,mp3,aac,ac3,eac3,flac,concat,h264,hevc,ass,srt,webvtt \
        --enable-muxer=mp4,mov,matroska,null \
        --enable-decoder=h264,hevc,vp8,vp9,libdav1d,mpeg1video,mpeg2video,mpeg4,aac,aac_latm,mp3,mp3float,mp2,ac3,eac3,dca,flac,opus,vorbis,pcm_s16le,pcm_s24le,pcm_s32le,pcm_u8,pcm_f32le,pcm_alaw,pcm_mulaw,truehd,wmav2,wmapro,ass,ssa,srt,subrip,webvtt \
        --enable-encoder=libx264,aac \
        --enable-parser=h264,hevc,aac,aac_latm,ac3,mpeg4video,mpegaudio,dca,vp9,opus,flac,av1,mpegvideo \
        --enable-filter=subtitles,ass,scale,setpts,asetpts,aresample \
        --enable-bsf=aac_adtstoasc,extract_extradata,h264_mp4toannexb,hevc_mp4toannexb,vp9_superframe,av1_frame_split,null,dump_extradata,filter_units \
        --enable-protocol=file,http,https,tls,tcp,crypto,httpproxy,pipe,fd \
        --disable-autodetect --disable-debug --disable-doc --disable-ffplay \
        --disable-postproc --disable-avdevice --disable-vulkan --disable-mediacodec \
        >"$WORK/log.ffmpeg" 2>&1
    make -j"$JOBS" ffmpeg >>"$WORK/log.ffmpeg" 2>&1
)

echo "[link] libffmpeg_export.so"
mkdir -p "$WORK/result"
# --wrap=exit: fftools ends its errors with exit(), which would kill the app (see the JNI wrapper)
# The C++ driver links the static C++ runtime harfbuzz needs; --exclude-libs keeps it private
$CXX -shared -O2 -fPIC -fvisibility=hidden -static-libstdc++ \
    -I"$SRC/ffmpeg" \
    "$REPO/app/src/main/cpp/ffmpeg_export/ffmpeg_export_jni.cpp" \
    "$SRC"/ffmpeg/fftools/*.o \
    -Wl,--start-group \
    "$SRC"/ffmpeg/libavformat/libavformat.a \
    "$SRC"/ffmpeg/libavcodec/libavcodec.a \
    "$SRC"/ffmpeg/libavfilter/libavfilter.a \
    "$SRC"/ffmpeg/libswscale/libswscale.a \
    "$SRC"/ffmpeg/libswresample/libswresample.a \
    "$SRC"/ffmpeg/libavutil/libavutil.a \
    "$OUT"/lib/libx264.a "$OUT"/lib/libass.a "$OUT"/lib/libfreetype.a \
    "$OUT"/lib/libharfbuzz.a "$OUT"/lib/libfribidi.a "$OUT"/lib/libdav1d.a "$OUT"/lib/libxml2.a \
    "$OUT"/lib/libmbedtls.a "$OUT"/lib/libmbedx509.a "$OUT"/lib/libmbedcrypto.a \
    -Wl,--end-group \
    -llog -lm \
    -Wl,--version-script="$REPO/app/src/main/cpp/ffmpeg_export/export.map" \
    -Wl,-Bsymbolic -Wl,--wrap=exit -Wl,--exclude-libs,ALL \
    -o "$WORK/result/libffmpeg_export.so"
$STRIP --strip-unneeded "$WORK/result/libffmpeg_export.so"
mkdir -p "$REPO/app/src/main/jniLibs/arm64-v8a"
cp "$WORK/result/libffmpeg_export.so" "$REPO/app/src/main/jniLibs/arm64-v8a/"
echo "done: app/src/main/jniLibs/arm64-v8a/libffmpeg_export.so ($(du -h "$WORK/result/libffmpeg_export.so" | cut -f1))"
