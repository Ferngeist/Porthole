#!/usr/bin/env bash
# Inspects a Porthole release APK against docs/release.md.
# Usage: scripts/inspect-release.sh [--unsigned] <apk>
set -euo pipefail

unsigned=false
if [ "${1:-}" = "--unsigned" ]; then
    unsigned=true
    shift
fi
apk=${1:?usage: $0 [--unsigned] <apk>}
[ -f "$apk" ] || {
    echo "missing APK: $apk" >&2
    exit 1
}

root=$(cd "$(dirname "$0")/.." && pwd)
sdk=${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}
if [ -z "$sdk" ] && [ -f "$root/local.properties" ]; then
    sdk=$(sed -n 's/^sdk\.dir=//p' "$root/local.properties")
fi
build_tools=${BUILD_TOOLS:-}
if [ -z "$build_tools" ]; then
    build_tools=$(find "$sdk/build-tools" -maxdepth 1 -mindepth 1 -type d 2>/dev/null |
        sort -V | tail -n 1)
fi
for tool in aapt2 zipalign apksigner; do
    [ -x "$build_tools/$tool" ] || {
        echo "missing $tool in build tools: ${build_tools:-unset}" >&2
        exit 1
    }
done

failed=0
pass() { echo "ok: $*"; }
fail() {
    echo "FAIL: $*" >&2
    failed=1
}

# Expectations come from the build file the APK was built from.
gradle_app="$root/app/build.gradle.kts"
want_version_name=$(awk -F'"' '/^[[:space:]]*versionName = / { print $2; exit }' "$gradle_app")
want_version_code=$(awk '/^[[:space:]]*versionCode = / { print $3; exit }' "$gradle_app")
want_min_sdk=$(awk '/^[[:space:]]*minSdk = / { print $3; exit }' "$gradle_app")
want_target_sdk=$(awk '/^[[:space:]]*targetSdk = / { print $3; exit }' "$gradle_app")
for value in "$want_version_name" "$want_version_code" "$want_min_sdk" "$want_target_sdk"; do
    [ -n "$value" ] || {
        echo "cannot read version/SDK from $gradle_app" >&2
        exit 1
    }
done

badging=$("$build_tools/aapt2" dump badging "$apk")
package_line=${badging%%$'\n'*}
echo "$package_line"
if [[ $badging =~ minSdkVersion:\'([0-9]+)\' ]]; then
    got_min_sdk=${BASH_REMATCH[1]}
    echo "minSdkVersion:'$got_min_sdk'"
else
    got_min_sdk=
    fail "minSdkVersion missing from manifest"
fi
if [[ $badging =~ targetSdkVersion:\'([0-9]+)\' ]]; then
    got_target_sdk=${BASH_REMATCH[1]}
    echo "targetSdkVersion:'$got_target_sdk'"
else
    got_target_sdk=
    fail "targetSdkVersion missing from manifest"
fi
if [[ $badging =~ native-code:\ \'([^\']+)\' ]]; then
    got_native=${BASH_REMATCH[1]}
    echo "native-code: '$got_native'"
else
    got_native=
    fail "native-code missing from manifest"
fi

if [[ $package_line =~ ^package:\ name=\'([^\']+)\'\ versionCode=\'([^\']+)\'\ versionName=\'([^\']+)\' ]]; then
    got_package=${BASH_REMATCH[1]}
    got_version_code=${BASH_REMATCH[2]}
    got_version_name=${BASH_REMATCH[3]}
else
    got_package=
    got_version_code=
    got_version_name=
    fail "cannot parse package/version from badging"
fi
[ "$got_package" = "com.tamimarafat.porthole" ] ||
    fail "package is '$got_package', expected com.tamimarafat.porthole"
[ "$got_version_name" = "$want_version_name" ] ||
    fail "versionName '$got_version_name' != build file '$want_version_name'"
[ "$got_version_code" = "$want_version_code" ] ||
    fail "versionCode '$got_version_code' != build file '$want_version_code'"
[ "$got_min_sdk" = "$want_min_sdk" ] ||
    fail "minSdk '$got_min_sdk' != build file '$want_min_sdk'"
[ "$got_target_sdk" = "$want_target_sdk" ] ||
    fail "targetSdk '$got_target_sdk' != build file '$want_target_sdk'"
[ "$got_native" = "arm64-v8a" ] ||
    fail "native-code '$got_native' != arm64-v8a"
if [ "$failed" -eq 0 ]; then
    pass "manifest: $got_package $got_version_name ($got_version_code), minSdk $got_min_sdk, targetSdk $got_target_sdk, arm64-v8a"
fi

entries=$(unzip -Z1 "$apk")
libs=$(grep '^lib/' <<<"$entries" || true)
if [ -z "$libs" ]; then
    fail "no native libraries packaged"
elif grep -v '^lib/arm64-v8a/' <<<"$libs" >/dev/null; then
    fail "non-arm64-v8a native library packaged"
elif [ "$(grep -cx 'lib/arm64-v8a/libappine.so' <<<"$libs")" -eq 0 ]; then
    fail "libappine.so missing"
else
    pass "native libs (arm64-v8a only): $(tr '\n' ' ' <<<"$libs")"
fi

fetch="$root/vendor/appine/scripts/fetch-rootfs"
want_version=$(sed -n 's/^version=//p' "$fetch")
want_digest=$(sed -n 's/^sha256=//p' "$fetch")
if [ "$(grep -cx 'assets/rootfs.tgz' <<<"$entries")" -eq 0 ]; then
    fail "assets/rootfs.tgz missing"
else
    got_digest=$(unzip -p "$apk" assets/rootfs.tgz | sha256sum | cut -d' ' -f1)
    if [ "$got_digest" = "$want_digest" ]; then
        pass "Alpine seed $want_version sha256 $got_digest"
    else
        fail "Alpine seed sha256 $got_digest != pinned $want_digest"
    fi
fi

for notice in appine.html porthole-license.txt; do
    if [ "$(grep -cx "assets/notices/$notice" <<<"$entries")" -eq 0 ]; then
        fail "assets/notices/$notice missing"
    fi
done
if [ "$(grep -cx 'assets/notices/porthole-license.txt' <<<"$entries")" -gt 0 ]; then
    license=$(unzip -p "$apk" assets/notices/porthole-license.txt)
    if [[ $license == *"GNU AFFERO GENERAL PUBLIC LICENSE"* ]]; then
        pass "notices: $(grep -c '^assets/notices/' <<<"$entries") files, AGPL-3.0 present"
    else
        fail "AGPL-3.0 text missing from packaged notices"
    fi
fi

if "$build_tools/zipalign" -c -P 16 4 "$apk" >/dev/null; then
    pass "zipalign 4-byte, 16 KB page aligned"
else
    fail "zipalign check failed"
fi

if "$build_tools/apksigner" verify --print-certs "$apk"; then
    pass "apksigner verified"
elif $unsigned; then
    echo "unsigned: apksigner verification skipped (--unsigned)"
else
    fail "apksigner verification failed"
fi

sha256sum "$apk"

exit "$failed"
