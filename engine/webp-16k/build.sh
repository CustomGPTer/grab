#!/bin/sh
# Rebuilds the five WebP libraries for 16 KB memory pages. Needs git, cmake, ninja and Android NDK r28 ($ANDROID_NDK).
set -e
cd "$(dirname "$0")"
work=$(mktemp -d)
git clone --depth 1 -b v1.6.0 https://github.com/webmproject/libwebp "$work/src"
cmake -S "$work/src" -B "$work/build" -G Ninja \
  -DCMAKE_TOOLCHAIN_FILE="$ANDROID_NDK/build/cmake/android.toolchain.cmake" -DANDROID_ABI=arm64-v8a -DANDROID_PLATFORM=android-24 \
  -DBUILD_SHARED_LIBS=ON -DCMAKE_BUILD_TYPE=Release -DWEBP_BUILD_LIBWEBPMUX=ON \
  -DWEBP_BUILD_ANIM_UTILS=OFF -DWEBP_BUILD_CWEBP=OFF -DWEBP_BUILD_DWEBP=OFF -DWEBP_BUILD_GIF2WEBP=OFF -DWEBP_BUILD_IMG2WEBP=OFF \
  -DWEBP_BUILD_VWEBP=OFF -DWEBP_BUILD_WEBPINFO=OFF -DWEBP_BUILD_WEBPMUX=OFF -DWEBP_BUILD_EXTRAS=OFF \
  -DCMAKE_SHARED_LINKER_FLAGS="-Wl,-z,max-page-size=16384 -Wl,-z,common-page-size=16384"
cmake --build "$work/build"
for lib in webp webpdecoder webpdemux webpmux sharpyuv; do
  find "$work/build" -name "lib$lib.so" -exec cp {} arm64-v8a/ \;
  "$ANDROID_NDK"/toolchains/llvm/prebuilt/*/bin/llvm-strip --strip-unneeded "arm64-v8a/lib$lib.so"
done
