#!/usr/bin/env bash
# Builds app/libs/media3-decoder-ffmpeg-lgpl.aar: the Media3 FFmpeg decoder with
#   - audio: AC-3, E-AC-3, DTS, TrueHD, MP2, MP3, AAC, FLAC, Opus, Vorbis…
#   - video: MPEG-2 and MPEG-1 (software), for satellite channels the device can't decode itself.
# FFmpeg is built WITHOUT --enable-gpl / --enable-nonfree (LGPL only). libyuv is BSD.
# The video decoder comes from androidx/media pull request #1591 (Apache-2.0), see media3-ffmpeg-video.patch.
#
# Needs: JDK 17, Android SDK (ANDROID_HOME) with NDK $NDK_VER and CMake, git, make.
set -euo pipefail

MEDIA3_VER="${MEDIA3_VER:-1.11.1}"
FFMPEG_BRANCH="${FFMPEG_BRANCH:-release/6.0}"
NDK_VER="${NDK_VER:-26.1.10909125}"
MIN_API="${MIN_API:-23}"
DECODERS=(flac alac pcm_mulaw pcm_alaw mp3 mp2 aac ac3 eac3 dca mlp truehd opus vorbis mpeg2video mpeg1video)

ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
WORK="${WORK:-$ROOT/build/ffmpeg}"
NDK="${ANDROID_HOME:?ANDROID_HOME is not set}/ndk/$NDK_VER"
[[ -d "$NDK" ]] || { echo "NDK $NDK_VER missing ($NDK)"; exit 1; }
HOST=linux-x86_64

mkdir -p "$WORK"
[[ -d "$WORK/media" ]] || git clone --depth 1 --branch "$MEDIA3_VER" https://github.com/androidx/media.git "$WORK/media"
[[ -d "$WORK/ffmpeg" ]] || git clone --depth 1 --branch "$FFMPEG_BRANCH" https://git.ffmpeg.org/ffmpeg.git "$WORK/ffmpeg"
[[ -d "$WORK/libyuv" ]] || git clone --depth 1 https://chromium.googlesource.com/libyuv/libyuv "$WORK/libyuv"

# Video decoder (androidx/media PR #1591) on top of Media3 $MEDIA3_VER.
(cd "$WORK/media" && git apply --whitespace=nowarn "$ROOT/tools/ffmpeg/media3-ffmpeg-video.patch")
# The patch targets a newer Media3: MimeTypes.VIDEO_PRORES doesn't exist in $MEDIA3_VER (and isn't needed here).
sed -i '/case MimeTypes.VIDEO_PRORES:/,+1d' "$WORK/media/libraries/decoder_ffmpeg/src/main/java/androidx/media3/decoder/ffmpeg/FfmpegLibrary.java"
# libyuv is a shared library built against libc++_shared: build the JNI library the same way so the
# AAR also carries libc++_shared.so.
cat >> "$WORK/media/libraries/decoder_ffmpeg/build.gradle.kts" <<'GRADLE'

android.defaultConfig.externalNativeBuild.cmake.arguments += listOf("-DANDROID_STL=c++_shared")
GRADLE

MOD="$WORK/media/libraries/decoder_ffmpeg/src/main"
if grep -nE -- '--enable-(gpl|nonfree)' "$MOD/jni/build_ffmpeg.sh"; then
  echo "build_ffmpeg.sh enables GPL/nonfree: stopping (LGPL only)"; exit 1
fi
ln -sfn "$WORK/ffmpeg" "$MOD/jni/ffmpeg"
ln -sfn "$WORK/libyuv" "$MOD/jni/libyuv"

(cd "$MOD/jni" && ./build_ffmpeg.sh "$MOD" "$NDK" "$HOST" "$MIN_API" "${DECODERS[@]}")
for cfg in "$WORK"/ffmpeg/config.h "$MOD"/jni/ffmpeg/android-libs/*/config.h; do
  [[ -f "$cfg" ]] || continue
  if grep -q '#define CONFIG_GPL 1' "$cfg"; then echo "FFmpeg was configured as GPL ($cfg): stopping"; exit 1; fi
done
(cd "$MOD/jni" && bash ./build_yuv.sh "$MOD" "$NDK" "$MIN_API")

(cd "$WORK/media" && ./gradlew --no-daemon :lib-decoder-ffmpeg:assembleRelease)
AAR="$(find "$WORK/media" -path '*outputs/aar/*' -name '*ffmpeg*release*.aar' | head -1)"
[[ -n "$AAR" ]] || { echo "AAR not found after the build"; exit 1; }
echo "AAR contents:"; unzip -l "$AAR" | grep -E "jni/|classes.jar"
for abi in armeabi-v7a arm64-v8a; do
  unzip -l "$AAR" | grep -q "jni/$abi/libffmpegJNI.so" || { echo "libffmpegJNI.so missing for $abi"; exit 1; }
done

mkdir -p "$ROOT/app/libs"
cp "$AAR" "$ROOT/app/libs/media3-decoder-ffmpeg-lgpl.aar"
{
  echo "Media3 $MEDIA3_VER + androidx/media PR #1591 (FFmpeg video decoder)"
  echo "FFmpeg $FFMPEG_BRANCH @ $(cd "$WORK/ffmpeg" && git rev-parse HEAD) (LGPL, no GPL/nonfree)"
  echo "libyuv @ $(cd "$WORK/libyuv" && git rev-parse HEAD) (BSD)"
  echo "Decoders: ${DECODERS[*]}"
} > "$ROOT/app/libs/media3-decoder-ffmpeg-lgpl.ffmpeg-commit.txt"
cat "$ROOT/app/libs/media3-decoder-ffmpeg-lgpl.ffmpeg-commit.txt"
