#!/usr/bin/env bash
# Run with a clean checkout of shiyinghan/UVCAndroid and an Android NDK.
set -euo pipefail
vendor=$(cd "$(dirname "$0")" && pwd)
upstream=$(cd "${1:?pass the upstream checkout}" && pwd)
: "${ANDROID_NDK_HOME:?set the Android NDK path}"
test "$(git -C "$upstream" rev-parse HEAD)" = 6018c7f20238832929cf61427427bb7828056260
out=$(mktemp -d)
trap 'rm -rf "$out"' EXIT
src=$out/UVCAndroid-1.0.13-gc313.1
mkdir "$src"
git -C "$upstream" archive HEAD | tar -x -C "$src"
(cd "$src" && patch -p1 < "$vendor/libusb-descriptor.patch")
jni="$src/libuvccamera/src/main/jni/libusb/android/jni"
"$ANDROID_NDK_HOME/ndk-build" -j2 NDK_PROJECT_PATH="$out" APP_BUILD_SCRIPT="$jni/Android.mk" NDK_APPLICATION_MK="$jni/Application.mk" APP_PLATFORM=android-21 'APP_ABI=arm64-v8a x86_64'
base=https://repo.maven.apache.org/maven2/com/herohan/UVCAndroid/1.0.13/UVCAndroid-1.0.13.aar
curl -fsSL "$base" -o "$out/original.aar"
python3 - "$out" "$vendor" <<'PY'
import pathlib, sys, zipfile
out, vendor = map(pathlib.Path, sys.argv[1:])
abis = {'arm64-v8a', 'x86_64'}
updated = set()
with zipfile.ZipFile(out/'original.aar') as source, zipfile.ZipFile(vendor/'UVCAndroid-gc313.aar','w') as target:
    for entry in source.infolist():
        path = pathlib.PurePosixPath(entry.filename)
        if len(path.parts) >= 2 and path.parts[0] == 'jni' and path.parts[1] not in abis:
            continue
        data = source.read(entry)
        if path.name == 'libusb1.0.so':
            abi = path.parts[1]
            data = (out/'libs'/abi/path.name).read_bytes()
            updated.add(abi)
        target.writestr(entry, data)
assert updated == abis
PY
tar -czf "$vendor/UVCAndroid-1.0.13-gc313.1-source.tar.gz" -C "$out" UVCAndroid-1.0.13-gc313.1
