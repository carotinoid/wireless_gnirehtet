#!/usr/bin/env bash
# Run this script in Termux on device A.
# 在设备 A 的 Termux 中运行此脚本。
set -euo pipefail
umask 077
dir=$(cd "$(dirname "$0")" && pwd)
if [[ $(uname -m) != aarch64 ]] || ! command -v getprop >/dev/null || [[ $(getprop ro.build.version.sdk) -lt 30 ]]; then
    echo 'Termux requires ARM64 and Android 11 or later for this relay.' >&2
    echo '请在搭载 Android 11 或更高版本的 ARM64 设备上用 Termux 运行此中继程序。' >&2
    exit 1
fi
cd "$dir/arm64"
sha256sum -c SHA256SUMS
chmod 700 gnirehtet
if [[ $# -eq 1 && ( $1 == --timer || $1 == --set-pin ) ]]; then
    if ! command -v python3 >/dev/null; then
        echo 'For timed sharing, install Python in Termux. / 定时共享需要在 Termux 中安装 Python。' >&2
        echo 'pkg install python' >&2
        exit 1
    fi
    exec python3 -I "$dir/timed_relay.py" "$1"
elif [[ $# -gt 0 ]]; then
    echo 'Usage / 用法 · bash relay.sh [--timer | --set-pin]' >&2
    exit 1
fi
echo 'Starting relay. In WGNI Aware, tap Start sharing or Allow connections. Press Ctrl+C to stop the relay.'
echo '正在启动中继程序。请在 WGNI Aware 中点按“开始共享”或“允许连接”。按 Ctrl+C 停止中继程序。'
# The upstream process logs every destination at info level. Do not record that traffic.
# 上游程序会在 info 级别记录每个目标地址。丢弃日志以免保存这些信息。
./gnirehtet relay >/dev/null 2>&1 || {
    rc=$?
    if [[ "$rc" != 130 ]]; then
        echo 'Relay failed. Run it from the Termux home directory and check that port 31416 is free.' >&2
        echo '中继程序运行失败。请在 Termux 主目录下运行，并确认端口 31416 未被占用。' >&2
    fi
    exit "$rc"
}
