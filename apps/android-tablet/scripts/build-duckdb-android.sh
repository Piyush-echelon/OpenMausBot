#!/usr/bin/env bash
# Optional helper: cross-compile DuckDB as libduckdb.so for Android arm64-v8a
# following https://duckdb.org/docs/2.0/dev/building/android
#
# Requirements:
#   - ANDROID_NDK pointing at Android NDK r27+ (e.g. /opt/android-sdk/ndk/28.0.12433566)
#   - cmake and ninja on PATH
#   - DuckDB source checkout passed via DUCKDB_SRC
set -euo pipefail

: "${ANDROID_NDK:?Set ANDROID_NDK to your Android NDK path}"
: "${DUCKDB_SRC:?Set DUCKDB_SRC to a DuckDB source checkout}"

ANDROID_ABI="${ANDROID_ABI:-arm64-v8a}"
ANDROID_PLATFORM="${ANDROID_PLATFORM:-26}"
DUCKDB_EXTENSIONS="${DUCKDB_EXTENSIONS:-json;parquet}"
PLATFORM_NAME="android_${ANDROID_ABI}"
BUILD_DIR="${BUILD_DIR:-${DUCKDB_SRC}/build/${PLATFORM_NAME}}"

cmake -S "$DUCKDB_SRC" -B "$BUILD_DIR" \
  -G Ninja \
  -DCMAKE_BUILD_TYPE=Release \
  -DCMAKE_TOOLCHAIN_FILE="${ANDROID_NDK}/build/cmake/android.toolchain.cmake" \
  -DANDROID_ABI="$ANDROID_ABI" \
  -DANDROID_PLATFORM="$ANDROID_PLATFORM" \
  -DDUCKDB_EXPLICIT_PLATFORM="$PLATFORM_NAME" \
  -DEXTENSION_STATIC_BUILD=1 \
  -DBUILD_EXTENSIONS="$DUCKDB_EXTENSIONS" \
  -DDUCKDB_EXTRA_LINK_FLAGS="-llog" \
  -DENABLE_EXTENSION_AUTOLOADING=1 \
  -DENABLE_EXTENSION_AUTOINSTALL=1 \
  -DLOCAL_EXTENSION_REPO="" \
  -DOVERRIDE_GIT_DESCRIBE="" \
  -DBUILD_UNITTESTS=0 \
  -DBUILD_SHELL=0

cmake --build "$BUILD_DIR" --target duckdb_shared
echo "Built: ${BUILD_DIR}/src/libduckdb.so"
