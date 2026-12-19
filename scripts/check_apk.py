"""Check packaged transport components and the optional Shizuku helper."""

from pathlib import Path
import sys
import zipfile

with zipfile.ZipFile(Path(sys.argv[1])) as apk:
    if "assets/licenses/Shizuku-API.txt" not in apk.namelist():
        sys.exit("Missing Shizuku API license")
    code = b"".join(apk.read(name) for name in apk.namelist() if name.endswith(".dex"))
    for symbol in (
        b"StandardLink;",
        b"StandardDiscovery;",
        b"startLocalOnlyHotspot",
        b"startTethering",
        b"startSoftAp",
        b"setWifiApEnabled",
        b"WifiP2pManager",
        b"HotspotService;",
        b"createBond",
        b"removeBond",
        b"requestMtu",
        b"requestConnectionPriority",
        b"setPairingConfirmation",
    ):
        if symbol in code:
            sys.exit(f"Unexpected network API in APK · {symbol!r}")
    for symbol in (
        b"WifiAwareManager",
        b"setPskPassphrase",
        b"VpnService",
        b"startDiscovery",
        # Existing bonds can provide a service UUID hint. WGNI never pairs devices.
        b"getBondedDevices",
        b"android.bluetooth.adapter.action.DISCOVERY_STARTED",
        b"startAdvertising",
        b"ClassicBeacon;",
        b"ClassicInquiry;",
        b"ClassicMemory;",
        b"ClassicBatcher;",
        b"savedClassic",
        b"ClassicDeviceDialogs;",
        b"StandbySession;",
        b"receiver_auto_switch",
        b"AUTO_SWITCH",
        b"DiagnosticsActivity;",
        b"ConnectionLogActivity;",
        b"fetchUuidsWithSdp",
        b"android.bluetooth.adapter.action.REQUEST_DISCOVERABLE",
        b"listenUsingInsecureRfcommWithServiceRecord",
        b"createInsecureRfcommSocketToServiceRecord",
        b"listenUsingInsecureL2capChannel",
        b"createInsecureL2capChannel",
        # Unbonded sockets require authenticated encryption in the app.
        # Protocol and transfer tests verify its actual use on the wire.
        b"WGB2/",
        b"HmacSHA256",
        b"AES-256-GCM/",
        b"AES/GCM/NoPadding",
        b"startAdvertisingSet",
        b"setPreferredPhy",
        b"readPhy",
        b"CodedPolicy;",
        b"CodedProviderPhy;",
        b"CodedTcp;",
        b"CodedSender;",
        b"CodedDnsQueries;",
        b"CodedTunRetry;",
        b"readRemoteRssi",
        b"WGCOD1",
        b"WGAWR1",
        b"BluetoothCompanion;",
        b"ShizukuClient;",
        b"TestLinkService;",
        b"TestNetworkRequest;",
        b"VirtualProbe;",
        b"setUnderlyingNetworks",
    ):
        if symbol not in code:
            sys.exit(f"Missing transport component · {symbol!r}")
print(
    "Aware, saved Classic devices, RFCOMM, range-first LE Coded, WGB2, automatic switching, "
    "diagnostics, logs and Shizuku controls present. "
    "No known hotspot, Wi-Fi Direct, tethering or explicit bonding entry points."
)
