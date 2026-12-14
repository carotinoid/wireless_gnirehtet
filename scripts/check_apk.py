"""Verify Wi-Fi Aware support in the packaged DEX files.
检查 APK 中的 DEX 文件，确认使用 Wi-Fi Aware。
"""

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
            sys.exit(
                f"Unexpected hotspot API in APK / APK 中发现意外的热点接口 · {symbol!r}"
            )
    for symbol in (b"WifiAwareManager", b"setPskPassphrase", b"VpnService"):
        if symbol not in code:
            sys.exit(f"Missing Aware component / 缺少 Aware 组件 · {symbol!r}")
print(
    "Aware transport present. No known SoftAP, Wi-Fi Direct or tethering entry points."
)
print("已确认使用 Wi-Fi Aware。未发现已知的 SoftAP、Wi-Fi 直连或网络共享入口。")
