"""Check packaged DEX files for Wi-Fi Aware and secure Bluetooth APIs."""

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
        b"listenUsingInsecureRfcommWithServiceRecord",
        b"createInsecureRfcommSocketToServiceRecord",
        b"listenUsingInsecureL2capChannel",
        b"createInsecureL2capChannel",
    ):
        if symbol in code:
            sys.exit(f"Unexpected network API in APK · {symbol!r}")
    for symbol in (
        b"WifiAwareManager",
        b"setPskPassphrase",
        b"VpnService",
        b"listenUsingRfcommWithServiceRecord",
        b"createRfcommSocketToServiceRecord",
        b"listenUsingL2capChannel",
        b"createL2capChannel",
        b"startAdvertisingSet",
        b"setPreferredPhy",
        b"readPhy",
    ):
        if symbol not in code:
            sys.exit(f"Missing transport component · {symbol!r}")
print(
    "Aware, RFCOMM and LE CoC present. No known hotspot, Wi-Fi Direct, "
    "tethering or insecure Bluetooth socket entry points."
)
