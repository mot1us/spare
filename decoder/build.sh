#!/usr/bin/env bash
# Rebuild FFmpeg and the AndroidX Media3 JNI bridge without the player project.
set -euo pipefail
root="$(cd "$(dirname "$0")" && pwd)"
cd "$root"
src="$root/jni/ffmpeg"
FFMPEG_TAG=n6.0.1
NDK_VERSION=27.2.12479018
API=26
DECODERS=(dca truehd mlp)
ABIS=(armeabi-v7a arm64-v8a x86_64)
if [[ ! -d "$src" ]]; then
  printf '%s  %s\n' '3e68cb0e4cb4f7da77201bfc28e48e9c0c4beb1ff4f693d9bddf685cb2219b3c' 'ffmpeg-n6.0.1.tar.gz' | shasum -a 256 -c -
  tar -xzf ffmpeg-n6.0.1.tar.gz -C jni
fi
: "${ANDROID_HOME:?Set ANDROID_HOME to the Android SDK directory}"
cmake_dir="$ANDROID_HOME/cmake/3.22.1/bin"
ndk="${ANDROID_NDK_HOME:-${ANDROID_HOME:?Set ANDROID_HOME or ANDROID_NDK_HOME}/ndk/$NDK_VERSION}"
case "$(uname -s)" in Darwin) host=darwin-x86_64 ;; Linux) host=linux-x86_64 ;; *) echo "Unsupported build host" >&2; exit 1 ;; esac
tools="$ndk/toolchains/llvm/prebuilt/$host/bin"
[[ -d "$tools" ]] || { echo "Android NDK $NDK_VERSION not found at $ndk" >&2; exit 1; }


jobs="${JOBS:-4}"
common=(--target-os=android --enable-static --disable-shared --disable-doc --disable-programs --disable-everything
  --disable-avdevice --disable-avformat --disable-swscale --disable-postproc --disable-avfilter --disable-symver
  --enable-swresample --extra-ldexeflags=-pie --disable-v4l2-m2m --disable-vulkan --disable-network --disable-autodetect
  --enable-small --disable-debug)
for decoder in "${DECODERS[@]}"; do common+=("--enable-decoder=$decoder"); done

# One section per function and variable, so the linker can drop what the decoder never calls (see CMakeLists.txt).
sections="-ffunction-sections -fdata-sections"
cd "$src"

for abi in "${ABIS[@]}"; do
  case "$abi" in
    armeabi-v7a) arch=(--arch=arm --cpu=armv7-a --cross-prefix="$tools/armv7a-linux-androideabi$API-" --extra-cflags="-march=armv7-a -mfloat-abi=softfp $sections") ;;
    arm64-v8a) arch=(--arch=aarch64 --cpu=armv8-a --cross-prefix="$tools/aarch64-linux-android$API-" --extra-cflags="$sections") ;;
    x86_64) arch=(--arch=x86_64 --cpu=x86-64 --cross-prefix="$tools/x86_64-linux-android$API-" --disable-asm --extra-cflags="$sections") ;;
  esac
  echo "Building FFmpeg $FFMPEG_TAG for $abi"
  ./configure --libdir="android-libs/$abi" --nm="$tools/llvm-nm" --ar="$tools/llvm-ar" --ranlib="$tools/llvm-ranlib" \
    --strip="$tools/llvm-strip" "${arch[@]}" "${common[@]}" > /dev/null
  make -j"$jobs" > /dev/null
  make install-libs > /dev/null
  make clean > /dev/null
done

for abi in "${ABIS[@]}"; do
  out="$root/build/$abi"
  "$cmake_dir/cmake" -S "$root/jni" -B "$out" -G Ninja -DCMAKE_BUILD_TYPE=Release \
    -DCMAKE_MAKE_PROGRAM="$cmake_dir/ninja" -DCMAKE_TOOLCHAIN_FILE="$ndk/build/cmake/android.toolchain.cmake" \
    -DANDROID_ABI="$abi" -DANDROID_PLATFORM="android-$API" -DANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON
  "$cmake_dir/cmake" --build "$out" --target ffmpegJNI
  "$tools/llvm-strip" --strip-unneeded "$out/libffmpegJNI.so"
done
