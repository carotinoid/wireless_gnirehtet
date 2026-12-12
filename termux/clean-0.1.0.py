"""Preview or remove the original WGNI 0.1.0 Termux installation only."""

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
    parser = argparse.ArgumentParser(description="WGNI 0.1.0 전용 정리 도구")
    parser.add_argument("--apply", action="store_true", help="확인한 구버전 파일 삭제")
    apply = parser.parse_args().apply
    home = Path.home()
    prefix = Path(os.environ["PREFIX"])
    if not prefix.is_absolute() or prefix == Path("/") or home == Path("/"):
        sys.exit("Termux 홈과 PREFIX를 확인하세요.")
    manifest = Path(__file__).with_name("legacy-0.1.0.sha256").read_bytes()
    if digest(manifest) != MANIFEST_SHA:
        sys.exit("0.1.0 파일 목록의 검증에 실패했습니다.")
    known = {line[66:]: line[:64] for line in manifest.decode().splitlines()}
    runtime, bundle = home / ".wgni", home / "wgni"
    launcher = prefix / "bin/wgni"
    if runtime.is_symlink() or bundle.is_symlink() or launcher.is_symlink():
        sys.exit("심볼릭 링크가 있습니다. 자동 정리를 중단합니다.")
    files = []
    directories = set()
    with ExitStack() as stack:
        lock = runtime / "lock"
        if lock.exists() or lock.is_symlink():
            if not matches(lock, digest(b"")):
                sys.exit("기존 잠금 파일을 확인할 수 없습니다.")
            handle = stack.enter_context(lock.open("rb"))
            try:
                fcntl.flock(handle, fcntl.LOCK_EX | fcntl.LOCK_NB)
            except BlockingIOError:
                sys.exit("기존 wgni 작업을 먼저 종료하세요.")
        with socket.socket() as probe:
            probe.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
            try:
                probe.bind(("127.0.0.1", 31416))
            except OSError:
                sys.exit(
                    "31416 포트를 사용할 수 없습니다. 실행 중인 릴레이를 먼저 종료하세요."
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

        print("0.1.0 파일 삭제" if apply else "미리보기 · 파일 변경 없음")
        for path in files:
            print(path)
            if apply:
                path.unlink()
        if apply:
            for folder in sorted(directories, key=lambda p: len(p.parts), reverse=True):
                if folder.is_dir() and not any(folder.iterdir()):
                    folder.rmdir()
        print(f"확인된 파일 {len(files)}개")
        for path in (runtime, bundle, launcher):
            if path.exists() and (apply or not files):
                print(f"보존 · 직접 확인하세요 · {path}")


if __name__ == "__main__":
    try:
        main()
    except (KeyError, OSError) as exc:
        sys.exit(f"Termux에서 경로와 권한을 확인하세요. {exc}")
