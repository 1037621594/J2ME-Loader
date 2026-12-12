#!/usr/bin/env bash
#
# Downloads the optional dependencies of the "frame generation" feature:
#
#   * prebuilt ncnn static libraries -> app/src/main/cpp/ncnn/<abi>/
#   * RIFE v4.6 model                -> app/src/main/assets/rife/
#
# Both are optional: when they are missing, app/src/main/cpp/Android.mk skips
# the j2merife module and the emulator simply runs without frame generation.

set -euo pipefail

NCNN_DEST="app/src/main/cpp/ncnn"
RIFE_DEST="app/src/main/assets/rife"
WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT

AUTH=()
if [ -n "${GH_TOKEN:-}" ]; then
	AUTH=(-H "Authorization: Bearer ${GH_TOKEN}")
fi

# asset_url <owner/repo> <asset name suffix>
asset_url() {
	local repo="$1" suffix="$2"
	curl -fsSL "${AUTH[@]}" "https://api.github.com/repos/${repo}/releases/latest" |
		python3 -c '
import json
import sys

suffix = sys.argv[1]
data = json.load(sys.stdin)
assets = data.get("assets", [])
match = [a["browser_download_url"] for a in assets if a["name"].endswith(suffix)]
if not match:
    sys.stderr.write("no asset ending with %r, available: %s\n" % (suffix, [a["name"] for a in assets]))
    sys.exit(1)
print(match[0])
' "$suffix"
}

echo "== ncnn =="
url="$(asset_url Tencent/ncnn '-android.zip')"
NCNN_ASSET="$url"
echo "downloading $url"
curl -fsSL "${AUTH[@]}" "$url" -o "$WORK/ncnn.zip"
unzip -q "$WORK/ncnn.zip" -d "$WORK/ncnn"
root="$(find "$WORK/ncnn" -mindepth 1 -maxdepth 1 -type d | head -n 1)"
for abi_dir in "$root"/*/; do
	abi="$(basename "$abi_dir")"
	lib="$(find "$abi_dir" -name 'libncnn.a' | head -n 1 || true)"
	inc="$(find "$abi_dir" -type d -path '*include/ncnn' | head -n 1 || true)"
	if [ -z "$lib" ] || [ -z "$inc" ]; then
		echo "skip $abi (libncnn.a or headers not found)"
		continue
	fi
	mkdir -p "$NCNN_DEST/$abi/include" "$NCNN_DEST/$abi/lib"
	cp -r "$inc" "$NCNN_DEST/$abi/include/"
	cp "$lib" "$NCNN_DEST/$abi/lib/"
	echo "installed $abi"
done

# A valid ncnn .param starts with the magic number 7767517 and the .bin is several MB.
model_ok() {
	local param="$1" bin="$2"
	[ -s "$param" ] && [ -s "$bin" ] &&
		[ "$(head -c 7 "$param")" = "7767517" ] &&
		[ "$(wc -c <"$bin")" -gt 1000000 ]
}

install_model_from_repo() {
	local base="https://raw.githubusercontent.com/nihui/rife-ncnn-vulkan/master/models/rife-v4.6"
	echo "downloading $base/flownet.{param,bin}"
	curl -fsSL "$base/flownet.param" -o "$WORK/flownet.param" &&
		curl -fsSL "$base/flownet.bin" -o "$WORK/flownet.bin" &&
		model_ok "$WORK/flownet.param" "$WORK/flownet.bin"
}

install_model_from_release() {
	local url
	url="$(asset_url nihui/rife-ncnn-vulkan '-ubuntu.zip')" || return 1
	echo "downloading $url"
	curl -fsSL "${AUTH[@]}" "$url" -o "$WORK/rife.zip" &&
		unzip -q "$WORK/rife.zip" -d "$WORK/rife" || return 1
	local param bin
	param="$(find "$WORK/rife" -path '*models/rife-v4.6/flownet.param' | head -n 1 || true)"
	bin="$(find "$WORK/rife" -path '*models/rife-v4.6/flownet.bin' | head -n 1 || true)"
	if [ -z "$param" ] || [ -z "$bin" ]; then
		echo "rife-v4.6 not found in the release archive, models present:" >&2
		find "$WORK/rife" -maxdepth 3 -type d -path '*models/*' >&2 || true
		return 1
	fi
	cp "$param" "$WORK/flownet.param"
	cp "$bin" "$WORK/flownet.bin"
	model_ok "$WORK/flownet.param" "$WORK/flownet.bin"
}

echo "== RIFE model =="
if model_ok "$RIFE_DEST/flownet.param" "$RIFE_DEST/flownet.bin"; then
	echo "RIFE v4.6 model already present, skipping download:"
	ls -l "$RIFE_DEST"
elif install_model_from_repo || install_model_from_release; then
	mkdir -p "$RIFE_DEST"
	cp "$WORK/flownet.param" "$RIFE_DEST/flownet.param"
	cp "$WORK/flownet.bin" "$RIFE_DEST/flownet.bin"
	echo "installed RIFE v4.6 model:"
	ls -l "$RIFE_DEST"
else
	echo "failed to obtain the RIFE v4.6 model from the repository and from the release" >&2
	exit 1
fi

echo "== diagnostics =="
echo "ncnn asset: $NCNN_ASSET"
for abi_dir in "$NCNN_DEST"/*/; do
	abi="$(basename "$abi_dir")"
	lib="$abi_dir/lib/libncnn.a"
	if [ ! -f "$lib" ]; then
		echo "$abi: libncnn.a MISSING"
		continue
	fi
	echo "$abi: libncnn.a $(du -h "$lib" | cut -f1)"
	if command -v nm >/dev/null 2>&1; then
		echo "$abi: undefined vk*      = $(nm -u "$lib" 2>/dev/null | grep -c ' vk' || true)"
		echo "$abi: undefined __kmpc*  = $(nm -u "$lib" 2>/dev/null | grep -c '__kmpc' || true)"
		echo "$abi: undefined omp_*    = $(nm -u "$lib" 2>/dev/null | grep -c ' omp_' || true)"
		echo "$abi: undefined cv::*    = $(nm -u "$lib" 2>/dev/null | grep -c ' cv::' || true)"
	fi
done
