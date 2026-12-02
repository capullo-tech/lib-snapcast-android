#!/usr/bin/env bash
# Verifies that the release AAR packages libsnapcast_jni.so across all 4 ABIs with:
#   - 16 KB PT_LOAD alignment (0x4000) on 64-bit ABIs (arm64-v8a, x86_64)
#   - strictly JNI-only exported dynamic symbols (JNI_OnLoad + Java_tech_capullo_lib_1snapcast_1android_*)
#   - NEEDED limited to standard Android system libraries
# Usage: verify-release-aar.sh <path/to/lib-snapcast-android-release.aar>
set -euo pipefail

aar=${1:?Usage: verify-release-aar.sh <aar>}
sdk_root=${ANDROID_HOME:-${ANDROID_SDK_ROOT:?ANDROID_HOME or ANDROID_SDK_ROOT must be set}}
llvm_bin="$sdk_root/ndk/25.1.8937393/toolchains/llvm/prebuilt/linux-x86_64/bin"
readelf="$llvm_bin/llvm-readelf"
nm="$llvm_bin/llvm-nm"

[[ -x "$readelf" ]] || { echo "Missing $readelf"; exit 1; }
[[ -x "$nm" ]] || { echo "Missing $nm"; exit 1; }

tmp_dir=$(mktemp -d)
trap 'rm -rf "$tmp_dir"' EXIT

echo "=== Checking AAR JNI entries ==="
so_entries=$(unzip -Z1 "$aar" | grep -E '^jni/.*\.so$' | sort)
echo "$so_entries"

expected_entries=$(printf '%s\n' \
  'jni/arm64-v8a/libsnapcast_jni.so' \
  'jni/armeabi-v7a/libsnapcast_jni.so' \
  'jni/x86/libsnapcast_jni.so' \
  'jni/x86_64/libsnapcast_jni.so')

if [[ "$so_entries" != "$expected_entries" ]]; then
  echo "::error::Unexpected .so entries in AAR!"
  echo "Expected:"
  echo "$expected_entries"
  exit 1
fi

unzip -q "$aar" 'jni/*/*.so' -d "$tmp_dir"

allowed_needed='^(libOpenSLES\.so|liblog\.so|libm\.so|libdl\.so|libc\.so|libaaudio\.so)$'
allowed_export='^(JNI_OnLoad|Java_tech_capullo_lib_1snapcast_1android_.*)$'

for abi in armeabi-v7a arm64-v8a x86 x86_64; do
  so="$tmp_dir/jni/$abi/libsnapcast_jni.so"
  size=$(stat -c %s "$so")
  echo ""
  echo "=== Verifying $abi ($size bytes) ==="

  # 1. Check 16 KB PT_LOAD alignment on 64-bit ABIs
  if [[ "$abi" == "arm64-v8a" || "$abi" == "x86_64" ]]; then
    load_aligns=$("$readelf" -l "$so" | awk '$1=="LOAD"{print $NF}')
    echo "PT_LOAD alignments: $(echo "$load_aligns" | tr '\n' ' ')"
    for align in $load_aligns; do
      if [[ "$align" != "0x4000" && "$align" != "0x10000" ]]; then
        echo "::error::$abi PT_LOAD segment not 16 KB aligned: $align"
        exit 1
      fi
    done
  fi

  # 2. Check NEEDED libraries
  needed=$("$readelf" -d "$so" | awk '/\(NEEDED\)/{gsub(/[\[\]]/, "", $NF); print $NF}')
  echo "NEEDED: $(echo "$needed" | tr '\n' ' ')"
  for lib in $needed; do
    if [[ ! "$lib" =~ $allowed_needed ]]; then
      echo "::error::$abi has disallowed NEEDED dependency: $lib"
      exit 1
    fi
  done

  # 3. Check exported defined dynamic symbols
  exports=$("$nm" --defined-only -D "$so" | awk '{print $NF}')
  export_count=$(echo "$exports" | wc -l)
  echo "Exported dynamic symbols: $export_count"
  if [[ "$export_count" -lt 10 ]]; then
    echo "::error::$abi exported too few symbols ($export_count)"
    exit 1
  fi
  for sym in $exports; do
    if [[ ! "$sym" =~ $allowed_export ]]; then
      echo "::error::$abi exported unexpected symbol: $sym"
      exit 1
    fi
  done
done

echo ""
echo "All 4 ABIs verified cleanly."
