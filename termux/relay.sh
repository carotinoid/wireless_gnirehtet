#!/usr/bin/env bash
# Run locally in the provider's Termux. No ADB server or Android tethering service.
set -euo pipefail
umask 077
dir=$(cd "$(dirname "$0")" && pwd)
if [[ $(uname -m) != aarch64 ]] || ! command -v getprop >/dev/null || [[ $(getprop ro.build.version.sdk) -lt 30 ]]; then
    echo "Android 11 이상 ARM64 Termux가 필요합니다." >&2
    exit 1
fi
cd "$dir/arm64"
sha256sum -c SHA256SUMS
chmod 700 gnirehtet
echo '릴레이 시작 · WGNI Aware에서 제공 시작을 누르세요. 종료는 Ctrl+C입니다.'
# The upstream process logs every destination at info level. Do not record that traffic.
./gnirehtet relay >/dev/null 2>&1 || {
    rc=$?
    if [[ "$rc" != 130 ]]; then
        echo "릴레이 실행 실패. Termux 홈에서 실행했는지, 31416 포트가 비어 있는지 확인하세요." >&2
    fi
    exit "$rc"
}
