"""Verify Wi-Fi Aware support in the packaged DEX files."""

from pathlib import Path
import sys
import zipfile

with zipfile.ZipFile(Path(sys.argv[1])) as apk:
    code = b"".join(apk.read(name) for name in apk.namelist() if name.endswith(".dex"))
    for symbol in (
        b"startLocalOnlyHotspot",
        b"startTethering",
        b"startSoftAp",
        b"setWifiApEnabled",
        b"WifiP2pManager",
        b"HotspotService;",
    ):
        if symbol in code:
            sys.exit(f"Unexpected hotspot API in APK · {symbol!r}")
    for symbol in (b"WifiAwareManager", b"setPskPassphrase", b"VpnService"):
        if symbol not in code:
            sys.exit(f"Missing Aware component · {symbol!r}")
print(
    "Aware transport present. No known SoftAP, Wi-Fi Direct or tethering entry points."
)
