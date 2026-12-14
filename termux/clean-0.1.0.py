"""Preview or remove the original WGNI 0.1.0 Termux installation only.
仅预览或删除原版 WGNI 0.1.0 在 Termux 中安装的文件。
"""

import argparse
import fcntl
import hashlib
import json
import os
from pathlib import Path
import re
import socket
import sys
from contextlib import ExitStack

MANIFEST_SHA = "a2a323fe9ed02fc12f79ebfb3d9a012e102192a5b9664f013778e7712a71cbf7"


def digest(data):
    return hashlib.sha256(data).hexdigest()


def matches(path, expected):
    return (
        not path.is_symlink()
        and path.is_file()
        and path.stat().st_size < 4_000_000
        and digest(path.read_bytes()) == expected
    )


def old_target(path):
    if path.is_symlink() or not path.is_file() or path.stat().st_size > 1024:
        return False
    try:
        data = json.loads(path.read_text())
        return (
            isinstance(data, dict)
            and set(data) == {"serial", "id", "owned"}
            and isinstance(data["owned"], bool)
            and re.fullmatch(r"[0-9a-f]{64}", str(data["id"]))
            and re.fullmatch(r"[0-9.]+:[0-9]+", str(data["serial"]))
        )
    except ValueError:
        return False


def main():
    parser = argparse.ArgumentParser(
        description="Preview WGNI 0.1.0 files in Termux. / 预览 Termux 中的 WGNI 0.1.0 文件。",
        add_help=False,
    )
    parser.add_argument(
        "-h", "--help", action="help", help="Show this help. / 显示帮助。"
    )
    parser.add_argument(
        "--apply",
        action="store_true",
        help="Delete verified 0.1.0 files. / 删除已确认的 0.1.0 版文件。",
    )
    apply = parser.parse_args().apply
    home = Path.home()
    prefix = Path(os.environ["PREFIX"])
    if not prefix.is_absolute() or prefix == Path("/") or home == Path("/"):
        sys.exit(
            "Check the Termux home directory and PREFIX. / 请检查 Termux 主目录和 PREFIX。"
        )
    manifest = Path(__file__).with_name("legacy-0.1.0.sha256").read_bytes()
    if digest(manifest) != MANIFEST_SHA:
        sys.exit("Could not verify the 0.1.0 file list. / 无法验证 0.1.0 文件清单。")
    known = {line[66:]: line[:64] for line in manifest.decode().splitlines()}
    runtime, bundle = home / ".wgni", home / "wgni"
    launcher = prefix / "bin/wgni"
    if runtime.is_symlink() or bundle.is_symlink() or launcher.is_symlink():
        sys.exit("Found a symbolic link. Cleanup stopped. / 发现符号链接，已停止清理。")
    files = []
    directories = set()
    with ExitStack() as stack:
        lock = runtime / "lock"
        if lock.exists() or lock.is_symlink():
            if not matches(lock, digest(b"")):
                sys.exit("Could not verify the lock file. / 无法验证锁文件。")
            handle = stack.enter_context(lock.open("rb"))
            try:
                fcntl.flock(handle, fcntl.LOCK_EX | fcntl.LOCK_NB)
            except BlockingIOError:
                sys.exit(
                    "Stop the running wgni session first. / 请先结束正在运行的 wgni 会话。"
                )
        with socket.socket() as probe:
            probe.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
            try:
                probe.bind(("127.0.0.1", 31416))
            except OSError:
                sys.exit(
                    "Port 31416 is unavailable. Stop the relay first. / "
                    "端口 31416 不可用。请先停止中继程序。"
                )

        if launcher.is_file() and launcher.stat().st_size < 512:
            lines = launcher.read_bytes().split(b"\n", 1)
            if len(lines) == 2 and lines[1] == (
                b"# WGNI launcher\nimport runpy, os\n"
                b'runpy.run_path(os.path.expanduser("~/.wgni/wgni.py"), run_name="__main__")\n'
            ):
                files.append(launcher)

        if matches(runtime / "wgni.py", known["termux/session/wgni.py"]):
            files.append(runtime / "wgni.py")
            for name in (
                "arm64/gnirehtet",
                "arm64/gnirehtet.apk",
                "upstream/LICENSE.gnirehtet",
            ):
                path = runtime / Path(name).name
                if matches(path, known[name]):
                    files.append(path)
            if matches(
                runtime / "relay.sha256", digest(known["arm64/gnirehtet"].encode())
            ):
                files.append(runtime / "relay.sha256")
            if old_target(runtime / "target.json"):
                files.append(runtime / "target.json")
            control = runtime / "control.sock"
            if not control.is_symlink() and control.is_socket() and lock.exists():
                files.append(control)
            if lock.exists():
                files.append(lock)
            directories.add(runtime)

        # Do not descend into a checkout, symlink, or an unrelated folder named wgni.
        # 跳过代码仓库、符号链接和名为 wgni 的无关目录。
        if not (bundle / ".git").exists() and matches(
            bundle / "WGNI-debug.apk", known["WGNI-debug.apk"]
        ):
            for name, expected in known.items():
                rel = Path(name)
                if any((bundle / parent).is_symlink() for parent in rel.parents):
                    continue
                if matches(bundle / rel, expected):
                    files.append(bundle / rel)
                    directories.update(bundle / parent for parent in rel.parents)

        print(
            "Deleting 0.1.0 files / 正在删除 0.1.0 版文件"
            if apply
            else "Preview only. Files are unchanged. / 仅预览，未更改文件。"
        )
        for path in files:
            print(path)
            if apply:
                path.unlink()
        if apply:
            for folder in sorted(directories, key=lambda p: len(p.parts), reverse=True):
                if folder.is_dir() and not any(folder.iterdir()):
                    folder.rmdir()
        print(f"Verified files: {len(files)} / 已确认的文件数：{len(files)}")
        for path in (runtime, bundle, launcher):
            if path.exists() and (apply or not files):
                print(f"Kept for manual review / 已保留，请手动检查 · {path}")


if __name__ == "__main__":
    try:
        main()
    except (KeyError, OSError) as exc:
        sys.exit(
            f"Check paths and permissions in Termux. / 请检查 Termux 中的路径和权限。 {exc}"
        )
