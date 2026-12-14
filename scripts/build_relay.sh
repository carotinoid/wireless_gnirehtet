#!/usr/bin/env bash
# Build the pinned, unmodified gnirehtet relay for 64-bit ARM Termux on Linux x86_64.
# 在 Linux x86_64 上为 64 位 ARM 版 Termux 构建指定版本的原版 gnirehtet 中继程序。
set -euo pipefail
out=${1:?output directory required / 请指定输出目录}
mkdir -p "$out"
out=$(cd "$out" && pwd)
work=$(mktemp -d)
trap 'rm -rf -- "$work"' EXIT
cd "$work"

target=aarch64-linux-android
export CARGO_TARGET_DIR="$work/target"
export CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER="${ANDROID_NDK_HOME:?}/toolchains/llvm/prebuilt/linux-x86_64/bin/aarch64-linux-android30-clang"
export CARGO_TARGET_AARCH64_LINUX_ANDROID_RUSTFLAGS="-C link-arg=-Wl,-z,max-page-size=16384"
test -x "$CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER" || {
    echo 'Set ANDROID_NDK_HOME to an Android NDK for Linux x86_64. / 请将 ANDROID_NDK_HOME 设为 Linux x86_64 版 Android NDK 的路径。' >&2
    exit 1
}
git clone -q --branch v2.5.1 --single-branch --depth=1 https://github.com/Genymobile/gnirehtet.git source
test "$(git -C source rev-parse HEAD)" = 67e1fafcc2cb8bbe0f04606ddb2b108dee9bebb6
manifest=source/relay-rust/Cargo.toml
cargo build -j 2 --manifest-path "$manifest" --release --locked --target "$target"
install -m 700 "$CARGO_TARGET_DIR/$target/release/gnirehtet" "$out/gnirehtet"
(cd "$out" && sha256sum gnirehtet >SHA256SUMS)

cargo metadata --format-version 1 --locked --offline --filter-platform "$target" \
    --manifest-path "$manifest" > deps.json
python3 - "$out/NOTICE.txt" <<'PY'
import json
from pathlib import Path
import sys

with open(sys.argv[1], "w", encoding="utf-8") as notice:
    for dep in json.loads(Path("deps.json").read_text())["packages"]:
        if dep["name"] == "gnirehtet":
            continue
        print(dep["name"], dep["version"], dep["license"], file=notice)
        folder = Path(dep["manifest_path"]).parent
        licenses = sorted(folder.glob("LICENSE*"))
        if not licenses:
            sys.exit(f"Missing license / 缺少许可证 · {dep['name']}")
        for path in licenses:
            print(path.read_text(), file=notice)
PY
