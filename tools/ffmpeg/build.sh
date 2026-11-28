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
# Size: link FFmpeg and libyuv STATICALLY into the single libffmpegJNI.so (only the code actually used is kept,
# and no separate libc++_shared.so / libyuv.so / libav*.so files are needed).
python3 - "$WORK/media/libraries/decoder_ffmpeg/src/main/jni" <<'PY'
import sys, re, pathlib
jni = pathlib.Path(sys.argv[1])
b = jni / "build_ffmpeg.sh"; s = b.read_text()
s = s.replace("--disable-static\n    --enable-shared", "--enable-static\n    --disable-shared")
s = s.replace("--enable-avformat", "--disable-avformat")   # the decoder doesn't use libavformat
s = s.replace("--disable-everything", "--disable-everything\n    --enable-pic")
assert "--enable-static" in s and "--disable-shared" in s, "build_ffmpeg.sh: static switch not applied"
b.write_text(s)
c = jni / "CMakeLists.txt"; s = c.read_text()
s = s.replace("set(ffmpeg_lib_filename lib${ffmpeg_lib}.so)", "set(ffmpeg_lib_filename lib${ffmpeg_lib}.a)")
# libyuv: link every static archive the libyuv build produced
s = re.sub(r"foreach\(yuv_lib yuv\).*?endforeach\(\)",
           'file(GLOB yuv_static_libs "${yuv_binaries}/*.a")', s, flags=re.S)
s = s.replace("SHARED\n            IMPORTED", "STATIC\n            IMPORTED")
# static link order: users first, avutil last; group the archives so cross references resolve
s = s.replace("PRIVATE swresample\n                      PRIVATE avcodec\n                      PRIVATE avutil\n                      PRIVATE swscale\n                      PRIVATE yuv",
              "PRIVATE -Wl,--start-group\n                      PRIVATE swresample\n                      PRIVATE avcodec\n                      PRIVATE swscale\n                      PRIVATE ${yuv_static_libs}\n                      PRIVATE avutil\n                      PRIVATE -Wl,--end-group\n                      PRIVATE m")
assert "${yuv_static_libs}" in s and "lib${ffmpeg_lib}.a" in s and "--start-group" in s, "CMakeLists.txt: static edits not applied"
s += "\n# Drop unused code and symbols from the final library.\ntarget_link_options(ffmpegJNI PRIVATE \"-Wl,--gc-sections\" \"-Wl,--exclude-libs,ALL\")\n"
c.write_text(s)
print("static build configured")
PY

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
# libyuv as static archives (position independent, static C++ runtime).
for abi in armeabi-v7a arm64-v8a x86 x86_64; do
  bdir="$WORK/libyuv-build/$abi"; rm -rf "$bdir"; mkdir -p "$bdir"
  cmake -S "$WORK/libyuv" -B "$bdir" -G "Unix Makefiles" \
    -DCMAKE_TOOLCHAIN_FILE="$NDK/build/cmake/android.toolchain.cmake" \
    -DANDROID_ABI=$abi -DANDROID_PLATFORM=$MIN_API -DANDROID_STL=c++_static \
    -DCMAKE_BUILD_TYPE=Release -DBUILD_SHARED_LIBS=OFF -DCMAKE_POSITION_INDEPENDENT_CODE=ON \
    -DCMAKE_C_FLAGS="-ffunction-sections -fdata-sections" -DCMAKE_CXX_FLAGS="-ffunction-sections -fdata-sections" >/dev/null
  cmake --build "$bdir" --target yuv -j"$(nproc)" >/dev/null
  mkdir -p "$MOD/jni/libyuv/android-libs/$abi"
  rm -f "$MOD/jni/libyuv/android-libs/$abi"/*.a
  find "$bdir" -name '*.a' -exec cp {} "$MOD/jni/libyuv/android-libs/$abi/" \;
  echo "libyuv $abi: $(ls "$MOD/jni/libyuv/android-libs/$abi")"
done

(cd "$WORK/media" && ./gradlew --no-daemon :lib-decoder-ffmpeg:assembleRelease)
AAR="$(find "$WORK/media" -path '*outputs/aar/*' -name '*ffmpeg*release*.aar' | head -1)"
[[ -n "$AAR" ]] || { echo "AAR not found after the build"; exit 1; }
echo "AAR contents:"; unzip -l "$AAR" | grep -E "jni/|classes.jar"
for abi in armeabi-v7a arm64-v8a; do
  unzip -l "$AAR" | grep -q "jni/$abi/libffmpegJNI.so" || { echo "libffmpegJNI.so missing for $abi"; exit 1; }
done
if unzip -l "$AAR" | grep -qE "jni/.*/lib(c\+\+_shared|yuv|avcodec|avutil)\.so"; then
  echo "Expected a single static libffmpegJNI.so per ABI"; exit 1
fi

mkdir -p "$ROOT/app/libs"
cp "$AAR" "$ROOT/app/libs/media3-decoder-ffmpeg-lgpl.aar"
{
  echo "Media3 $MEDIA3_VER + androidx/media PR #1591 (FFmpeg video decoder)"
  echo "FFmpeg $FFMPEG_BRANCH @ $(cd "$WORK/ffmpeg" && git rev-parse HEAD) (LGPL, no GPL/nonfree)"
  echo "libyuv @ $(cd "$WORK/libyuv" && git rev-parse HEAD) (BSD)"
  echo "Decoders: ${DECODERS[*]}"
} > "$ROOT/app/libs/media3-decoder-ffmpeg-lgpl.ffmpeg-commit.txt"
cat "$ROOT/app/libs/media3-decoder-ffmpeg-lgpl.ffmpeg-commit.txt"
